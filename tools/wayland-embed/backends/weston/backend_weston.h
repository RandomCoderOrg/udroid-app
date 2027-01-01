#ifndef BACKEND_WESTON_H
#define BACKEND_WESTON_H

#include <stdbool.h>
#include <stdint.h>

#include <android/native_window.h>

struct weston_compositor;
struct weston_seat;

int udroid_android_backend_init(struct weston_compositor *ec,
				ANativeWindow *window, int width, int height,
				int refresh);
int udroid_android_backend_start_output(struct weston_compositor *ec);
void udroid_android_backend_release_seat(void);
struct weston_seat *udroid_android_backend_get_seat(void);
void udroid_android_backend_update_surface(ANativeWindow *window, int width,
					   int height);
void udroid_android_backend_set_output_config(int scale, int density_dpi, int transform);
void udroid_wayland_pointer_motion_absolute(double x, double y);
void udroid_wayland_pointer_motion_relative(double dx, double dy);
void udroid_wayland_pointer_button(unsigned int button, bool pressed);
void udroid_wayland_pointer_axis(double dx, double dy, uint32_t source,
				 bool discrete_x, int32_t steps_x,
				 bool discrete_y, int32_t steps_y);
void udroid_wayland_touch_down(double x, double y, int32_t id);
void udroid_wayland_touch_motion(double x, double y, int32_t id);
void udroid_wayland_touch_up(int32_t id);
void udroid_wayland_touch_frame(void);
void udroid_wayland_touch_cancel(void);
void udroid_pointer_cursor_changed(void *pointer, bool visible);
void udroid_wayland_key(unsigned int keycode, bool pressed);

bool udroid_wayland_host_drag_begin(const char *newline_mime_types,
				    double x, double y);
void udroid_wayland_host_drag_move(double x, double y);
void udroid_wayland_host_drag_drop(const char *plain, const char *html,
				   const char *uri_list, const void *image,
				   size_t image_len, const char *image_mime,
				   const void *fallback_image,
				   size_t fallback_image_len,
				   const char *fallback_image_mime,
				   double x, double y);
void udroid_wayland_host_drag_cancel(void);
void udroid_wayland_host_drag_cleanup(void);
void udroid_guest_drag_cleanup(void);

#endif
