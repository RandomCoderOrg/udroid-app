#ifndef UDROID_INPUT_GESTURES_H
#define UDROID_INPUT_GESTURES_H

#include <stdbool.h>

struct weston_compositor;

void udroid_input_gestures_init(struct weston_compositor *ec,
				struct weston_seat *seat);
void udroid_input_gestures_shutdown(void);
void udroid_input_gestures_swipe_begin(unsigned int fingers);
void udroid_input_gestures_swipe_update(double dx, double dy);
void udroid_input_gestures_swipe_end(bool cancelled);
void udroid_input_gestures_pinch_begin(unsigned int fingers);
void udroid_input_gestures_pinch_update(double dx, double dy, double scale,
					double rotation);
void udroid_input_gestures_pinch_end(bool cancelled);
void udroid_input_gestures_hold_begin(unsigned int fingers);
void udroid_input_gestures_hold_end(bool cancelled);

#endif
