/*
 * Small guest Wayland protocol probe for uDroid embedded compositor tests.
 *
 * Connects to the guest Wayland display, maps a visible SHM surface and logs
 * protocol events (output metadata, pointer/touch coordinates, clipboard,
 * text-input, drag/drop and cursor requests) to a file shared with Android.
 */

#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <signal.h>
#include <stdarg.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <time.h>
#include <unistd.h>

#include <wayland-client.h>
#include "xdg-shell-client-protocol.h"
#include "text-input-unstable-v3-client-protocol.h"
#include "cursor-shape-v1-client-protocol.h"
#include "fractional-scale-v1-client-protocol.h"

/* cursor-shape-v1 references this tablet interface; the probe never uses it. */
const struct wl_interface zwp_tablet_tool_v2_interface = {
	.name = "zwp_tablet_tool_v2",
	.version = 2,
};

#define PROBE_LOG_PATH "/tmp/udroid-wayland/wayland-probe.log"
#define PROBE_CLIPBOARD_TEXT "udroid-guest-clipboard"
#define PROBE_DRAG_TEXT "udroid-guest-drag"

struct probe_offer {
	struct wl_data_offer *offer;
	char mimes[32][128];
	int mime_count;
	bool received;
};

struct probe_state {
	struct wl_display *display;
	struct wl_registry *registry;
	struct wl_compositor *compositor;
	struct wl_shm *shm;
	struct wl_seat *seat;
	struct wl_pointer *pointer;
	struct wl_touch *touch;
	struct wl_keyboard *keyboard;
	struct wl_output *output;
	struct wl_data_device_manager *data_device_manager;
	struct wl_data_device *data_device;
	struct wl_data_source *data_source;
	struct wl_data_source *drag_source;
	struct wl_surface *surface;
	struct xdg_wm_base *wm_base;
	struct xdg_surface *xdg_surface;
	struct xdg_toplevel *xdg_toplevel;
	struct wl_surface *cursor_surface;
	struct wl_buffer *cursor_buffer;
	struct zwp_text_input_manager_v3 *text_input_manager;
	struct zwp_text_input_v3 *text_input;
	struct wp_cursor_shape_manager_v1 *cursor_shape_manager;
	struct wp_cursor_shape_device_v1 *cursor_shape_device;
	struct wp_fractional_scale_manager_v1 *fractional_scale_manager;
	struct wp_fractional_scale_v1 *fractional_scale;

	struct probe_offer *offers[16];
	struct probe_offer *drag_offer;
	uint32_t last_pointer_serial;
	uint32_t last_keyboard_serial;
	bool selection_sent;
	bool start_drag_on_press;
	bool drag_started;
	bool text_input_configured;
	bool mapped;
	bool running;
	int logical_width;
	int logical_height;
	int scale;
	int output_mode_width;
	int output_mode_height;
	struct wl_buffer *surface_buffer;
	void *surface_map;
	size_t surface_map_size;
	FILE *log;
};

static struct probe_state state;
static volatile sig_atomic_t probe_exit_requested;

static void
probe_log(const char *fmt, ...)
{
	va_list ap;

	if (!state.log)
		return;
	va_start(ap, fmt);
	vfprintf(state.log, fmt, ap);
	va_end(ap);
	fputc('\n', state.log);
	fflush(state.log);
}

static void
probe_log_text(const char *prefix, const char *text)
{
	char escaped[1024];
	size_t out = 0;
	const unsigned char *in = (const unsigned char *) (text ? text : "");

	for (; *in && out + 5 < sizeof(escaped); in++) {
		if (*in == '\n') {
			escaped[out++] = '\\';
			escaped[out++] = 'n';
		} else if (*in == '\r') {
			escaped[out++] = '\\';
			escaped[out++] = 'r';
		} else if (*in < 0x20) {
			out += (size_t) snprintf(escaped + out, sizeof(escaped) - out,
						 "\\x%02x", *in);
		} else {
			escaped[out++] = (char) *in;
		}
	}
	escaped[out] = '\0';
	probe_log("%s=%s", prefix, escaped);
}

static void
handle_signal(int sig)
{
	(void) sig;
	probe_exit_requested = 1;
}

static int
create_anonymous_file(size_t size)
{
	int fd;

	fd = memfd_create("udroid-wayland-probe", MFD_CLOEXEC);
	if (fd < 0) {
		char path[] = "/tmp/udroid-wayland-probe-XXXXXX";

		fd = mkstemp(path);
		if (fd < 0)
			return -1;
		unlink(path);
	}
	if (ftruncate(fd, (off_t) size) < 0) {
		close(fd);
		return -1;
	}
	return fd;
}

static void
buffer_release(void *data, struct wl_buffer *buffer)
{
	(void) data;
	wl_buffer_destroy(buffer);
}

static const struct wl_buffer_listener buffer_listener = {
	.release = buffer_release,
};

static struct wl_buffer *
create_shm_buffer(int width, int height, size_t *size_out, void **map_out)
{
	struct wl_shm_pool *pool;
	struct wl_buffer *buffer;
	size_t stride = (size_t) width * 4;
	size_t size = stride * (size_t) height;
	void *map;
	int fd;

	if (!state.shm || width <= 0 || height <= 0)
		return NULL;
	fd = create_anonymous_file(size);
	if (fd < 0)
		return NULL;
	map = mmap(NULL, size, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
	if (map == MAP_FAILED) {
		close(fd);
		return NULL;
	}
	pool = wl_shm_create_pool(state.shm, fd, (int32_t) size);
	buffer = wl_shm_pool_create_buffer(pool, 0, width, height,
					   (int32_t) stride,
					   WL_SHM_FORMAT_XRGB8888);
	wl_shm_pool_destroy(pool);
	close(fd);
	wl_buffer_add_listener(buffer, &buffer_listener, NULL);
	if (size_out)
		*size_out = size;
	if (map_out)
		*map_out = map;
	return buffer;
}

static void
fill_surface_pattern(uint8_t *data, int width, int height, int scale)
{
	int x, y;
	int logical_scale = scale > 0 ? scale : 1;
	uint32_t bg = 0xff1d5fa8; /* distinct blue */
	uint32_t grid = 0xff3f86d6;
	uint32_t accent = 0xffe06030;

	for (y = 0; y < height; y++) {
		uint32_t *row = (uint32_t *) (data + (size_t) y * (size_t) width * 4);

		for (x = 0; x < width; x++) {
			int lx = x / logical_scale;
			int ly = y / logical_scale;
			uint32_t color = bg;

			if ((lx % 64) == 0 || (ly % 64) == 0)
				color = grid;
			if (lx >= 16 && lx < 48 && ly >= 16 && ly < 48)
				color = accent;
			row[x] = color;
		}
	}
}

static void
render_surface(void)
{
	int buffer_width;
	int buffer_height;
	void *map = NULL;
	size_t size = 0;
	struct wl_buffer *buffer;

	if (!state.surface || !state.xdg_surface || state.logical_width <= 0 ||
	    state.logical_height <= 0)
		return;
	if (state.scale <= 0)
		state.scale = 1;
	buffer_width = state.logical_width * state.scale;
	buffer_height = state.logical_height * state.scale;
	buffer = create_shm_buffer(buffer_width, buffer_height, &size, &map);
	if (!buffer)
		return;
	fill_surface_pattern(map, buffer_width, buffer_height, state.scale);
	munmap(map, size);
	wl_surface_set_buffer_scale(state.surface, state.scale);
	wl_surface_attach(state.surface, buffer, 0, 0);
	wl_surface_damage_buffer(state.surface, 0, 0, buffer_width,
				 buffer_height);
	wl_surface_commit(state.surface);
	state.surface_buffer = buffer;
	state.mapped = true;
	probe_log("render logical=%dx%d scale=%d buffer=%dx%d",
		  state.logical_width, state.logical_height, state.scale,
		  buffer_width, buffer_height);
}

static void
xdg_surface_handle_configure(void *data, struct xdg_surface *xdg_surface,
			     uint32_t serial)
{
	(void) data;
	xdg_surface_ack_configure(xdg_surface, serial);
	if (state.logical_width > 0 && state.logical_height > 0)
		render_surface();
	if (!state.text_input_configured)
		probe_log("xdg_configure serial=%u", serial);
}

static const struct xdg_surface_listener xdg_surface_listener = {
	.configure = xdg_surface_handle_configure,
};

static void
xdg_toplevel_handle_configure(void *data, struct xdg_toplevel *toplevel,
			      int32_t width, int32_t height,
			      struct wl_array *states)
{
	(void) data;
	(void) toplevel;
	(void) states;
	if (width > 0)
		state.logical_width = width;
	if (height > 0)
		state.logical_height = height;
	probe_log("toplevel_configure width=%d height=%d", width, height);
}

static void
xdg_toplevel_handle_close(void *data, struct xdg_toplevel *toplevel)
{
	(void) data;
	(void) toplevel;
	probe_log("toplevel_close");
}

static const struct xdg_toplevel_listener xdg_toplevel_listener = {
	.configure = xdg_toplevel_handle_configure,
	.close = xdg_toplevel_handle_close,
};

static void
xdg_wm_base_handle_ping(void *data, struct xdg_wm_base *wm_base,
			uint32_t serial)
{
	(void) data;
	xdg_wm_base_pong(wm_base, serial);
}

static const struct xdg_wm_base_listener xdg_wm_base_listener = {
	.ping = xdg_wm_base_handle_ping,
};

static void
output_handle_geometry(void *data, struct wl_output *output, int32_t x,
		       int32_t y, int32_t physical_width, int32_t physical_height,
		       int32_t subpixel, const char *make, const char *model,
		       int32_t transform)
{
	(void) data;
	(void) output;
	(void) x;
	(void) y;
	(void) subpixel;
	probe_log("output_geometry x=%d y=%d width_mm=%d height_mm=%d make=%s model=%s transform=%d",
		  x, y, physical_width, physical_height,
		  make ? make : "", model ? model : "", transform);
}

static void
output_handle_mode(void *data, struct wl_output *output, uint32_t flags,
		   int32_t width, int32_t height, int32_t refresh)
{
	(void) data;
	(void) output;
	if (flags & WL_OUTPUT_MODE_CURRENT) {
		state.output_mode_width = width;
		state.output_mode_height = height;
	}
	probe_log("output_mode flags=%u width=%d height=%d refresh=%d",
		  flags, width, height, refresh);
}

static void
output_handle_done(void *data, struct wl_output *output)
{
	(void) data;
	(void) output;
	probe_log("output_done");
}

static void
output_handle_scale(void *data, struct wl_output *output, int32_t factor)
{
	int old_scale = state.scale;

	(void) data;
	(void) output;
	state.scale = factor > 0 ? factor : 1;
	probe_log("output_scale factor=%d", state.scale);
	if (state.mapped && old_scale != state.scale)
		render_surface();
}

static void
output_handle_name(void *data, struct wl_output *output, const char *name)
{
	(void) data;
	(void) output;
	probe_log("output_name name=%s", name ? name : "");
}

static void
output_handle_description(void *data, struct wl_output *output,
			  const char *description)
{
	(void) data;
	(void) output;
	probe_log("output_description description=%s",
		  description ? description : "");
}

static const struct wl_output_listener output_listener = {
	.geometry = output_handle_geometry,
	.mode = output_handle_mode,
	.done = output_handle_done,
	.scale = output_handle_scale,
	.name = output_handle_name,
	.description = output_handle_description,
};

static void
ensure_cursor_buffer(void)
{
	size_t size = 0;
	void *map = NULL;
	uint32_t *pixels;
	int i;

	if (state.cursor_buffer || !state.compositor || !state.shm)
		return;
	state.cursor_buffer = create_shm_buffer(16, 16, &size, &map);
	if (!state.cursor_buffer || !map)
		return;
	pixels = map;
	for (i = 0; i < 16 * 16; i++)
		pixels[i] = 0xffffffff;
	for (i = 0; i < 16; i++) {
		pixels[i] = 0xffff0000;
		pixels[15 * 16 + i] = 0xffff0000;
		pixels[i * 16] = 0xffff0000;
		pixels[i * 16 + 15] = 0xffff0000;
	}
	munmap(map, size);
}

static void
set_cursor_for_serial(uint32_t serial)
{
	if (!state.pointer || !state.compositor)
		return;
	ensure_cursor_buffer();
	if (!state.cursor_surface)
		state.cursor_surface = wl_compositor_create_surface(state.compositor);
	if (!state.cursor_surface || !state.cursor_buffer)
		return;
	wl_surface_set_buffer_scale(state.cursor_surface, 1);
	wl_surface_attach(state.cursor_surface, state.cursor_buffer, 0, 0);
	wl_surface_damage_buffer(state.cursor_surface, 0, 0, 16, 16);
	wl_surface_commit(state.cursor_surface);
	wl_pointer_set_cursor(state.pointer, serial, state.cursor_surface, 0, 0);
	probe_log("pointer_cursor_set serial=%u", serial);
	if (state.cursor_shape_device) {
		wp_cursor_shape_device_v1_set_shape(
			state.cursor_shape_device, serial,
			WP_CURSOR_SHAPE_DEVICE_V1_SHAPE_TEXT);
		wp_cursor_shape_device_v1_set_shape(
			state.cursor_shape_device, serial,
			WP_CURSOR_SHAPE_DEVICE_V1_SHAPE_DEFAULT);
		wp_cursor_shape_device_v1_set_shape(
			state.cursor_shape_device, serial,
			WP_CURSOR_SHAPE_DEVICE_V1_SHAPE_TEXT);
		probe_log("cursor_shape_set shape=%d",
			  WP_CURSOR_SHAPE_DEVICE_V1_SHAPE_TEXT);
	}
}

static void
offer_send_payload(int fd, const char *text)
{
	size_t len = strlen(text);
	ssize_t written;

	written = write(fd, text, len);
	(void) written;
	close(fd);
}

static void
data_source_handle_target(void *data, struct wl_data_source *source,
			  const char *mime_type)
{
	(void) data;
	(void) source;
	probe_log("data_source_target mime=%s", mime_type ? mime_type : "");
}

static void
data_source_handle_send(void *data, struct wl_data_source *source,
			const char *mime_type, int32_t fd)
{
	(void) data;
	(void) source;
	probe_log("data_source_send mime=%s", mime_type ? mime_type : "");
	if (mime_type && strcmp(mime_type, "text/html") == 0)
		offer_send_payload(fd, "<b>udroid-guest-clipboard</b>");
	else
		offer_send_payload(fd, PROBE_CLIPBOARD_TEXT);
}

static void
data_source_handle_cancelled(void *data, struct wl_data_source *source)
{
	(void) data;
	probe_log("data_source_cancelled");
	if (state.data_source == source)
		state.data_source = NULL;
	wl_data_source_destroy(source);
}

static void
data_source_handle_dnd_drop_performed(void *data,
				      struct wl_data_source *source)
{
	(void) data;
	(void) source;
	probe_log("data_source_dnd_drop_performed");
}

static void
data_source_handle_dnd_finished(void *data, struct wl_data_source *source)
{
	(void) data;
	(void) source;
	probe_log("data_source_dnd_finished");
}

static void
data_source_handle_action(void *data, struct wl_data_source *source,
			  uint32_t dnd_action)
{
	(void) data;
	(void) source;
	probe_log("data_source_action action=%u", dnd_action);
}

static const struct wl_data_source_listener data_source_listener = {
	.target = data_source_handle_target,
	.send = data_source_handle_send,
	.cancelled = data_source_handle_cancelled,
	.dnd_drop_performed = data_source_handle_dnd_drop_performed,
	.dnd_finished = data_source_handle_dnd_finished,
	.action = data_source_handle_action,
};

static void
drag_source_handle_target(void *data, struct wl_data_source *source,
			  const char *mime_type)
{
	(void) data;
	(void) source;
	probe_log("drag_source_target mime=%s", mime_type ? mime_type : "");
}

static void
drag_source_handle_send(void *data, struct wl_data_source *source,
			const char *mime_type, int32_t fd)
{
	(void) data;
	(void) source;
	probe_log("drag_source_send mime=%s", mime_type ? mime_type : "");
	offer_send_payload(fd, PROBE_DRAG_TEXT);
}

static void
drag_source_handle_cancelled(void *data, struct wl_data_source *source)
{
	(void) data;
	probe_log("drag_source_cancelled");
	if (state.drag_source == source)
		state.drag_source = NULL;
	wl_data_source_destroy(source);
}

static void
drag_source_handle_dnd_drop_performed(void *data,
				      struct wl_data_source *source)
{
	(void) data;
	(void) source;
	probe_log("drag_source_dnd_drop_performed");
}

static void
drag_source_handle_dnd_finished(void *data, struct wl_data_source *source)
{
	(void) data;
	(void) source;
	probe_log("drag_source_dnd_finished");
}

static void
drag_source_handle_action(void *data, struct wl_data_source *source,
			  uint32_t dnd_action)
{
	(void) data;
	(void) source;
	probe_log("drag_source_action action=%u", dnd_action);
}

static const struct wl_data_source_listener drag_source_listener = {
	.target = drag_source_handle_target,
	.send = drag_source_handle_send,
	.cancelled = drag_source_handle_cancelled,
	.dnd_drop_performed = drag_source_handle_dnd_drop_performed,
	.dnd_finished = drag_source_handle_dnd_finished,
	.action = drag_source_handle_action,
};

static void
ensure_drag_source(void)
{
	if (state.drag_source || !state.data_device_manager)
		return;
	state.drag_source =
		wl_data_device_manager_create_data_source(state.data_device_manager);
	wl_data_source_add_listener(state.drag_source, &drag_source_listener,
				    NULL);
	wl_data_source_offer(state.drag_source, "text/plain;charset=utf-8");
	wl_data_source_offer(state.drag_source, "text/plain");
	wl_data_source_set_actions(state.drag_source,
				   WL_DATA_DEVICE_MANAGER_DND_ACTION_COPY);
}

static void
ensure_data_source(void)
{
	if (state.data_source || !state.data_device_manager)
		return;
	state.data_source =
		wl_data_device_manager_create_data_source(state.data_device_manager);
	wl_data_source_add_listener(state.data_source, &data_source_listener,
				    NULL);
	wl_data_source_offer(state.data_source, "text/plain;charset=utf-8");
	wl_data_source_offer(state.data_source, "text/plain");
	wl_data_source_offer(state.data_source, "text/html");
}

static void
maybe_offer_selection(uint32_t serial)
{
	if (!state.data_device || state.selection_sent || serial == 0)
		return;
	ensure_data_source();
	if (!state.data_source)
		return;
	wl_data_device_set_selection(state.data_device, state.data_source, serial);
	state.selection_sent = true;
	probe_log("selection_offer serial=%u", serial);
	wl_display_flush(state.display);
}

static void
read_clipboard_from_offer(struct probe_offer *offer, const char *kind)
{
	const char *mime = NULL;
	struct pollfd pfd;
	struct timespec start, now;
	int pipefd[2];
	int i;
	size_t used = 0;
	char buf[4096];

	if (!offer || offer->received)
		return;
	for (i = 0; i < offer->mime_count; i++) {
		if (strcmp(offer->mimes[i], "text/plain;charset=utf-8") == 0) {
			mime = "text/plain;charset=utf-8";
			break;
		}
		if (strcmp(offer->mimes[i], "text/plain") == 0)
			mime = "text/plain";
	}
	if (!mime)
		return;
	offer->received = true;
	if (pipe(pipefd) < 0)
		return;
	wl_data_offer_receive(offer->offer, mime, pipefd[1]);
	close(pipefd[1]);
	wl_display_flush(state.display);
	pfd.fd = pipefd[0];
	pfd.events = POLLIN;
	clock_gettime(CLOCK_MONOTONIC, &start);
	for (;;) {
		int poll_result = poll(&pfd, 1, 100);
		ssize_t n;

		if (poll_result < 0 && errno == EINTR)
			continue;
		if (poll_result <= 0) {
			clock_gettime(CLOCK_MONOTONIC, &now);
			long elapsed_ms =
				(now.tv_sec - start.tv_sec) * 1000L +
				(now.tv_nsec - start.tv_nsec) / 1000000L;
			if (elapsed_ms >= 800) {
				probe_log("%s timeout", kind);
				break;
			}
			continue;
		}
		n = read(pipefd[0], buf + used, sizeof(buf) - 1 - used);
		if (n <= 0)
			break;
		used += (size_t) n;
		if (used + 1 >= sizeof(buf))
			break;
	}
	close(pipefd[0]);
	if (used == 0 && pfd.revents == 0)
		return;
	buf[used] = '\0';
	probe_log("%s_mime=%s", kind, mime);
	probe_log_text(kind, buf);
}

static void
data_offer_handle_offer(void *data, struct wl_data_offer *offer,
			const char *mime_type)
{
	struct probe_offer *probe_offer = data;

	(void) offer;
	if (probe_offer->mime_count < 32) {
		snprintf(probe_offer->mimes[probe_offer->mime_count], 128, "%s",
			 mime_type ? mime_type : "");
		probe_offer->mime_count++;
	}
	probe_log("data_offer mime=%s", mime_type ? mime_type : "");
}

static void
data_offer_handle_source_actions(void *data, struct wl_data_offer *offer,
				 uint32_t source_actions)
{
	(void) data;
	(void) offer;
	probe_log("data_offer_source_actions actions=%u", source_actions);
}

static void
data_offer_handle_action(void *data, struct wl_data_offer *offer,
			 uint32_t dnd_action)
{
	(void) data;
	(void) offer;
	probe_log("data_offer_action action=%u", dnd_action);
}

static const struct wl_data_offer_listener data_offer_listener = {
	.offer = data_offer_handle_offer,
	.source_actions = data_offer_handle_source_actions,
	.action = data_offer_handle_action,
};

static struct probe_offer *
new_probe_offer(struct wl_data_offer *offer)
{
	struct probe_offer *probe_offer = calloc(1, sizeof(*probe_offer));
	int i;

	if (!probe_offer)
		return NULL;
	probe_offer->offer = offer;
	wl_data_offer_add_listener(offer, &data_offer_listener, probe_offer);
	for (i = 0; i < 16; i++) {
		if (!state.offers[i]) {
			state.offers[i] = probe_offer;
			break;
		}
	}
	return probe_offer;
}

static void
data_device_handle_data_offer(void *data, struct wl_data_device *device,
			      struct wl_data_offer *id)
{
	struct probe_offer *offer;

	(void) data;
	(void) device;
	offer = new_probe_offer(id);
	probe_log("data_device_offer offer=%p", (void *) offer);
}

static void
data_device_handle_enter(void *data, struct wl_data_device *device,
			 uint32_t serial, struct wl_surface *surface,
			 wl_fixed_t x, wl_fixed_t y, struct wl_data_offer *id)
{
	struct probe_offer *offer = NULL;
	int i;

	(void) data;
	(void) device;
	(void) surface;
	for (i = 0; i < 16; i++) {
		if (state.offers[i] && state.offers[i]->offer == id) {
			offer = state.offers[i];
			break;
		}
	}
	state.drag_offer = offer;
	if (offer)
		wl_data_offer_accept(offer->offer, serial,
				     "text/plain;charset=utf-8");
	probe_log("drag_enter serial=%u x=%.1f y=%.1f", serial,
		  wl_fixed_to_double(x), wl_fixed_to_double(y));
}

static void
data_device_handle_leave(void *data, struct wl_data_device *device)
{
	(void) data;
	(void) device;
	probe_log("drag_leave");
}

static void
data_device_handle_motion(void *data, struct wl_data_device *device,
			  uint32_t time, wl_fixed_t x, wl_fixed_t y)
{
	(void) data;
	(void) device;
	(void) time;
	probe_log("drag_motion x=%.1f y=%.1f", wl_fixed_to_double(x),
		  wl_fixed_to_double(y));
}

static void
data_device_handle_drop(void *data, struct wl_data_device *device)
{
	(void) data;
	(void) device;
	probe_log("drag_drop");
	if (state.drag_offer) {
		read_clipboard_from_offer(state.drag_offer, "drag_text");
		if (state.drag_offer->offer)
			wl_data_offer_finish(state.drag_offer->offer);
	}
}

static void
data_device_handle_selection(void *data, struct wl_data_device *device,
			     struct wl_data_offer *id)
{
	struct probe_offer *offer = NULL;
	int i;

	(void) data;
	(void) device;
	for (i = 0; i < 16; i++) {
		if (state.offers[i] && state.offers[i]->offer == id) {
			offer = state.offers[i];
			break;
		}
	}
	probe_log("selection offer=%p", (void *) offer);
	if (offer)
		read_clipboard_from_offer(offer, "clipboard_text");
}

static const struct wl_data_device_listener data_device_listener = {
	.data_offer = data_device_handle_data_offer,
	.enter = data_device_handle_enter,
	.leave = data_device_handle_leave,
	.motion = data_device_handle_motion,
	.drop = data_device_handle_drop,
	.selection = data_device_handle_selection,
};

static void
pointer_handle_enter(void *data, struct wl_pointer *pointer, uint32_t serial,
		     struct wl_surface *surface, wl_fixed_t sx, wl_fixed_t sy)
{
	(void) data;
	(void) surface;
	state.last_pointer_serial = serial;
	probe_log("pointer_enter serial=%u x=%.1f y=%.1f", serial,
		  wl_fixed_to_double(sx), wl_fixed_to_double(sy));
	set_cursor_for_serial(serial);
	maybe_offer_selection(serial);
	(void) pointer;
}

static void
pointer_handle_leave(void *data, struct wl_pointer *pointer, uint32_t serial,
		     struct wl_surface *surface)
{
	(void) data;
	(void) pointer;
	(void) serial;
	(void) surface;
	probe_log("pointer_leave");
}

static void
pointer_handle_motion(void *data, struct wl_pointer *pointer, uint32_t time,
		      wl_fixed_t sx, wl_fixed_t sy)
{
	(void) data;
	(void) pointer;
	(void) time;
	probe_log("pointer_motion x=%.1f y=%.1f", wl_fixed_to_double(sx),
		  wl_fixed_to_double(sy));
}

static void
pointer_handle_button(void *data, struct wl_pointer *pointer, uint32_t serial,
		      uint32_t time, uint32_t button, uint32_t button_state)
{
	(void) data;
	(void) pointer;
	(void) time;
	state.last_pointer_serial = serial;
	probe_log("pointer_button button=%u state=%u", button, button_state);
	maybe_offer_selection(serial);
	if (state.start_drag_on_press && button_state == WL_POINTER_BUTTON_STATE_PRESSED &&
	    !state.drag_started && state.data_device && state.surface) {
		ensure_drag_source();
		if (state.drag_source) {
			state.drag_started = true;
			wl_data_device_start_drag(state.data_device, state.drag_source,
						  state.surface, NULL, serial);
			probe_log("drag_source_started");
			wl_display_flush(state.display);
		}
	}
}

static void
pointer_handle_axis(void *data, struct wl_pointer *pointer, uint32_t time,
		    uint32_t axis, wl_fixed_t value)
{
	(void) data;
	(void) pointer;
	(void) time;
	probe_log("pointer_axis axis=%u value=%.2f", axis,
		  wl_fixed_to_double(value));
}

static void
pointer_handle_frame(void *data, struct wl_pointer *pointer)
{
	(void) data;
	(void) pointer;
	probe_log("pointer_frame");
}

static void
pointer_handle_axis_source(void *data, struct wl_pointer *pointer,
			   uint32_t axis_source)
{
	(void) data;
	(void) pointer;
	probe_log("pointer_axis_source source=%u", axis_source);
}

static void
pointer_handle_axis_stop(void *data, struct wl_pointer *pointer, uint32_t time,
			 uint32_t axis)
{
	(void) data;
	(void) pointer;
	(void) time;
	probe_log("pointer_axis_stop axis=%u", axis);
}

static void
pointer_handle_axis_discrete(void *data, struct wl_pointer *pointer,
			     uint32_t axis, int32_t discrete)
{
	(void) data;
	(void) pointer;
	probe_log("pointer_axis_discrete axis=%u discrete=%d", axis, discrete);
}

static void
pointer_handle_axis_value120(void *data, struct wl_pointer *pointer,
			     uint32_t axis, int32_t value120)
{
	(void) data;
	(void) pointer;
	probe_log("pointer_axis_value120 axis=%u value120=%d", axis, value120);
}

static const struct wl_pointer_listener pointer_listener = {
	.enter = pointer_handle_enter,
	.leave = pointer_handle_leave,
	.motion = pointer_handle_motion,
	.button = pointer_handle_button,
	.axis = pointer_handle_axis,
	.frame = pointer_handle_frame,
	.axis_source = pointer_handle_axis_source,
	.axis_stop = pointer_handle_axis_stop,
	.axis_discrete = pointer_handle_axis_discrete,
	.axis_value120 = pointer_handle_axis_value120,
};

static void
touch_handle_down(void *data, struct wl_touch *touch, uint32_t serial,
		  uint32_t time, struct wl_surface *surface, int32_t id,
		  wl_fixed_t x, wl_fixed_t y)
{
	(void) data;
	(void) touch;
	(void) time;
	(void) surface;
	probe_log("touch_down serial=%u id=%d x=%.1f y=%.1f", serial, id,
		  wl_fixed_to_double(x), wl_fixed_to_double(y));
}

static void
touch_handle_up(void *data, struct wl_touch *touch, uint32_t serial,
		uint32_t time, int32_t id)
{
	(void) data;
	(void) touch;
	(void) serial;
	(void) time;
	probe_log("touch_up id=%d", id);
}

static void
touch_handle_motion(void *data, struct wl_touch *touch, uint32_t time,
		    int32_t id, wl_fixed_t x, wl_fixed_t y)
{
	(void) data;
	(void) touch;
	(void) time;
	probe_log("touch_motion id=%d x=%.1f y=%.1f", id,
		  wl_fixed_to_double(x), wl_fixed_to_double(y));
}

static void
touch_handle_frame(void *data, struct wl_touch *touch)
{
	(void) data;
	(void) touch;
	probe_log("touch_frame");
}

static void
touch_handle_cancel(void *data, struct wl_touch *touch)
{
	(void) data;
	(void) touch;
	probe_log("touch_cancel");
}

static void
touch_handle_shape(void *data, struct wl_touch *touch, int32_t id,
		   wl_fixed_t major, wl_fixed_t minor)
{
	(void) data;
	(void) touch;
	probe_log("touch_shape id=%d major=%.1f minor=%.1f", id,
		  wl_fixed_to_double(major), wl_fixed_to_double(minor));
}

static void
touch_handle_orientation(void *data, struct wl_touch *touch, int32_t id,
			 wl_fixed_t orientation)
{
	(void) data;
	(void) touch;
	probe_log("touch_orientation id=%d orientation=%.1f", id,
		  wl_fixed_to_double(orientation));
}

static const struct wl_touch_listener touch_listener = {
	.down = touch_handle_down,
	.up = touch_handle_up,
	.motion = touch_handle_motion,
	.frame = touch_handle_frame,
	.cancel = touch_handle_cancel,
	.shape = touch_handle_shape,
	.orientation = touch_handle_orientation,
};

static void
keyboard_handle_keymap(void *data, struct wl_keyboard *keyboard,
		       uint32_t format, int32_t fd, uint32_t size)
{
	(void) data;
	(void) keyboard;
	(void) format;
	(void) size;
	if (fd >= 0)
		close(fd);
	probe_log("keyboard_keymap");
}

static void
keyboard_handle_enter(void *data, struct wl_keyboard *keyboard,
		      uint32_t serial, struct wl_surface *surface,
		      struct wl_array *keys)
{
	(void) data;
	(void) keyboard;
	(void) surface;
	(void) keys;
	state.last_keyboard_serial = serial;
	probe_log("keyboard_enter serial=%u", serial);
	maybe_offer_selection(serial);
}

static void
keyboard_handle_leave(void *data, struct wl_keyboard *keyboard,
		      uint32_t serial, struct wl_surface *surface)
{
	(void) data;
	(void) keyboard;
	(void) serial;
	(void) surface;
	probe_log("keyboard_leave");
}

static void
keyboard_handle_key(void *data, struct wl_keyboard *keyboard, uint32_t serial,
		    uint32_t time, uint32_t key, uint32_t key_state)
{
	(void) data;
	(void) keyboard;
	(void) serial;
	(void) time;
	probe_log("key code=%u state=%u", key, key_state);
}

static void
keyboard_handle_modifiers(void *data, struct wl_keyboard *keyboard,
			  uint32_t serial, uint32_t depressed,
			  uint32_t latched, uint32_t locked, uint32_t group)
{
	(void) data;
	(void) keyboard;
	(void) serial;
	(void) depressed;
	(void) latched;
	(void) locked;
	(void) group;
	probe_log("keyboard_modifiers");
}

static void
keyboard_handle_repeat_info(void *data, struct wl_keyboard *keyboard,
			    int32_t rate, int32_t delay)
{
	(void) data;
	(void) keyboard;
	probe_log("keyboard_repeat_info rate=%d delay=%d", rate, delay);
}

static const struct wl_keyboard_listener keyboard_listener = {
	.keymap = keyboard_handle_keymap,
	.enter = keyboard_handle_enter,
	.leave = keyboard_handle_leave,
	.key = keyboard_handle_key,
	.modifiers = keyboard_handle_modifiers,
	.repeat_info = keyboard_handle_repeat_info,
};

static void
seat_handle_capabilities(void *data, struct wl_seat *seat, uint32_t caps)
{
	(void) data;
	if ((caps & WL_SEAT_CAPABILITY_POINTER) && !state.pointer) {
		state.pointer = wl_seat_get_pointer(seat);
		wl_pointer_add_listener(state.pointer, &pointer_listener, NULL);
		probe_log("seat_capability pointer");
	}
	if ((caps & WL_SEAT_CAPABILITY_TOUCH) && !state.touch) {
		state.touch = wl_seat_get_touch(seat);
		wl_touch_add_listener(state.touch, &touch_listener, NULL);
		probe_log("seat_capability touch");
	}
	if ((caps & WL_SEAT_CAPABILITY_KEYBOARD) && !state.keyboard) {
		state.keyboard = wl_seat_get_keyboard(seat);
		wl_keyboard_add_listener(state.keyboard, &keyboard_listener,
					 NULL);
		probe_log("seat_capability keyboard");
	}
}

static void
seat_handle_name(void *data, struct wl_seat *seat, const char *name)
{
	(void) data;
	(void) seat;
	probe_log("seat_name name=%s", name ? name : "");
}

static const struct wl_seat_listener seat_listener = {
	.capabilities = seat_handle_capabilities,
	.name = seat_handle_name,
};

static void
text_input_handle_enter(void *data, struct zwp_text_input_v3 *text_input,
			struct wl_surface *surface)
{
	(void) data;
	(void) surface;
	probe_log("text_input_enter");
	if (!state.text_input_configured) {
		zwp_text_input_v3_enable(text_input);
		zwp_text_input_v3_set_content_type(
			text_input, ZWP_TEXT_INPUT_V3_CONTENT_HINT_NONE,
			ZWP_TEXT_INPUT_V3_CONTENT_PURPOSE_NORMAL);
		zwp_text_input_v3_set_surrounding_text(text_input, "", 0, 0);
		zwp_text_input_v3_set_cursor_rectangle(text_input, 10, 10, 2, 16);
		zwp_text_input_v3_commit(text_input);
		state.text_input_configured = true;
		probe_log("text_input_enabled");
		wl_display_flush(state.display);
	}
}

static void
text_input_handle_leave(void *data, struct zwp_text_input_v3 *text_input,
			struct wl_surface *surface)
{
	(void) data;
	(void) text_input;
	(void) surface;
	probe_log("text_input_leave");
}

static void
text_input_handle_preedit_string(void *data,
				 struct zwp_text_input_v3 *text_input,
				 const char *text, int32_t cursor_begin,
				 int32_t cursor_end)
{
	(void) data;
	(void) text_input;
	probe_log_text("text_input_preedit", text);
	probe_log("text_input_preedit_cursor begin=%d end=%d", cursor_begin,
		  cursor_end);
}

static void
text_input_handle_commit_string(void *data,
				struct zwp_text_input_v3 *text_input,
				const char *text)
{
	(void) data;
	(void) text_input;
	probe_log_text("text_input_commit", text);
}

static void
text_input_handle_delete_surrounding_text(
	void *data, struct zwp_text_input_v3 *text_input,
	uint32_t before_length, uint32_t after_length)
{
	(void) data;
	(void) text_input;
	probe_log("text_input_delete before=%u after=%u", before_length,
		  after_length);
}

static void
text_input_handle_done(void *data, struct zwp_text_input_v3 *text_input,
		       uint32_t serial)
{
	(void) data;
	(void) text_input;
	probe_log("text_input_done serial=%u", serial);
}

static const struct zwp_text_input_v3_listener text_input_listener = {
	.enter = text_input_handle_enter,
	.leave = text_input_handle_leave,
	.preedit_string = text_input_handle_preedit_string,
	.commit_string = text_input_handle_commit_string,
	.delete_surrounding_text = text_input_handle_delete_surrounding_text,
	.done = text_input_handle_done,
};

static void
fractional_scale_handle_preferred_scale(void *data,
					struct wp_fractional_scale_v1 *object,
					uint32_t scale)
{
	(void) data;
	(void) object;
	probe_log("fractional_preferred scale=%u", scale);
}

static const struct wp_fractional_scale_v1_listener
fractional_scale_listener = {
	.preferred_scale = fractional_scale_handle_preferred_scale,
};

static void
registry_handle_global(void *data, struct wl_registry *registry,
		       uint32_t name, const char *interface, uint32_t version)
{
	(void) data;
	probe_log("global name=%u interface=%s version=%u", name, interface,
		  version);

	if (strcmp(interface, wl_compositor_interface.name) == 0) {
		state.compositor =
			wl_registry_bind(registry, name,
					 &wl_compositor_interface,
					 version < 4 ? version : 4);
	} else if (strcmp(interface, wl_shm_interface.name) == 0) {
		state.shm = wl_registry_bind(registry, name,
					     &wl_shm_interface, 1);
	} else if (strcmp(interface, wl_seat_interface.name) == 0) {
		state.seat = wl_registry_bind(registry, name,
					      &wl_seat_interface,
					      version < 5 ? version : 5);
		wl_seat_add_listener(state.seat, &seat_listener, NULL);
	} else if (strcmp(interface, wl_output_interface.name) == 0 &&
		   !state.output) {
		state.output = wl_registry_bind(registry, name,
						&wl_output_interface,
						version < 4 ? version : 4);
		wl_output_add_listener(state.output, &output_listener, NULL);
	} else if (strcmp(interface, xdg_wm_base_interface.name) == 0 &&
		   !state.wm_base) {
		state.wm_base =
			wl_registry_bind(registry, name, &xdg_wm_base_interface,
					 version < 3 ? version : 3);
		xdg_wm_base_add_listener(state.wm_base,
					 &xdg_wm_base_listener, NULL);
	} else if (strcmp(interface, wl_data_device_manager_interface.name) ==
		   0) {
		state.data_device_manager = wl_registry_bind(
			registry, name, &wl_data_device_manager_interface,
			version < 3 ? version : 3);
	} else if (strcmp(interface, zwp_text_input_manager_v3_interface.name) ==
		   0) {
		state.text_input_manager = wl_registry_bind(
			registry, name, &zwp_text_input_manager_v3_interface,
			version < 2 ? version : 2);
	} else if (strcmp(interface,
			  wp_cursor_shape_manager_v1_interface.name) == 0) {
		state.cursor_shape_manager = wl_registry_bind(
			registry, name, &wp_cursor_shape_manager_v1_interface,
			version < 1 ? version : 1);
	} else if (strcmp(interface,
			  wp_fractional_scale_manager_v1_interface.name) == 0) {
		state.fractional_scale_manager = wl_registry_bind(
			registry, name, &wp_fractional_scale_manager_v1_interface,
			1);
	}
}

static void
registry_handle_global_remove(void *data, struct wl_registry *registry,
			      uint32_t name)
{
	(void) data;
	(void) registry;
	probe_log("global_remove name=%u", name);
}

static const struct wl_registry_listener registry_listener = {
	.global = registry_handle_global,
	.global_remove = registry_handle_global_remove,
};

static void
setup_surface(void)
{
	if (!state.compositor || !state.wm_base || state.surface)
		return;
	state.surface = wl_compositor_create_surface(state.compositor);
	state.xdg_surface =
		xdg_wm_base_get_xdg_surface(state.wm_base, state.surface);
	xdg_surface_add_listener(state.xdg_surface, &xdg_surface_listener,
				 NULL);
	state.xdg_toplevel =
		xdg_surface_get_toplevel(state.xdg_surface);
	xdg_toplevel_add_listener(state.xdg_toplevel,
				  &xdg_toplevel_listener, NULL);
	xdg_toplevel_set_title(state.xdg_toplevel, "uDroid Wayland Probe");
	if (state.data_device_manager) {
		state.data_device = wl_data_device_manager_get_data_device(
			state.data_device_manager, state.seat);
		wl_data_device_add_listener(state.data_device,
					    &data_device_listener, NULL);
	}
	if (state.text_input_manager && state.seat && !state.text_input) {
		state.text_input =
			zwp_text_input_manager_v3_get_text_input(
				state.text_input_manager, state.seat);
		zwp_text_input_v3_add_listener(state.text_input,
					       &text_input_listener, NULL);
	}
	if (state.cursor_shape_manager && state.pointer &&
	    !state.cursor_shape_device) {
		state.cursor_shape_device =
			wp_cursor_shape_manager_v1_get_pointer(
				state.cursor_shape_manager, state.pointer);
	}
	if (state.fractional_scale_manager && !state.fractional_scale) {
		state.fractional_scale =
			wp_fractional_scale_manager_v1_get_fractional_scale(
				state.fractional_scale_manager, state.surface);
		wp_fractional_scale_v1_add_listener(state.fractional_scale,
						    &fractional_scale_listener,
						    NULL);
	}
	wl_surface_commit(state.surface);
	probe_log("surface_created");
	wl_display_flush(state.display);
}

static int
parse_lifetime(int argc, char **argv)
{
	int lifetime = 0;
	int i;

	for (i = 1; i < argc; i++) {
		if (strcmp(argv[i], "--lifetime") == 0 && i + 1 < argc) {
			lifetime = atoi(argv[i + 1]);
			i++;
		} else if (strcmp(argv[i], "--drag-source") == 0) {
			state.start_drag_on_press = true;
		}
	}
	return lifetime;
}

int
main(int argc, char **argv)
{
	struct sigaction sa;
	sigset_t mask;
	int lifetime;

	memset(&state, 0, sizeof(state));
	state.running = true;
	state.log = fopen(PROBE_LOG_PATH, "w");
	if (!state.log) {
		perror("fopen log");
		return 1;
	}
	setvbuf(state.log, NULL, _IOLBF, 0);

	memset(&sa, 0, sizeof(sa));
	sa.sa_handler = handle_signal;
	sigemptyset(&sa.sa_mask);
	sigaction(SIGTERM, &sa, NULL);
	sigaction(SIGINT, &sa, NULL);
	sigaction(SIGALRM, &sa, NULL);
	lifetime = parse_lifetime(argc, argv);
	if (lifetime > 0)
		alarm((unsigned) lifetime);
	/* Keep SIGALRM/SIGTERM able to interrupt blocking dispatch. */
	sigemptyset(&mask);
	sigaddset(&mask, SIGALRM);
	sigaddset(&mask, SIGTERM);
	sigaddset(&mask, SIGINT);
	(void) mask;

	state.display = wl_display_connect(NULL);
	if (!state.display) {
		probe_log("error connect errno=%d", errno);
		return 1;
	}
	state.registry = wl_display_get_registry(state.display);
	wl_registry_add_listener(state.registry, &registry_listener, NULL);
	wl_display_roundtrip(state.display);
	setup_surface();
	wl_display_roundtrip(state.display);
	if (state.pointer && state.cursor_shape_manager &&
	    !state.cursor_shape_device) {
		state.cursor_shape_device =
			wp_cursor_shape_manager_v1_get_pointer(
				state.cursor_shape_manager, state.pointer);
	}
	probe_log("ready protocol_probe=1");
	wl_display_flush(state.display);

	while (state.running && !probe_exit_requested) {
		struct pollfd pfd;
		int poll_result;

		if (wl_display_prepare_read(state.display) != 0) {
			if (wl_display_dispatch_pending(state.display) < 0)
				break;
			continue;
		}
		if (wl_display_flush(state.display) < 0 && errno != EAGAIN) {
			wl_display_cancel_read(state.display);
			break;
		}
		pfd.fd = wl_display_get_fd(state.display);
		pfd.events = POLLIN;
		poll_result = poll(&pfd, 1, 200);
		if (poll_result > 0) {
			if (wl_display_read_events(state.display) < 0)
				break;
		} else {
			wl_display_cancel_read(state.display);
		}
		if (wl_display_dispatch_pending(state.display) < 0)
			break;
		if (access("/tmp/udroid-wayland/wayland-probe.stop", F_OK) == 0)
			break;
	}
	if (!probe_exit_requested && wl_display_get_error(state.display) != 0) {
		uint32_t protocol_id = 0;
		const struct wl_interface *protocol_interface = NULL;
		uint32_t protocol_code = wl_display_get_protocol_error(
			state.display, &protocol_interface, &protocol_id);

		probe_log("dispatch_error errno=%d display_error=%d protocol_code=%u protocol_interface=%s protocol_id=%u",
			  errno, wl_display_get_error(state.display),
			  protocol_code,
			  protocol_interface && protocol_interface->name ?
				  protocol_interface->name : "",
			  protocol_id);
	}
	probe_log("exit");
	wl_display_flush(state.display);
	if (state.surface_buffer)
		wl_buffer_destroy(state.surface_buffer);
	if (state.cursor_surface)
		wl_surface_destroy(state.cursor_surface);
	if (state.cursor_buffer)
		wl_buffer_destroy(state.cursor_buffer);
	if (state.fractional_scale)
		wp_fractional_scale_v1_destroy(state.fractional_scale);
	if (state.fractional_scale_manager)
		wp_fractional_scale_manager_v1_destroy(
			state.fractional_scale_manager);
	if (state.surface)
		wl_surface_destroy(state.surface);
	if (state.xdg_toplevel)
		xdg_toplevel_destroy(state.xdg_toplevel);
	if (state.xdg_surface)
		xdg_surface_destroy(state.xdg_surface);
	if (state.data_source)
		wl_data_source_destroy(state.data_source);
	if (state.data_device)
		wl_data_device_destroy(state.data_device);
	if (state.text_input)
		zwp_text_input_v3_destroy(state.text_input);
	if (state.pointer)
		wl_pointer_destroy(state.pointer);
	if (state.touch)
		wl_touch_destroy(state.touch);
	if (state.keyboard)
		wl_keyboard_destroy(state.keyboard);
	if (state.seat)
		wl_seat_destroy(state.seat);
	if (state.output)
		wl_output_destroy(state.output);
	if (state.data_device_manager)
		wl_data_device_manager_destroy(state.data_device_manager);
	if (state.text_input_manager)
		zwp_text_input_manager_v3_destroy(state.text_input_manager);
	if (state.cursor_shape_device)
		wp_cursor_shape_device_v1_destroy(state.cursor_shape_device);
	if (state.cursor_shape_manager)
		wp_cursor_shape_manager_v1_destroy(state.cursor_shape_manager);
	if (state.wm_base)
		xdg_wm_base_destroy(state.wm_base);
	if (state.shm)
		wl_shm_destroy(state.shm);
	if (state.compositor)
		wl_compositor_destroy(state.compositor);
	if (state.registry)
		wl_registry_destroy(state.registry);
	if (state.display)
		wl_display_disconnect(state.display);
	fclose(state.log);
	return 0;
}
