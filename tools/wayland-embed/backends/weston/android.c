/*
 * Minimal uDroid Android output backend for embedded Weston.
 *
 * Presents the composited output through a CPU copy into an Android
 * ANativeWindow. Input is injected by the uDroid JNI wrapper through the
 * helpers at the bottom of this file.
 */

#include "config.h"

#include <assert.h>
#include <android/log.h>
#include <android/native_window.h>
#include <errno.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

#include <math.h>
#include <libweston/libweston.h>
#include <wayland-server-protocol.h>
#include <libweston/backend.h>
#include <libweston/libweston-internal.h>

#include "pixman-renderer.h"
#include "shared/helpers.h"
#include "shared/timespec-util.h"
#include "shared/weston-drm-fourcc.h"
#include "shared/xalloc.h"
#include "linux-explicit-synchronization.h"
#include "pixel-formats.h"
#include "presentation-time-server-protocol.h"
#include "backend_weston.h"
#include "uwayland_bridge.h"
#include "udroid_fractional_scale.h"

#define DEFAULT_OUTPUT_REPAINT_REFRESH 60000 /* mHz */

struct android_backend;

struct android_head {
	struct weston_head base;
};

struct android_output {
	struct weston_output base;
	struct android_backend *backend;
	struct weston_mode mode;
	struct wl_event_source *finish_frame_timer;
	struct weston_renderbuffer *renderbuffer;
	bool present_failed_logged;
	bool needs_full_present;
};

struct android_backend {
	struct weston_backend base;
	struct weston_compositor *compositor;
	struct weston_seat seat;
	bool has_seat;
	struct android_head *head;
	struct android_output *output;
	struct weston_touch_device *touch_device;
	ANativeWindow *window;
	int width;
	int height;
	int refresh;
	int output_scale;
	int output_density_dpi;
	double output_fractional_scale;
	int output_transform;
	double pointer_x;
	double pointer_y;
	bool client_cursor_visible;
};

static struct android_backend *active_backend;
static struct android_backend *active_backend_candidate;

static const uint32_t android_formats[] = {
	DRM_FORMAT_XBGR8888,
	DRM_FORMAT_ABGR8888,
};

static inline struct android_output *
to_android_output(struct weston_output *base)
{
	return container_of(base, struct android_output, base);
}

static double
android_fractional_scale_for_density(int density_dpi)
{
	double scale;

	if (density_dpi <= 0)
		return 1.0;
	scale = (double) density_dpi / 160.0;
	if (scale < 1.0)
		scale = 1.0;
	if (scale > 4.0)
		scale = 4.0;
	return scale;
}

static int
android_normalize_transform(int transform)
{
	if (transform < 0 || transform > 3)
		return WL_OUTPUT_TRANSFORM_NORMAL;
	return transform;
}

static bool
android_transform_transposes(int transform)
{
	return transform == WL_OUTPUT_TRANSFORM_90 ||
	       transform == WL_OUTPUT_TRANSFORM_270;
}

static void
android_mode_size_for_transform(int surface_width, int surface_height,
				int transform, int *mode_width, int *mode_height)
{
	if (android_transform_transposes(transform)) {
		*mode_width = surface_height;
		*mode_height = surface_width;
	} else {
		*mode_width = surface_width;
		*mode_height = surface_height;
	}
}

static void
android_surface_size_for_mode(int mode_width, int mode_height, int transform,
			      int *surface_width, int *surface_height)
{
	if (android_transform_transposes(transform)) {
		*surface_width = mode_height;
		*surface_height = mode_width;
	} else {
		*surface_width = mode_width;
		*surface_height = mode_height;
	}
}

static int
android_mm_for_pixels(int pixels, int density_dpi)
{
	if (pixels <= 0 || density_dpi <= 0)
		return 0;
	return (int) ((double) pixels * 25.4 / (double) density_dpi + 0.5);
}

static void
android_backend_update_physical_size(struct android_backend *b, int width,
				     int height)
{
	struct weston_head *head;

	if (!b || !b->head)
		return;
	head = &b->head->base;
	weston_head_set_physical_size(
		head, android_mm_for_pixels(width, b->output_density_dpi),
		android_mm_for_pixels(height, b->output_density_dpi));
}

static void
android_backend_announce_geometry(struct android_backend *b)
{
	struct weston_head *head;
	struct weston_output *output;
	struct wl_resource *resource;
	int version;

	if (!b || !b->head || !b->output)
		return;
	head = &b->head->base;
	output = &b->output->base;
	wl_resource_for_each(resource, &head->resource_list) {
		wl_output_send_geometry(
			resource, output->pos.c.x, output->pos.c.y,
			head->mm_width, head->mm_height, head->subpixel,
			head->make, head->model, output->transform);
		version = wl_resource_get_version(resource);
		if (version >= WL_OUTPUT_DONE_SINCE_VERSION)
			wl_output_send_done(resource);
	}
}

static void
android_backend_destroy(struct weston_backend *base);

static void
android_output_destroy(struct weston_output *base);

static int
android_output_switch_mode(struct weston_output *base, struct weston_mode *target);

static int
android_output_start_repaint_loop(struct weston_output *output)
{
	struct timespec ts;

	weston_compositor_read_presentation_clock(output->compositor, &ts);
	weston_output_finish_frame(output, &ts, WP_PRESENTATION_FEEDBACK_INVALID);

	return 0;
}

static int
android_finish_frame_handler(void *data)
{
	struct android_output *output = data;

	weston_output_finish_frame_from_timer(&output->base);
	return 1;
}

static void
android_present_to_buffer(struct android_output *output,
			  struct android_backend *backend,
			  const uint8_t *src, int src_stride, int image_width,
			  int image_height, ANativeWindow_Buffer *buffer)
{
	const uint32_t *src_pixels = (const uint32_t *) src;
	uint32_t *dst_pixels = (uint32_t *) buffer->bits;
	int dst_stride = buffer->stride;
	int dst_width = MIN(buffer->width, buffer->stride);
	int dst_height = buffer->height;
	double scale = backend->output_fractional_scale > 0.0 ?
		backend->output_fractional_scale : 1.0;
	int used_w;
	int used_h;
	int dst_used_w;
	int dst_used_h;
	int copy_w;
	int copy_h;
	int x, y;

	if (android_transform_transposes(backend->output_transform)) {
		used_w = (int) ceil((double) output->base.height * scale);
		used_h = (int) ceil((double) output->base.width * scale);
		dst_used_w = used_h;
		dst_used_h = used_w;
	} else {
		used_w = (int) ceil((double) output->base.width * scale);
		used_h = (int) ceil((double) output->base.height * scale);
		dst_used_w = used_w;
		dst_used_h = used_h;
	}
	used_w = MIN(used_w, image_width);
	used_h = MIN(used_h, image_height);
	dst_used_w = MIN(dst_used_w, dst_width);
	dst_used_h = MIN(dst_used_h, dst_height);
	copy_w = dst_used_w;
	copy_h = dst_used_h;

	for (y = 0; y < copy_h; y++) {
		uint32_t *dst_row = dst_pixels + y * dst_stride;

		for (x = 0; x < copy_w; x++) {
			int sx;
			int sy;

			switch (backend->output_transform) {
			case WL_OUTPUT_TRANSFORM_90:
				sx = y;
				sy = used_h - 1 - x;
				break;
			case WL_OUTPUT_TRANSFORM_180:
				sx = used_w - 1 - x;
				sy = used_h - 1 - y;
				break;
			case WL_OUTPUT_TRANSFORM_270:
				sx = used_w - 1 - y;
				sy = x;
				break;
			case WL_OUTPUT_TRANSFORM_NORMAL:
			default:
				sx = x;
				sy = y;
				break;
			}
			/* Pad any uncovered edge with opaque black. */
			if (sx < 0 || sy < 0 || sx >= image_width ||
			    sy >= image_height)
				dst_row[x] = 0xff000000;
			else
				dst_row[x] = src_pixels[sy * (src_stride / 4) + sx];
		}
		if (copy_w < dst_width)
			memset(dst_row + copy_w, 0, (size_t) (dst_width - copy_w) * 4);
	}
	for (; y < dst_height; y++)
		memset(dst_pixels + y * dst_stride, 0,
		       (size_t) dst_width * 4);
}

static int
android_output_repaint(struct weston_output *output_base)
{
	struct android_output *output = to_android_output(output_base);
	struct android_backend *backend = output->backend;
	struct weston_compositor *ec = output_base->compositor;
	pixman_region32_t damage;
	bool had_damage;
	bool should_present;
	bool presented = false;

	assert(output);

	pixman_region32_init(&damage);
	weston_output_flush_damage_for_primary_plane(output_base, &damage);
	if (!backend->window) {
		/* No Android surface is attached. Leave the frame incomplete
		 * (without arming finish_frame_timer) so clients stop receiving
		 * frame callbacks and the backgrounded preview goes idle.
		 * update_surface() resumes with finish_frame + full damage. */
		pixman_region32_fini(&damage);
		return 0;
	}
	had_damage = pixman_region32_not_empty(&damage);
	ec->renderer->repaint_output(&output->base, &damage, output->renderbuffer);
	pixman_region32_fini(&damage);

	should_present = backend->window && output->renderbuffer &&
			 (had_damage || output->needs_full_present);
	if (should_present) {
		pixman_image_t *image =
			ec->renderer->pixman->renderbuffer_get_image(output->renderbuffer);
		if (image) {
			int width = pixman_image_get_width(image);
			int height = pixman_image_get_height(image);
			int src_stride = pixman_image_get_stride(image);
			const uint8_t *src = (const uint8_t *) pixman_image_get_data(image);
			ANativeWindow_Buffer buffer;
			int lock = ANativeWindow_lock(backend->window, &buffer, NULL);
			int present_result;

			if (lock != 0) {
				present_result = lock;
			} else {
				android_present_to_buffer(output, backend, src,
							  src_stride, width,
							  height, &buffer);
				present_result =
					ANativeWindow_unlockAndPost(backend->window);
			}

			if (present_result == 0) {
				output->present_failed_logged = false;
				output->needs_full_present = false;
				presented = true;
			} else {
				/* Keep the full frame marked dirty and retry on the next
				 * frame if the surface is transiently unavailable. */
				if (!output->present_failed_logged) {
					output->present_failed_logged = true;
					__android_log_print(
						ANDROID_LOG_WARN, "uDroid-Wayland",
						"ANativeWindow present failed: %d for %dx%d",
						present_result, width, height);
				}
				weston_output_schedule_repaint(output_base);
			}
		}
	}

	if (should_present && !presented && !output->present_failed_logged)
		weston_log("android backend: frame %dx%d could not be presented\n",
			   output->mode.width, output->mode.height);

	weston_output_arm_frame_timer(output_base, output->finish_frame_timer);

	return 0;
}

static int
android_output_disable(struct weston_output *base)
{
	struct android_output *output = to_android_output(base);
	struct weston_renderer *renderer;

	assert(output);

	if (!base->enabled)
		return 0;

	if (output->finish_frame_timer) {
		wl_event_source_remove(output->finish_frame_timer);
		output->finish_frame_timer = NULL;
	}
	renderer = base->compositor->renderer;
	if (renderer && renderer->type == WESTON_RENDERER_PIXMAN) {
		if (output->renderbuffer) {
			weston_renderbuffer_unref(output->renderbuffer);
			output->renderbuffer = NULL;
		}
		renderer->pixman->output_destroy(base);
	}
	return 0;
}

static void
android_output_destroy(struct weston_output *base)
{
	struct android_output *output = to_android_output(base);
	struct android_backend *backend = output->backend;

	assert(output);
	android_output_disable(&output->base);
	weston_output_release(&output->base);
	if (backend && backend->output == output)
		backend->output = NULL;
	free(output);
}

static int
android_output_enable(struct weston_output *base)
{
	struct android_output *output = to_android_output(base);
	struct android_backend *backend = output->backend;
	const struct pixman_renderer_interface *pixman;
	const struct pixman_renderer_output_options options = {
		.use_shadow = true,
		.fb_size = {
			.width = base->current_mode->width,
			.height = base->current_mode->height,
		},
		.format = pixel_format_get_info(android_formats[0]),
	};
	struct wl_event_loop *loop;
	int ret;

	assert(output);

	loop = wl_display_get_event_loop(backend->compositor->wl_display);
	output->finish_frame_timer =
		wl_event_loop_add_timer(loop, android_finish_frame_handler, output);
	if (!output->finish_frame_timer) {
		weston_log("android backend: failed to add frame timer\n");
		return -1;
	}

	pixman = backend->compositor->renderer->pixman;
	ret = pixman->output_create(base, &options);
	if (ret < 0) {
		weston_log("android backend: pixman output_create failed\n");
		wl_event_source_remove(output->finish_frame_timer);
		output->finish_frame_timer = NULL;
		return -1;
	}
	output->renderbuffer =
		pixman->create_image(base, options.format, options.fb_size.width,
				     options.fb_size.height);
	if (!output->renderbuffer) {
		weston_log("android backend: pixman create_image failed\n");
		pixman->output_destroy(base);
		wl_event_source_remove(output->finish_frame_timer);
		output->finish_frame_timer = NULL;
		return -1;
	}
	output->needs_full_present = true;

	if (backend->window) {
		ANativeWindow_setBuffersGeometry(backend->window, backend->width,
						 backend->height,
						 WINDOW_FORMAT_RGBX_8888);
	}

	return 0;
}

static void
android_backend_destroy(struct weston_backend *base)
{
	struct android_backend *b = container_of(base, struct android_backend, base);
	struct weston_compositor *ec = b->compositor;

	wl_list_remove(&b->base.link);

	if (b->output) {
		weston_output_destroy(&b->output->base);
		b->output = NULL;
	}
	if (b->head) {
		weston_head_release(&b->head->base);
		free(b->head);
		b->head = NULL;
	}
	if (b->touch_device) {
		weston_touch_device_destroy(b->touch_device);
		b->touch_device = NULL;
	}
	if (b->has_seat) {
		weston_seat_release(&b->seat);
		b->has_seat = false;
	}
	if (active_backend == b)
		active_backend = NULL;
	if (active_backend_candidate == b)
		active_backend_candidate = NULL;
	if (b->window)
		ANativeWindow_release(b->window);
	(void) ec;
	free(b);
}

int
udroid_android_backend_init(struct weston_compositor *ec, ANativeWindow *window,
			    int width, int height, int refresh)
{
	struct android_backend *b;
	struct android_head *head;
	int ret;

	if (!ec || !window || width <= 0 || height <= 0)
		return -1;
	if (active_backend)
		return -1;

	b = zalloc(sizeof(*b));
	if (!b)
		return -1;
	b->compositor = ec;
	b->window = window;
	b->width = width;
	b->height = height;
	b->refresh = refresh > 0 ? MIN(refresh, 1000000) : DEFAULT_OUTPUT_REPAINT_REFRESH;
	b->output_scale = 1;
	b->output_density_dpi = 0;
	{
		const char *scale_value = getenv("UDROID_OUTPUT_SCALE");
		const char *dpi_value = getenv("UDROID_OUTPUT_DENSITY_DPI");
		const char *transform_value = getenv("UDROID_OUTPUT_TRANSFORM");
		if (scale_value) {
			int scale = atoi(scale_value);
			if (scale >= 1 && scale <= 4)
				b->output_scale = scale;
		}
		if (dpi_value) {
			int dpi = atoi(dpi_value);
			if (dpi >= 0)
				b->output_density_dpi = dpi;
		}
		if (transform_value)
			b->output_transform =
				android_normalize_transform(atoi(transform_value));
	}
	b->output_fractional_scale =
		android_fractional_scale_for_density(b->output_density_dpi);
	active_backend_candidate = b;
	ANativeWindow_acquire(window);
	ANativeWindow_setBuffersGeometry(window, width, height, WINDOW_FORMAT_RGBX_8888);

	wl_list_insert(&ec->backend_list, &b->base.link);
	b->base.supported_presentation_clocks = WESTON_PRESENTATION_CLOCKS_SOFTWARE;
	b->base.destroy = android_backend_destroy;

	if (!ec->renderer) {
		ret = weston_compositor_init_renderer(ec, WESTON_RENDERER_PIXMAN, NULL);
		if (ret < 0) {
			weston_log("android backend: failed to initialize pixman renderer\n");
			goto err;
		}
		if (linux_explicit_synchronization_setup(ec) < 0)
			weston_log("android backend: explicit sync setup failed\n");
	}

	weston_seat_init(&b->seat, ec, "default");
	b->has_seat = true;
	weston_seat_init_pointer(&b->seat);
	if (weston_seat_init_keyboard(&b->seat, NULL) < 0) {
		weston_log("android backend: failed to initialize keyboard\n");
		goto err;
	}
	weston_seat_init_touch(&b->seat);
	b->touch_device = weston_touch_create_touch_device(
		b->seat.touch_state, "udroid-touch", b, NULL);
	if (!b->touch_device) {
		weston_log("android backend: failed to initialize touch device\n");
		goto err;
	}
	b->pointer_x = width / 2.0;
	b->pointer_y = height / 2.0;

	head = zalloc(sizeof(*head));
	if (!head)
		goto err;
	weston_head_init(&head->base, "android");
	head->base.backend = &b->base;
	weston_head_set_connection_status(&head->base, true);
	weston_head_set_monitor_strings(&head->base, "uDroid", "Android", NULL);
	weston_head_set_supported_eotf_mask(&head->base, WESTON_EOTF_MODE_ALL_MASK);
	weston_head_set_supported_colorimetry_mask(&head->base,
						   WESTON_COLORIMETRY_MODE_ALL_MASK);
	b->head = head;
	android_backend_update_physical_size(b, width, height);
	weston_compositor_add_head(ec, &head->base);
	return 0;

err:
	android_backend_destroy(&b->base);
	return -1;
}

void
udroid_android_backend_release_seat(void)
{
	struct android_backend *b = active_backend;

	if (!b || !b->has_seat)
		return;
	if (b->touch_device) {
		weston_touch_device_destroy(b->touch_device);
		b->touch_device = NULL;
	}
	weston_seat_release(&b->seat);
	b->has_seat = false;
}

struct weston_seat *
udroid_android_backend_get_seat(void)
{
	struct android_backend *b = active_backend;

	return b ? &b->seat : NULL;
}

void
udroid_android_backend_update_surface(ANativeWindow *window, int width, int height)
{
	struct android_backend *b = active_backend;
	struct weston_mode mode;
	bool geometry_only = window == NULL && width > 0 && height > 0;
	bool window_changed = false;
	bool have_output;

	if (!b) {
		if (window)
			ANativeWindow_release(window);
		return;
	}
	__android_log_print(ANDROID_LOG_DEBUG, "uDroid-Wayland",
			    "update_surface window=%p size=%dx%d%s", (void *) window,
			    width, height, geometry_only ? " (geometry)" : "");

	have_output = b->output && width > 0 && height > 0;

	if (!geometry_only) {
		window_changed = b->window != window;
		if (window_changed) {
			if (b->window)
				ANativeWindow_release(b->window);
			b->window = window;
			if (window && have_output) {
				struct weston_output *output = &b->output->base;

				b->output->needs_full_present = true;
				weston_output_damage(output);
				if (output->repaint_status ==
				    REPAINT_AWAITING_COMPLETION)
					weston_output_finish_frame(
						output, NULL,
						WP_PRESENTATION_FEEDBACK_INVALID);
			}
		}
	}

	if (!b->window)
		return;
	if (width > 0 && height > 0) {
		b->width = width;
		b->height = height;
	}
	ANativeWindow_setBuffersGeometry(b->window, b->width, b->height,
					 WINDOW_FORMAT_RGBX_8888);
	if (!have_output)
		return;
	android_mode_size_for_transform(b->width, b->height,
					b->output_transform, &mode.width,
					&mode.height);
	if (b->output->base.current_mode &&
	    b->output->base.current_mode->width == mode.width &&
	    b->output->base.current_mode->height == mode.height)
		return;

	mode.refresh = b->refresh;
	mode.flags = WL_OUTPUT_MODE_CURRENT | WL_OUTPUT_MODE_PREFERRED;
	android_backend_update_physical_size(b, b->width, b->height);
	if (weston_output_mode_set_native(&b->output->base, &mode,
					  b->output_scale) < 0)
		weston_log("android backend: failed to resize output to %dx%d\n",
			   width, height);
	else
		android_backend_announce_geometry(b);
}

void
udroid_android_backend_set_output_config(int scale, int density_dpi, int transform)
{
	struct android_backend *b = active_backend;
	struct weston_output *output;
	struct weston_mode mode;
	int mode_width;
	int mode_height;

	if (!b)
		return;
	if (scale < 1)
		scale = 1;
	if (scale > 4)
		scale = 4;
	if (density_dpi < 0)
		density_dpi = 0;
	transform = android_normalize_transform(transform);
	if (b->output_scale == scale && b->output_density_dpi == density_dpi &&
	    b->output_transform == transform)
		return;
	b->output_scale = scale;
	b->output_density_dpi = density_dpi;
	b->output_fractional_scale =
		android_fractional_scale_for_density(density_dpi);
	b->output_transform = transform;
	android_backend_update_physical_size(b, b->width, b->height);
	android_mode_size_for_transform(b->width, b->height, transform,
					&mode_width, &mode_height);
	if (!b->output) {
		udroid_fractional_scale_set_scale(b->output_fractional_scale);
		__android_log_print(ANDROID_LOG_INFO, "uDroid-Wayland",
				    "output config: scale=%d densityDpi=%d head=%dx%dmm fractional=%.4f transform=%d",
				    scale, density_dpi, b->head->base.mm_width,
				    b->head->base.mm_height,
				    b->output_fractional_scale, transform);
		return;
	}
	output = &b->output->base;
	output->fractional_scale = b->output_fractional_scale;
	output->transform = transform;
	mode = b->output->mode;
	mode.width = mode_width;
	mode.height = mode_height;
	mode.refresh = b->refresh;
	mode.flags = WL_OUTPUT_MODE_CURRENT | WL_OUTPUT_MODE_PREFERRED;
	if (weston_output_mode_set_native(output, &mode, scale) < 0) {
		weston_log("android backend: failed to set output scale %d\n",
			   scale);
		return;
	}
	udroid_fractional_scale_set_scale(b->output_fractional_scale);
	b->output->needs_full_present = true;
	weston_output_damage(output);
	android_backend_announce_geometry(b);
	__android_log_print(ANDROID_LOG_INFO, "uDroid-Wayland",
			    "output config: scale=%d densityDpi=%d mode=%dx%d logical=%dx%d head=%dx%dmm fractional=%.4f transform=%d",
			    scale, density_dpi, b->output->mode.width,
			    b->output->mode.height, output->width,
			    output->height, b->head->base.mm_width,
			    b->head->base.mm_height,
			    b->output_fractional_scale, transform);
}

int
udroid_android_backend_start_output(struct weston_compositor *ec)
{
	struct android_backend *b = active_backend_candidate;
	struct android_output *output;

	if (!ec || !b || b->output)
		return -1;
	output = zalloc(sizeof(*output));
	if (!output)
		return -1;
	weston_output_init(&output->base, ec, "android");
	output->base.backend = &b->base;
	output->backend = b;
	output->base.destroy = android_output_destroy;
	output->base.disable = android_output_disable;
	output->base.enable = android_output_enable;
	output->base.attach_head = NULL;
	output->base.repaint_only_on_capture = false;

	weston_output_set_scale(&output->base, b->output_scale);
	weston_output_set_fractional_scale(&output->base,
					    b->output_fractional_scale);
	weston_output_set_transform(&output->base, b->output_transform);
	udroid_fractional_scale_set_scale(b->output_fractional_scale);

	output->mode.flags = WL_OUTPUT_MODE_CURRENT | WL_OUTPUT_MODE_PREFERRED;
	android_mode_size_for_transform(b->width, b->height,
					b->output_transform, &output->mode.width,
					&output->mode.height);
	output->mode.refresh = b->refresh;
	wl_list_insert(&output->base.mode_list, &output->mode.link);
	output->base.current_mode = &output->mode;
	output->base.start_repaint_loop = android_output_start_repaint_loop;
	output->base.repaint = android_output_repaint;
	output->base.assign_planes = NULL;
	output->base.set_backlight = NULL;
	output->base.set_dpms = NULL;
	output->base.switch_mode = android_output_switch_mode;

	if (weston_output_attach_head(&output->base, &b->head->base) < 0) {
		weston_log("android backend: failed to attach head\n");
		weston_output_release(&output->base);
		free(output);
		return -1;
	}
	b->output = output;
	active_backend = b;
	if (weston_output_enable(&output->base) < 0) {
		weston_log("android backend: failed to enable output\n");
		active_backend = NULL;
		b->output = NULL;
		return -1;
	}
	__android_log_print(ANDROID_LOG_INFO, "uDroid-Wayland",
			    "android output: scale=%d densityDpi=%d mode=%dx%d logical=%dx%d head=%dx%dmm fractional=%.4f transform=%d",
			    output->base.current_scale, b->output_density_dpi,
			    output->base.current_mode->width,
			    output->base.current_mode->height,
			    output->base.width, output->base.height,
			    b->head->base.mm_width, b->head->base.mm_height,
			    b->output_fractional_scale, b->output_transform);
	return 0;
}

static int
android_output_switch_mode(struct weston_output *base, struct weston_mode *target)
{
	struct android_output *output = to_android_output(base);
	struct android_backend *backend = output->backend;
	const struct pixman_renderer_interface *pixman;
	struct pixman_renderer_output_options options;
	struct weston_size fb_size;
	int width;
	int height;

	if (!output || !target || target->width <= 0 || target->height <= 0)
		return -1;

	width = target->width;
	height = target->height;
	if (output->mode.width == width && output->mode.height == height &&
	    (target->refresh == 0 || output->mode.refresh == target->refresh))
		return 0;

	output->mode.width = width;
	output->mode.height = height;
	if (target->refresh > 0)
		output->mode.refresh = target->refresh;
	output->mode.flags = WL_OUTPUT_MODE_CURRENT | WL_OUTPUT_MODE_PREFERRED;
	base->current_mode = &output->mode;
	android_surface_size_for_mode(width, height, backend->output_transform,
				      &backend->width, &backend->height);

	if (output->renderbuffer) {
		weston_renderbuffer_unref(output->renderbuffer);
		output->renderbuffer = NULL;
	}

	if (backend->window) {
		ANativeWindow_setBuffersGeometry(backend->window, backend->width,
						 backend->height,
						 WINDOW_FORMAT_RGBX_8888);
	}

	fb_size.width = width;
	fb_size.height = height;
	weston_renderer_resize_output(base, &fb_size, NULL);

	pixman = backend->compositor->renderer->pixman;
	memset(&options, 0, sizeof(options));
	options.use_shadow = true;
	options.fb_size = fb_size;
	options.format = pixel_format_get_info(android_formats[0]);
	output->renderbuffer =
		pixman->create_image(base, options.format, width, height);
	if (!output->renderbuffer) {
		weston_log("android backend: failed to recreate renderbuffer\n");
		return -1;
	}
	output->needs_full_present = true;

	weston_output_schedule_repaint(base);
	return 0;
}

static struct timespec
android_now(void)
{
	struct timespec ts;

	clock_gettime(CLOCK_MONOTONIC, &ts);
	return ts;
}

static struct weston_coord_global
android_surface_to_global(struct android_backend *b, double x, double y)
{
	struct weston_coord_global pos;
	double scale = b->output_fractional_scale > 0.0 ?
		b->output_fractional_scale : 1.0;

	/* Android surface coordinates already follow the display orientation,
	 * which matches the compositor's logical output orientation. */
	pos.c = weston_coord(x / scale, y / scale);
	return pos;
}

void
udroid_wayland_pointer_motion_absolute(double x, double y)
{
	struct android_backend *b = active_backend;
	struct weston_coord_global pos;
	struct timespec ts;

	if (!b || !b->has_seat || !b->output)
		return;
	b->pointer_x = MIN(MAX(x, 0.0), (double) b->width);
	b->pointer_y = MIN(MAX(y, 0.0), (double) b->height);
	pos = android_surface_to_global(b, b->pointer_x, b->pointer_y);
	ts = android_now();
	notify_motion_absolute(&b->seat, &ts, pos);
	notify_pointer_frame(&b->seat);
}

void
udroid_wayland_pointer_motion_relative(double dx, double dy)
{
	struct android_backend *b = active_backend;

	if (!b)
		return;
	udroid_wayland_pointer_motion_absolute(b->pointer_x + dx, b->pointer_y + dy);
}

void
udroid_wayland_pointer_button(unsigned int button, bool pressed)
{
	struct android_backend *b = active_backend;
	struct timespec ts;

	if (!b || !b->has_seat)
		return;
	ts = android_now();
	notify_button(&b->seat, &ts, (int32_t) button,
		      pressed ? WL_POINTER_BUTTON_STATE_PRESSED
			      : WL_POINTER_BUTTON_STATE_RELEASED);
	notify_pointer_frame(&b->seat);
}

void
udroid_wayland_key(unsigned int keycode, bool pressed)
{
	struct android_backend *b = active_backend;
	struct timespec ts;

	if (!b || !b->has_seat)
		return;
	ts = android_now();
	notify_key(&b->seat, &ts, keycode,
		   pressed ? WL_KEYBOARD_KEY_STATE_PRESSED
			   : WL_KEYBOARD_KEY_STATE_RELEASED,
		   STATE_UPDATE_AUTOMATIC);
}
void
udroid_wayland_pointer_axis(double dx, double dy, uint32_t source,
			    bool discrete_x, int32_t dx_steps,
			    bool discrete_y, int32_t dy_steps)
{
	struct android_backend *b = active_backend;
	struct weston_pointer_axis_event event;
	struct timespec ts;

	if (!b || !b->has_seat || !b->output)
		return;
	ts = android_now();
	notify_axis_source(&b->seat, source);
	if (dx != 0.0) {
		memset(&event, 0, sizeof(event));
		event.axis = WL_POINTER_AXIS_HORIZONTAL_SCROLL;
		event.value = dx;
		event.has_discrete = discrete_x;
		event.discrete = dx_steps;
		notify_axis(&b->seat, &ts, &event);
	}
	if (dy != 0.0) {
		memset(&event, 0, sizeof(event));
		event.axis = WL_POINTER_AXIS_VERTICAL_SCROLL;
		event.value = dy;
		event.has_discrete = discrete_y;
		event.discrete = dy_steps;
		notify_axis(&b->seat, &ts, &event);
	}
	notify_pointer_frame(&b->seat);
}

static void
touch_coord(struct android_backend *b, double x, double y,
	    struct weston_coord_global *pos)
{
	x = MIN(MAX(x, 0.0), (double) b->width);
	y = MIN(MAX(y, 0.0), (double) b->height);
	*pos = android_surface_to_global(b, x, y);
}

void
udroid_wayland_touch_down(double x, double y, int32_t id)
{
	struct android_backend *b = active_backend;
	struct weston_coord_global pos;
	struct timespec ts;

	if (!b || !b->touch_device || !b->output)
		return;
	touch_coord(b, x, y, &pos);
	ts = android_now();
	notify_touch(b->touch_device, &ts, id, &pos, WL_TOUCH_DOWN);
}

void
udroid_wayland_touch_motion(double x, double y, int32_t id)
{
	struct android_backend *b = active_backend;
	struct weston_coord_global pos;
	struct timespec ts;

	if (!b || !b->touch_device || !b->output)
		return;
	touch_coord(b, x, y, &pos);
	ts = android_now();
	notify_touch(b->touch_device, &ts, id, &pos, WL_TOUCH_MOTION);
}

void
udroid_wayland_touch_up(int32_t id)
{
	struct android_backend *b = active_backend;
	struct timespec ts;

	if (!b || !b->touch_device)
		return;
	ts = android_now();
	notify_touch(b->touch_device, &ts, id, NULL, WL_TOUCH_UP);
}

void
udroid_wayland_touch_frame(void)
{
	struct android_backend *b = active_backend;

	if (!b || !b->touch_device)
		return;
	notify_touch_frame(b->touch_device);
}

void
udroid_wayland_touch_cancel(void)
{
	struct android_backend *b = active_backend;

	if (!b || !b->touch_device)
		return;
	notify_touch_cancel(b->touch_device);
}

void
udroid_pointer_cursor_changed(void *pointer, bool visible)
{
	struct android_backend *b = active_backend;

	(void) pointer;
	if (!b)
		return;
	if (b->client_cursor_visible == visible)
		return;
	b->client_cursor_visible = visible;
	udroid_bridge_on_pointer_cursor_visible(visible);
}
