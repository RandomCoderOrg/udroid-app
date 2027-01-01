#ifndef UDROID_FRACTIONAL_SCALE_H
#define UDROID_FRACTIONAL_SCALE_H

#include <libweston/libweston.h>

void udroid_fractional_scale_init(struct weston_compositor *ec);
void udroid_fractional_scale_shutdown(void);
void udroid_fractional_scale_set_scale(double scale);

#endif
