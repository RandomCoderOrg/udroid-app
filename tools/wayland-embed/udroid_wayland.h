#ifndef UDROID_WAYLAND_H
#define UDROID_WAYLAND_H

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <android/native_window.h>

#ifdef __cplusplus
extern "C" {
#endif

struct weston_compositor;
struct weston_seat;

int udroid_android_backend_init(struct weston_compositor *ec, ANativeWindow *window,
				int width, int height, int refresh);
int udroid_android_backend_start_output(struct weston_compositor *ec);
void udroid_android_backend_release_seat(void);
struct weston_seat *udroid_android_backend_get_seat(void);
void udroid_android_backend_update_surface(ANativeWindow *window, int width, int height);
void udroid_wayland_pointer_motion_absolute(double x, double y);
void udroid_wayland_pointer_motion_relative(double dx, double dy);
void udroid_wayland_pointer_button(unsigned int button, bool pressed);
void udroid_wayland_pointer_axis(double dx, double dy, uint32_t source,
				 bool discrete_x, int32_t dx_steps,
				 bool discrete_y, int32_t dy_steps);
void udroid_wayland_touch_down(double x, double y, int32_t id);
void udroid_wayland_touch_motion(double x, double y, int32_t id);
void udroid_wayland_touch_up(int32_t id);
void udroid_wayland_touch_frame(void);
void udroid_wayland_touch_cancel(void);
void udroid_pointer_cursor_changed(void *pointer, bool visible);
void udroid_wayland_key(unsigned int keycode, bool pressed);

void udroid_bridge_on_guest_clipboard_content(
	const char *plain, const char *html, const char *uri_list,
	const void *image, size_t image_len, const char *image_mime);
void udroid_bridge_on_pointer_cursor_visible(bool visible);
void udroid_bridge_on_pointer_cursor_shape(uint32_t shape);
void udroid_bridge_on_text_input_panel(bool show);
void udroid_bridge_on_text_input_state(bool enabled, uint32_t hint,
				       uint32_t purpose,
				       uint32_t available_actions,
				       const char *surrounding, int32_t cursor,
				       int32_t anchor, int32_t x, int32_t y,
				       int32_t width, int32_t height);

#ifdef __cplusplus
}
#endif

#endif
