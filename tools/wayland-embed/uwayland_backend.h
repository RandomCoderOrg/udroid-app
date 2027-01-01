#ifndef UWAYLAND_BACKEND_H
#define UWAYLAND_BACKEND_H

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#include <android/native_window.h>
#include <wayland-server.h>

/*
 * Compositor backend interface.
 *
 * The host/JNI layer (udroid_wayland.c) owns the Android event queue, JNI
 * bridge, and Wayland display socket. A compositor backend owns the actual
 * compositor implementation and output/input bridges. Implement this vtable
 * (see backend_weston.c) and register it in backend_registry.c to support
 * another Wayland compositor without changing the Android host layer.
 */
struct uwayland_backend;

struct uwayland_backend_ops {
	const char *name;

	bool (*start)(struct uwayland_backend *backend,
		      struct wl_display *display, ANativeWindow *window,
		      int width, int height, int refresh);
	void (*stop)(struct uwayland_backend *backend);
	void (*update_surface)(ANativeWindow *window, int width, int height);
	void (*set_output_config)(int scale, int density_dpi, int transform);

	void (*pointer_motion_absolute)(double x, double y);
	void (*pointer_motion_relative)(double dx, double dy);
	void (*pointer_axis)(double dx, double dy, uint32_t source,
			     bool discrete_x, int32_t steps_x,
			     bool discrete_y, int32_t steps_y);
	void (*pointer_button)(uint32_t button, bool pressed);
	void (*key)(uint32_t keycode, bool pressed);

	void (*touch_down)(double x, double y, int32_t id);
	void (*touch_motion)(double x, double y, int32_t id);
	void (*touch_up)(int32_t id);
	void (*touch_frame)(void);
	void (*touch_cancel)(void);

	void (*gesture_swipe_begin)(uint32_t fingers);
	void (*gesture_swipe_update)(double dx, double dy);
	void (*gesture_swipe_end)(bool cancelled);
	void (*gesture_pinch_begin)(uint32_t fingers);
	void (*gesture_pinch_update)(double dx, double dy, double scale,
				     double rotation);
	void (*gesture_pinch_end)(bool cancelled);
	void (*gesture_hold_begin)(uint32_t fingers);
	void (*gesture_hold_end)(bool cancelled);

	void (*set_clipboard_content)(const char *plain, const char *html,
				      const char *uri_list,
				      const void *image, size_t image_len,
				      const char *image_mime,
				      const void *fallback_image,
				      size_t fallback_image_len,
				      const char *fallback_image_mime);
	void (*text_commit)(const char *text);
	void (*text_preedit)(const char *text, int32_t cursor_bytes);
	void (*text_delete)(uint32_t before, uint32_t after);
	void (*text_action)(uint32_t action);

	/* Host-originated drag source (Android DragEvent -> guest drop). */
	bool (*drag_begin)(const char *newline_mime_types, double x, double y);
	void (*drag_move)(double x, double y);
	void (*drag_drop)(const char *plain, const char *html,
			  const char *uri_list, const void *image,
			  size_t image_len, const char *image_mime,
			  const void *fallback_image,
			  size_t fallback_image_len,
			  const char *fallback_image_mime, double x, double y);
	void (*drag_cancel)(void);
};

struct uwayland_backend {
	const struct uwayland_backend_ops *ops;
	void *impl;
};

/*
 * Resolve a backend by name (or UWAYLAND_BACKEND environment variable when
 * requested_name is NULL/empty). Returns NULL if the backend is not compiled
 * into the host library.
 */
struct uwayland_backend *uwayland_backend_create(const char *requested_name);
void uwayland_backend_destroy(struct uwayland_backend *backend);

#endif
