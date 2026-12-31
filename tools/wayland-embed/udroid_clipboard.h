#ifndef UDROID_CLIPBOARD_H
#define UDROID_CLIPBOARD_H

#include <stdbool.h>

struct weston_seat;

void udroid_clipboard_init(struct weston_seat *seat);
void udroid_clipboard_shutdown(void);
void udroid_clipboard_set_android_text(const char *text);

#endif
