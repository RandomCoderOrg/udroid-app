#ifndef UDROID_CURSOR_SHAPE_H
#define UDROID_CURSOR_SHAPE_H

struct weston_compositor;

void udroid_cursor_shape_init(struct weston_compositor *ec);
void udroid_cursor_shape_shutdown(void);

#endif
