/*
 * Host-originated Wayland drag source for Android DragEvent drops.
 *
 * A host source is a weston_data_source without a Wayland client resource:
 * Android owns the drag gesture and drop target, while participating guest
 * clients receive normal wl_data_device/data_offer events from Weston.
 */
#include "config.h"

#include <android/log.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>

#include <libweston/libweston.h>
#include <libweston/backend.h>
#include <libweston/libweston-internal.h>
#include "shared/helpers.h"

#include "backend_weston.h"
#include "udroid_clipboard.h"

#define LOG_TAG "uDroid-Wayland"
#define HOST_DRAG_BUTTON 272 /* BTN_LEFT */
/* Give clients that prefetch wl_data_offer data before wl_data_device.drop
 * a brief window after the host payload arrives before the drop event. */
#define HOST_DRAG_DROP_SETTLE_MS 150

struct host_drag_pending_send {
	struct wl_list link;
	char *mime;
	int fd;
};

struct host_drag_source {
	struct weston_data_source base;
	struct udroid_clipboard_data *data;
	struct wl_list pending_sends;
};

static struct host_drag_source *host_drag_source;
static struct weston_seat *host_drag_seat;
static struct weston_pointer *host_drag_pointer;
static struct wl_event_source *host_drag_release_timer;
static bool host_drag_active;

static void
host_drag_pending_clear(struct host_drag_source *source)
{
	struct host_drag_pending_send *pending;
	struct host_drag_pending_send *tmp;

	wl_list_for_each_safe(pending, tmp, &source->pending_sends, link) {
		wl_list_remove(&pending->link);
		if (pending->fd >= 0)
			close(pending->fd);
		free(pending->mime);
		free(pending);
	}
}

static bool
host_drag_pending_add(struct host_drag_source *source, const char *mime,
		      int32_t fd)
{
	struct host_drag_pending_send *pending = calloc(1, sizeof(*pending));

	if (!pending)
		return false;
	pending->mime = strdup(mime ? mime : "");
	if (!pending->mime) {
		free(pending);
		return false;
	}
	pending->fd = fd;
	wl_list_insert(source->pending_sends.prev, &pending->link);
	return true;
}

static void
host_drag_pending_flush(struct host_drag_source *source)
{
	struct host_drag_pending_send *pending;
	struct host_drag_pending_send *tmp;

	if (!source->data) {
		host_drag_pending_clear(source);
		return;
	}
	wl_list_for_each_safe(pending, tmp, &source->pending_sends, link) {
		wl_list_remove(&pending->link);
		udroid_clipboard_data_send(source->data, pending->mime,
					   pending->fd);
		free(pending->mime);
		free(pending);
	}
}

static void
host_drag_source_destroy(struct host_drag_source *source)
{
	char **mime;

	if (!source)
		return;
	if (host_drag_source == source)
		host_drag_source = NULL;
	wl_signal_emit_mutable(&source->base.destroy_signal, &source->base);
	host_drag_pending_clear(source);
	wl_array_for_each(mime, &source->base.mime_types)
		free(*mime);
	wl_array_release(&source->base.mime_types);
	udroid_clipboard_data_unref(source->data);
	free(source);
}

static void
host_drag_release_pointer(struct weston_pointer *pointer)
{
	struct weston_pointer_grab *grab;
	struct timespec ts;

	if (!pointer || !pointer->grab)
		return;
	clock_gettime(CLOCK_MONOTONIC, &ts);
	if (pointer->button_count == 0) {
		pointer->grab_button = HOST_DRAG_BUTTON;
		pointer->grab_pos = pointer->pos;
		pointer->button_count = 1;
	}
	grab = pointer->grab;
	pointer->button_count = 0;
	if (grab->interface && grab->interface->button)
		grab->interface->button(grab, &ts, HOST_DRAG_BUTTON,
					WL_POINTER_BUTTON_STATE_RELEASED);
}

static void
host_drag_source_accept(struct weston_data_source *source, uint32_t serial,
			const char *mime_type)
{
	(void) source;
	(void) serial;
	(void) mime_type;
}

static void
host_drag_source_send(struct weston_data_source *source, const char *mime_type,
		      int32_t fd)
{
	struct host_drag_source *host =
		container_of(source, struct host_drag_source, base);

	if (host->data) {
		udroid_clipboard_data_send(host->data, mime_type, fd);
		return;
	}
	/* Android only exposes ClipData on ACTION_DROP, but Wayland clients
	 * such as Chromium may prefetch offered MIME data before the drop.
	 * Keep their pipe fds open and satisfy them once host_drag_drop()
	 * supplies the payload. */
	if (!host_drag_pending_add(host, mime_type, fd))
		close(fd);
}

static void
host_drag_source_cancel(struct weston_data_source *source)
{
	(void) source;
}

static struct host_drag_source *
host_drag_source_create(const char *newline_mimes, struct weston_seat *seat)
{
	struct host_drag_source *source;
	char *copy;
	char *save;
	char *mime;

	if (!newline_mimes || !*newline_mimes)
		return NULL;
	source = calloc(1, sizeof(*source));
	if (!source)
		return NULL;
	wl_signal_init(&source->base.destroy_signal);
	wl_array_init(&source->base.mime_types);
	wl_list_init(&source->pending_sends);
	source->base.resource = NULL;
	source->base.offer = NULL;
	source->base.seat = seat;
	source->base.accepted = false;
	source->base.actions_set = false;
	source->base.dnd_actions = WL_DATA_DEVICE_MANAGER_DND_ACTION_COPY;
	source->base.current_dnd_action = WL_DATA_DEVICE_MANAGER_DND_ACTION_NONE;
	source->base.compositor_action = WL_DATA_DEVICE_MANAGER_DND_ACTION_COPY;
	source->base.set_selection = false;
	source->base.accept = host_drag_source_accept;
	source->base.send = host_drag_source_send;
	source->base.cancel = host_drag_source_cancel;

	copy = strdup(newline_mimes);
	if (!copy)
		goto err;
	save = NULL;
	for (mime = strtok_r(copy, "\n", &save); mime;
	     mime = strtok_r(NULL, "\n", &save)) {
		char **slot;
		if (!*mime)
			continue;
		slot = wl_array_add(&source->base.mime_types, sizeof(*slot));
		if (!slot)
			goto err_copy;
		*slot = strdup(mime);
		if (!*slot)
			goto err_copy;
	}
	free(copy);
	if (source->base.mime_types.size == 0)
		goto err;
	return source;

err_copy:
	free(copy);
err:
	host_drag_source_destroy(source);
	return NULL;
}

bool
udroid_wayland_host_drag_begin(const char *newline_mime_types, double x,
			       double y)
{
	struct weston_seat *seat = udroid_android_backend_get_seat();
	struct weston_pointer *pointer;
	struct host_drag_source *source;
	struct timespec ts;

	if (!seat || !newline_mime_types || !*newline_mime_types)
		return false;
	pointer = weston_seat_get_pointer(seat);
	if (!pointer)
		return false;
	if (host_drag_active)
		udroid_wayland_host_drag_cancel();
	if (host_drag_source) {
		host_drag_source_destroy(host_drag_source);
		host_drag_source = NULL;
	}
	source = host_drag_source_create(newline_mime_types, seat);
	if (!source)
		return false;

	host_drag_source = source;
	host_drag_seat = seat;
	host_drag_pointer = pointer;
	udroid_wayland_pointer_motion_absolute(x, y);
	clock_gettime(CLOCK_MONOTONIC, &ts);
	if (pointer->button_count == 0) {
		pointer->grab_button = HOST_DRAG_BUTTON;
		pointer->grab_time = ts;
		pointer->grab_pos = pointer->pos;
		pointer->button_count = 1;
	}
	if (weston_pointer_start_drag(pointer, &source->base, NULL, NULL) < 0) {
		__android_log_print(ANDROID_LOG_WARN, LOG_TAG,
				    "host drag start failed");
		pointer->button_count = 0;
		host_drag_source_destroy(source);
		host_drag_pointer = NULL;
		host_drag_seat = NULL;
		return false;
	}
	host_drag_active = true;
	return true;
}

void
udroid_wayland_host_drag_move(double x, double y)
{
	if (!host_drag_active || !host_drag_pointer)
		return;
	udroid_wayland_pointer_motion_absolute(x, y);
}

static void
host_drag_remove_release_timer(void)
{
	if (!host_drag_release_timer)
		return;
	wl_event_source_remove(host_drag_release_timer);
	host_drag_release_timer = NULL;
}

static void
host_drag_finish_release(void)
{
	host_drag_remove_release_timer();
	if (!host_drag_active || !host_drag_pointer || !host_drag_seat)
		return;
	host_drag_release_pointer(host_drag_pointer);
	host_drag_pointer = NULL;
	host_drag_seat = NULL;
	host_drag_active = false;
}

static int
host_drag_release_timer_handler(void *data)
{
	(void) data;
	host_drag_finish_release();
	return 0;
}

void
udroid_wayland_host_drag_drop(const char *plain, const char *html,
			      const char *uri_list, const void *image,
			      size_t image_len, const char *image_mime,
			      const void *fallback_image,
			      size_t fallback_image_len,
			      const char *fallback_image_mime, double x, double y)
{
	if (!host_drag_active || !host_drag_source || !host_drag_pointer ||
	    !host_drag_seat || host_drag_release_timer)
		return;
	udroid_clipboard_data_unref(host_drag_source->data);
	host_drag_source->data = udroid_clipboard_data_create(
		plain, html, uri_list, image, image_len, image_mime,
		fallback_image, fallback_image_len, fallback_image_mime);
	host_drag_pending_flush(host_drag_source);
	udroid_wayland_pointer_motion_absolute(x, y);
	/* Some Wayland destinations only call wl_data_offer.accept() and never
	 * send set_actions(). Treat an accepted offer as copy so the drop is
	 * delivered instead of being discarded as action NONE. */
	if (host_drag_source->base.accepted &&
	    host_drag_source->base.current_dnd_action ==
		    WL_DATA_DEVICE_MANAGER_DND_ACTION_NONE)
		host_drag_source->base.current_dnd_action =
			WL_DATA_DEVICE_MANAGER_DND_ACTION_COPY;
	{
		struct wl_event_loop *loop =
			wl_display_get_event_loop(
				host_drag_seat->compositor->wl_display);

		if (loop)
			host_drag_release_timer = wl_event_loop_add_timer(
				loop, host_drag_release_timer_handler, NULL);
		if (host_drag_release_timer &&
		    wl_event_source_timer_update(
			    host_drag_release_timer,
			    HOST_DRAG_DROP_SETTLE_MS) == 0)
			return;
		host_drag_remove_release_timer();
	}
	host_drag_finish_release();
}

void
udroid_wayland_host_drag_cancel(void)
{
	host_drag_remove_release_timer();
	if (!host_drag_active || !host_drag_pointer || !host_drag_seat)
		return;
	if (host_drag_source)
		host_drag_source->base.accepted = false;
	host_drag_release_pointer(host_drag_pointer);
	host_drag_pointer = NULL;
	host_drag_seat = NULL;
	host_drag_active = false;
}

void
udroid_wayland_host_drag_cleanup(void)
{
	host_drag_remove_release_timer();
	if (host_drag_active)
		udroid_wayland_host_drag_cancel();
	if (host_drag_source) {
		host_drag_source_destroy(host_drag_source);
		host_drag_source = NULL;
	}
	host_drag_pointer = NULL;
	host_drag_seat = NULL;
}
