#ifndef UDROID_CLIPBOARD_H
#define UDROID_CLIPBOARD_H

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

struct weston_seat;
struct wl_array;

typedef void (*udroid_clipboard_send_fn)(void *owner, const char *mime, int fd);

struct udroid_clipboard_data;

struct udroid_clipboard_data *udroid_clipboard_data_create(
	const char *plain,
	const char *html,
	const char *uri_list,
	const void *image,
	size_t image_len,
	const char *image_mime,
	const void *fallback_image,
	size_t fallback_image_len,
	const char *fallback_image_mime);
void udroid_clipboard_data_ref(struct udroid_clipboard_data *data);
void udroid_clipboard_data_unref(struct udroid_clipboard_data *data);
size_t udroid_clipboard_data_format_count(const struct udroid_clipboard_data *data);
const char *udroid_clipboard_data_format_mime(const struct udroid_clipboard_data *data,
					     size_t index);
bool udroid_clipboard_data_send(struct udroid_clipboard_data *data,
				const char *mime, int fd);

void udroid_clipboard_init(struct weston_seat *seat);
void udroid_clipboard_shutdown(void);
void udroid_clipboard_set_android_content(
	const char *plain,
	const char *html,
	const char *uri_list,
	const void *image,
	size_t image_len,
	const char *image_mime,
	const void *fallback_image,
	size_t fallback_image_len,
	const char *fallback_image_mime);
void udroid_clipboard_capture(struct wl_array *mime_types,
			      udroid_clipboard_send_fn send, void *owner);

#endif
