#ifndef UWAYLAND_BRIDGE_H
#define UWAYLAND_BRIDGE_H

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

/* Host callback hooks implemented by the Android/JNI launcher layer. */
void udroid_bridge_on_guest_clipboard_content(
	const char *plain, const char *html, const char *uri_list,
	const void *image, size_t image_len, const char *image_mime);
void udroid_bridge_on_guest_drag_content(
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

#endif
