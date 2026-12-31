#ifndef UDROID_TEXT_INPUT_H
#define UDROID_TEXT_INPUT_H

#include <stdint.h>

struct weston_compositor;
struct weston_seat;

void udroid_text_input_init(struct weston_compositor *ec, struct weston_seat *seat);
void udroid_text_input_shutdown(void);
void udroid_text_input_commit_text(const char *text);
void udroid_text_input_set_preedit(const char *text, int32_t cursor_bytes);
void udroid_text_input_delete_surrounding(uint32_t before, uint32_t after);
void udroid_text_input_action(uint32_t action);

#endif
