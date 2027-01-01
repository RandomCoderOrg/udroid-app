#include <android/log.h>
#include <fcntl.h>
#include <limits.h>
#include <stdio.h>
#include <sys/stat.h>
#include <unistd.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdarg.h>
#include <stdlib.h>
#include <string.h>

#include <libweston/libweston.h>

#include "backend_weston.h"
#include "uwayland_backend.h"
#include "udroid_clipboard.h"
#include "udroid_cursor_shape.h"
#include "udroid_input_gestures.h"
#include "udroid_primary_selection.h"
#include "udroid_fractional_scale.h"
#include "udroid_text_input.h"

#define LOG_TAG "uDroid-Wayland"

struct weston_backend_state {
	struct weston_compositor *compositor;
	struct weston_log_context *log_ctx;
};

/* Kiosk shell and screenshooter symbols normally supplied by weston frontend. */
struct weston_config;
extern int wet_shell_init(struct weston_compositor *ec, int *argc, char *argv[]);
extern void screenshooter_create(struct weston_compositor *ec);
WL_EXPORT struct weston_config *wet_get_config(struct weston_compositor *ec);

WL_EXPORT struct weston_config *
wet_get_config(struct weston_compositor *ec)
{
	(void) ec;
	return NULL;
}

WL_EXPORT void
screenshooter_create(struct weston_compositor *ec)
{
	(void) ec;
}

static int
log_android(const char *fmt, va_list ap)
{
	return __android_log_vprint(ANDROID_LOG_INFO, LOG_TAG, fmt, ap);
}

static int
log_android_continue(const char *fmt, va_list ap)
{
	return __android_log_vprint(ANDROID_LOG_INFO, LOG_TAG, fmt, ap);
}

static void
handle_exit(struct weston_compositor *compositor)
{
	wl_display_terminate(compositor->wl_display);
}

static bool
weston_backend_start(struct uwayland_backend *backend,
		     struct wl_display *display, ANativeWindow *window,
		     int width, int height, int refresh)
{
	struct weston_backend_state *state;
	struct weston_compositor *ec = NULL;
	struct weston_seat *seat;
	char *argv[] = { (char *) "uwayland", NULL };
	int argc = 1;

	if (!backend || !display || !window)
		return false;
	if (backend->impl)
		return false;
	state = calloc(1, sizeof(*state));
	if (!state)
		return false;
	backend->impl = state;

	{
		const char *runtime_dir = getenv("XDG_RUNTIME_DIR");
		if (runtime_dir && runtime_dir[0]) {
			char config_path[PATH_MAX];
			int len = snprintf(config_path, sizeof(config_path),
					   "%s/weston.ini", runtime_dir);
			if (len > 0 && (size_t) len < sizeof(config_path)) {
				FILE *config = fopen(config_path, "w");
				if (config) {
					fputs("[shell]\nbackground-color=0xff1e4f8a\n",
					      config);
					fclose(config);
					chmod(config_path, 0600);
					setenv("WESTON_CONFIG_FILE", config_path, 1);
				}
			}
		}
	}

	weston_log_set_handler(log_android, log_android_continue);
	state->log_ctx = weston_log_ctx_create();
	if (!state->log_ctx) {
		__android_log_print(ANDROID_LOG_ERROR, LOG_TAG,
				    "weston_log_ctx_create failed");
		goto fail;
	}

	ec = weston_compositor_create(display, state->log_ctx, backend, NULL);
	if (!ec) {
		__android_log_print(ANDROID_LOG_ERROR, LOG_TAG,
				    "weston_compositor_create failed");
		goto fail;
	}
	state->compositor = ec;
	ec->idle_time = 300;
	ec->default_pointer_grab = NULL;
	ec->exit = handle_exit;
	ec->kb_repeat_rate = 25;
	ec->kb_repeat_delay = 600;
	if (weston_compositor_set_xkb_rule_names(ec, NULL) < 0) {
		__android_log_print(ANDROID_LOG_ERROR, LOG_TAG,
				    "failed to initialize XKB rules");
		goto fail;
	}

	if (udroid_android_backend_init(ec, window, width, height, refresh) < 0) {
		__android_log_print(ANDROID_LOG_ERROR, LOG_TAG,
				    "android backend init failed");
		goto fail;
	}
	if (weston_compositor_backends_loaded(ec) < 0) {
		__android_log_print(ANDROID_LOG_ERROR, LOG_TAG,
				    "weston_compositor_backends_loaded failed");
		goto fail;
	}
	if (udroid_android_backend_start_output(ec) < 0) {
		__android_log_print(ANDROID_LOG_ERROR, LOG_TAG,
				    "android output start failed");
		goto fail;
	}
	if (wet_shell_init(ec, &argc, argv) < 0) {
		__android_log_print(ANDROID_LOG_ERROR, LOG_TAG,
				    "kiosk shell init failed");
		goto fail;
	}

	seat = udroid_android_backend_get_seat();
	if (seat) {
		udroid_clipboard_init(seat);
		udroid_primary_selection_init(ec, seat);
		udroid_text_input_init(ec, seat);
		udroid_cursor_shape_init(ec);
		udroid_input_gestures_init(ec, seat);
	}
	udroid_fractional_scale_init(ec);
	return true;

fail:
	if (state->compositor) {
		weston_compositor_destroy(state->compositor);
		state->compositor = NULL;
	}
	if (state->log_ctx) {
		weston_log_ctx_destroy(state->log_ctx);
		state->log_ctx = NULL;
	}
	free(state);
	backend->impl = NULL;
	return false;
}

static void
weston_backend_stop(struct uwayland_backend *backend)
{
	struct weston_backend_state *state;

	if (!backend || !backend->impl)
		return;
	state = backend->impl;
	if (state->compositor) {
		udroid_guest_drag_cleanup();
		udroid_wayland_host_drag_cleanup();
		udroid_input_gestures_shutdown();
		udroid_fractional_scale_shutdown();
		udroid_cursor_shape_shutdown();
		udroid_text_input_shutdown();
		udroid_primary_selection_shutdown();
		udroid_clipboard_shutdown();
		udroid_android_backend_release_seat();
		weston_compositor_destroy(state->compositor);
		state->compositor = NULL;
	}
	if (state->log_ctx) {
		weston_log_ctx_destroy(state->log_ctx);
		state->log_ctx = NULL;
	}
	free(state);
	backend->impl = NULL;
}

static void
weston_backend_update_surface(ANativeWindow *window, int width, int height)
{
	udroid_android_backend_update_surface(window, width, height);
}

static void
weston_pointer_axis(double dx, double dy, uint32_t source, bool discrete_x,
		    int32_t steps_x, bool discrete_y, int32_t steps_y)
{
	udroid_wayland_pointer_axis(dx, dy, source, discrete_x, steps_x,
				    discrete_y, steps_y);
}

static void
weston_set_clipboard_content(const char *plain, const char *html,
			     const char *uri_list, const void *image,
			     size_t image_len, const char *image_mime,
			     const void *fallback_image,
			     size_t fallback_image_len,
			     const char *fallback_image_mime)
{
	udroid_clipboard_set_android_content(
		plain, html, uri_list, image, image_len, image_mime,
		fallback_image, fallback_image_len, fallback_image_mime);
}

const struct uwayland_backend_ops uwayland_backend_weston_ops = {
	.name = "weston",
	.start = weston_backend_start,
	.stop = weston_backend_stop,
	.update_surface = weston_backend_update_surface,
	.set_output_config = udroid_android_backend_set_output_config,
	.pointer_motion_absolute = udroid_wayland_pointer_motion_absolute,
	.pointer_motion_relative = udroid_wayland_pointer_motion_relative,
	.pointer_axis = weston_pointer_axis,
	.pointer_button = udroid_wayland_pointer_button,
	.key = udroid_wayland_key,
	.touch_down = udroid_wayland_touch_down,
	.touch_motion = udroid_wayland_touch_motion,
	.touch_up = udroid_wayland_touch_up,
	.touch_frame = udroid_wayland_touch_frame,
	.touch_cancel = udroid_wayland_touch_cancel,
	.gesture_swipe_begin = udroid_input_gestures_swipe_begin,
	.gesture_swipe_update = udroid_input_gestures_swipe_update,
	.gesture_swipe_end = udroid_input_gestures_swipe_end,
	.gesture_pinch_begin = udroid_input_gestures_pinch_begin,
	.gesture_pinch_update = udroid_input_gestures_pinch_update,
	.gesture_pinch_end = udroid_input_gestures_pinch_end,
	.gesture_hold_begin = udroid_input_gestures_hold_begin,
	.gesture_hold_end = udroid_input_gestures_hold_end,
	.set_clipboard_content = weston_set_clipboard_content,
	.text_commit = udroid_text_input_commit_text,
	.text_preedit = udroid_text_input_set_preedit,
	.text_delete = udroid_text_input_delete_surrounding,
	.text_action = udroid_text_input_action,
	.drag_begin = udroid_wayland_host_drag_begin,
	.drag_move = udroid_wayland_host_drag_move,
	.drag_drop = udroid_wayland_host_drag_drop,
	.drag_cancel = udroid_wayland_host_drag_cancel,
};
