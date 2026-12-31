#ifndef UDROID_WAYLAND_H
#define UDROID_WAYLAND_H

#include <stdbool.h>
#include <android/native_window.h>

#ifdef __cplusplus
extern "C" {
#endif

struct weston_compositor;

int udroid_android_backend_init(struct weston_compositor *ec, ANativeWindow *window,
				int width, int height, int refresh);
int udroid_android_backend_start_output(struct weston_compositor *ec);
void udroid_android_backend_release_seat(void);
void udroid_wayland_pointer_motion_absolute(double x, double y);
void udroid_wayland_pointer_motion_relative(double dx, double dy);
void udroid_wayland_pointer_button(unsigned int button, bool pressed);
void udroid_wayland_key(unsigned int keycode, bool pressed);

#ifdef __cplusplus
}
#endif

#endif
