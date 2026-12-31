#include "config.h"

#include <errno.h>
#include <fcntl.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <strings.h>
#include <unistd.h>

#include <wayland-server.h>
#include <libweston/libweston.h>

#include "shared/helpers.h"
#include "shared/xalloc.h"
#include "udroid_clipboard.h"
#include "udroid_primary_selection.h"
#include "uwayland_bridge.h"

#define MAX_CLIPBOARD_BYTES (8 * 1024 * 1024)
#define CLIPBOARD_TIMEOUT_MS 3000

#define MAX_FORMATS 12
#define MAX_CAPTURE_TRANSFERS 4

enum capture_kind {
	CAPTURE_PLAIN = 0,
	CAPTURE_HTML,
	CAPTURE_URI,
	CAPTURE_IMAGE,
};

struct clipboard_format {
	char *mime;
	unsigned char *data;
	size_t length;
};

struct udroid_clipboard_data {
	int refcount;
	struct clipboard_format formats[MAX_FORMATS];
	size_t format_count;
};

struct host_clipboard_source {
	struct weston_data_source base;
	struct udroid_clipboard_data *data;
};

struct capture_transfer {
	struct udroid_clipboard_data *unused;
	enum capture_kind kind;
	char *mime;
	int fd;
	struct wl_event_source *source;
	unsigned char *data;
	size_t length;
	size_t capacity;
	bool done;
};

struct clipboard_capture {
	struct capture_transfer transfers[MAX_CAPTURE_TRANSFERS];
	size_t transfer_count;
	size_t pending;
	struct wl_event_source *timer;
};

struct async_send {
	struct wl_list link;
	struct udroid_clipboard_data *data;
	const unsigned char *bytes;
	size_t length;
	size_t offset;
	int fd;
	struct wl_event_source *source;
};

static struct weston_seat *clipboard_seat;
static struct wl_event_loop *clipboard_event_loop;
static struct wl_list async_sends;
static struct wl_listener selection_listener;
static bool selection_listener_registered;
static bool clipboard_initialized;
static struct host_clipboard_source *host_source;
static struct clipboard_capture *active_capture;

static void
format_free(struct clipboard_format *format)
{
	if (!format)
		return;
	free(format->mime);
	free(format->data);
	memset(format, 0, sizeof(*format));
}

void
udroid_clipboard_data_ref(struct udroid_clipboard_data *data)
{
	if (data)
		data->refcount++;
}

void
udroid_clipboard_data_unref(struct udroid_clipboard_data *data)
{
	size_t i;

	if (!data || --data->refcount > 0)
		return;
	for (i = 0; i < data->format_count; i++)
		format_free(&data->formats[i]);
	free(data);
}

static void
data_add_format(struct udroid_clipboard_data *data, const char *mime,
		const void *bytes, size_t length)
{
	struct clipboard_format *format;

	if (!mime || !*mime || data->format_count >= MAX_FORMATS)
		return;
	format = &data->formats[data->format_count];
	format->mime = strdup(mime);
	if (length > 0) {
		format->data = malloc(length);
		if (format->data)
			memcpy(format->data, bytes, length);
		else
			length = 0;
	}
	if (!format->mime) {
		format_free(format);
		return;
	}
	format->length = length;
	data->format_count++;
}

struct udroid_clipboard_data *
udroid_clipboard_data_create(
	const char *plain,
	const char *html,
	const char *uri_list,
	const void *image,
	size_t image_len,
	const char *image_mime,
	const void *fallback_image,
	size_t fallback_image_len,
	const char *fallback_image_mime)
{
	struct udroid_clipboard_data *data;
	size_t plain_len = plain ? strlen(plain) : 0;
	size_t html_len = html ? strlen(html) : 0;
	size_t uri_len = uri_list ? strlen(uri_list) : 0;
	bool has_image = image_len > 0 && image_mime && *image_mime;
	bool has_fallback = fallback_image_len > 0 && fallback_image_mime &&
			    *fallback_image_mime;

	if (plain_len == 0 && html_len == 0 && uri_len == 0 &&
	    !has_image && !has_fallback)
		return NULL;

	data = xzalloc(sizeof(*data));
	data->refcount = 1;
	if (plain_len > 0) {
		data_add_format(data, "text/plain;charset=utf-8", plain,
				plain_len);
		data_add_format(data, "text/plain;charset=UTF-8", plain,
				plain_len);
		data_add_format(data, "text/plain", plain, plain_len);
		data_add_format(data, "UTF8_STRING", plain, plain_len);
	}
	if (html_len > 0) {
		data_add_format(data, "text/html", html, html_len);
		data_add_format(data, "text/html;charset=utf-8", html,
				html_len);
	}
	if (uri_len > 0)
		data_add_format(data, "text/uri-list", uri_list, uri_len);
	if (has_image)
		data_add_format(data, image_mime, image, image_len);
	if (has_fallback &&
	    (!has_image || strcasecmp(image_mime, fallback_image_mime) != 0))
		data_add_format(data, fallback_image_mime, fallback_image,
				fallback_image_len);
	return data;
}

size_t
udroid_clipboard_data_format_count(const struct udroid_clipboard_data *data)
{
	return data ? data->format_count : 0;
}

const char *
udroid_clipboard_data_format_mime(const struct udroid_clipboard_data *data,
				  size_t index)
{
	if (!data || index >= data->format_count)
		return NULL;
	return data->formats[index].mime;
}

static struct clipboard_format *
data_find_format(struct udroid_clipboard_data *data, const char *mime)
{
	size_t i;

	if (!data || !mime)
		return NULL;
	for (i = 0; i < data->format_count; i++) {
		if (strcasecmp(data->formats[i].mime, mime) == 0)
			return &data->formats[i];
	}
	/* Accept a case/charset-parameter variation of text/plain. */
	for (i = 0; i < data->format_count; i++) {
		if (strncasecmp(data->formats[i].mime, "text/plain", 10) == 0 &&
		    strncasecmp(mime, "text/plain", 10) == 0)
			return &data->formats[i];
	}
	return NULL;
}

static void
async_send_destroy(struct async_send *send)
{
	if (!send)
		return;
	if (send->source) {
		wl_event_source_remove(send->source);
		send->source = NULL;
	}
	if (send->fd >= 0) {
		close(send->fd);
		send->fd = -1;
	}
	wl_list_remove(&send->link);
	udroid_clipboard_data_unref(send->data);
	free(send);
}

static bool
async_send_drain(struct async_send *send)
{
	while (send->offset < send->length) {
		ssize_t written = write(send->fd, send->bytes + send->offset,
					send->length - send->offset);
		if (written > 0) {
			send->offset += (size_t) written;
			continue;
		}
		if (written < 0 && errno == EINTR)
			continue;
		if (written < 0 && (errno == EAGAIN || errno == EWOULDBLOCK))
			return false;
		/* Broken pipe or other error: drop the remainder. */
		return true;
	}
	return true;
}

static int
async_send_writable(int fd, uint32_t mask, void *data)
{
	struct async_send *send = data;

	(void) fd;
	(void) mask;
	if (async_send_drain(send))
		async_send_destroy(send);
	return 0;
}

bool
udroid_clipboard_data_send(struct udroid_clipboard_data *data,
			   const char *mime, int fd)
{
	struct clipboard_format *format = data_find_format(data, mime);
	struct async_send *send;
	int flags;

	if (!format) {
		close(fd);
		return false;
	}
	if (format->length == 0) {
		close(fd);
		return true;
	}
	if (!clipboard_event_loop) {
		close(fd);
		return false;
	}
	flags = fcntl(fd, F_GETFL, 0);
	if (flags >= 0)
		(void) fcntl(fd, F_SETFL, flags | O_NONBLOCK);
	send = xzalloc(sizeof(*send));
	send->data = data;
	udroid_clipboard_data_ref(data);
	send->bytes = format->data;
	send->length = format->length;
	send->offset = 0;
	send->fd = fd;
	wl_list_insert(&async_sends, &send->link);
	if (async_send_drain(send)) {
		async_send_destroy(send);
		return true;
	}
	send->source = wl_event_loop_add_fd(
		clipboard_event_loop, fd, WL_EVENT_WRITABLE,
		async_send_writable, send);
	if (!send->source) {
		async_send_destroy(send);
		return false;
	}
	return true;
}

static void
clipboard_capture_destroy(struct clipboard_capture *capture)
{
	size_t i;

	if (!capture)
		return;
	if (capture->timer) {
		wl_event_source_remove(capture->timer);
		capture->timer = NULL;
	}
	for (i = 0; i < capture->transfer_count; i++) {
		struct capture_transfer *transfer = &capture->transfers[i];
		if (transfer->source) {
			wl_event_source_remove(transfer->source);
			transfer->source = NULL;
		}
		if (transfer->fd >= 0) {
			close(transfer->fd);
			transfer->fd = -1;
		}
		free(transfer->mime);
		free(transfer->data);
	}
	if (active_capture == capture)
		active_capture = NULL;
	free(capture);
}

static void
clipboard_capture_finish(struct clipboard_capture *capture)
{
	const char *plain = NULL;
	const char *html = NULL;
	const char *uri = NULL;
	const unsigned char *image = NULL;
	size_t image_len = 0;
	const char *image_mime = NULL;
	size_t i;
	bool any = false;

	for (i = 0; i < capture->transfer_count; i++) {
		struct capture_transfer *transfer = &capture->transfers[i];
		if (!transfer->data || transfer->length == 0)
			continue;
		/* Ensure string formats are NUL terminated. */
		if (transfer->kind != CAPTURE_IMAGE) {
			char *terminated =
				realloc(transfer->data, transfer->length + 1);
			if (!terminated)
				continue;
			transfer->data = (unsigned char *) terminated;
			transfer->data[transfer->length] = '\0';
		}
		switch (transfer->kind) {
		case CAPTURE_PLAIN:
			plain = (const char *) transfer->data;
			any = true;
			break;
		case CAPTURE_HTML:
			html = (const char *) transfer->data;
			any = true;
			break;
		case CAPTURE_URI:
			uri = (const char *) transfer->data;
			any = true;
			break;
		case CAPTURE_IMAGE:
			image = transfer->data;
			image_len = transfer->length;
			image_mime = transfer->mime;
			any = true;
			break;
		}
	}
	if (any)
		udroid_bridge_on_guest_clipboard_content(
			plain, html, uri, image, image_len, image_mime);
	clipboard_capture_destroy(capture);
}

static int
clipboard_capture_timeout(void *data)
{
	struct clipboard_capture *capture = data;

	clipboard_capture_finish(capture);
	return 0;
}

static int
clipboard_transfer_read(int fd, uint32_t mask, void *data)
{
	struct clipboard_capture *capture = data;
	struct capture_transfer *transfer = NULL;
	char buffer[4096];
	ssize_t count;
	bool done = false;
	size_t i;

	(void) mask;
	for (i = 0; i < capture->transfer_count; i++) {
		if (capture->transfers[i].fd == fd) {
			transfer = &capture->transfers[i];
			break;
		}
	}
	if (!transfer)
		return 0;

	for (;;) {
		count = read(fd, buffer, sizeof(buffer));
		if (count > 0) {
			size_t needed;
			size_t allowed = MAX_CLIPBOARD_BYTES - transfer->length;
			if (allowed == 0) {
				done = true;
				break;
			}
			if ((size_t) count > allowed) {
				count = (ssize_t) allowed;
				done = true;
			}
			needed = transfer->length + (size_t) count;
			if (needed > transfer->capacity) {
				size_t new_capacity =
					transfer->capacity ? transfer->capacity : 4096;
				while (new_capacity < needed)
					new_capacity *= 2;
				if (new_capacity > MAX_CLIPBOARD_BYTES)
					new_capacity = MAX_CLIPBOARD_BYTES;
				if (new_capacity < needed) {
					done = true;
					break;
				}
				unsigned char *grown =
					realloc(transfer->data, new_capacity);
				if (!grown) {
					done = true;
					break;
				}
				transfer->data = grown;
				transfer->capacity = new_capacity;
			}
			memcpy(transfer->data + transfer->length, buffer,
			       (size_t) count);
			transfer->length += (size_t) count;
			if (done || transfer->length >= MAX_CLIPBOARD_BYTES) {
				done = true;
				break;
			}
		} else if (count == 0) {
			done = true;
			break;
		} else if (errno == EAGAIN || errno == EWOULDBLOCK) {
			break;
		} else if (errno == EINTR) {
			continue;
		} else {
			done = true;
			break;
		}
	}

	if (done) {
		if (transfer->source) {
			wl_event_source_remove(transfer->source);
			transfer->source = NULL;
		}
		if (transfer->fd >= 0) {
			close(transfer->fd);
			transfer->fd = -1;
		}
		transfer->done = true;
		if (capture->pending > 0)
			capture->pending--;
		if (capture->pending == 0)
			clipboard_capture_finish(capture);
	}
	return 0;
}

static int
text_mime_rank(const char *mime)
{
	if (!mime)
		return 0;
	if (strcasecmp(mime, "text/plain;charset=utf-8") == 0)
		return 100;
	if (strcasecmp(mime, "text/plain;charset=UTF-8") == 0)
		return 95;
	if (strncasecmp(mime, "text/plain;", 11) == 0 &&
	    strcasestr(mime, "utf-8"))
		return 80;
	if (strcasecmp(mime, "text/plain") == 0)
		return 60;
	if (strcasecmp(mime, "UTF8_STRING") == 0)
		return 40;
	return 0;
}

static int
image_mime_rank(const char *mime)
{
	if (!mime)
		return 0;
	if (strcasecmp(mime, "image/png") == 0)
		return 100;
	if (strcasecmp(mime, "image/jpeg") == 0 ||
	    strcasecmp(mime, "image/jpg") == 0)
		return 90;
	if (strcasecmp(mime, "image/webp") == 0)
		return 80;
	if (strcasecmp(mime, "image/gif") == 0)
		return 70;
	return 0;
}

static int
mime_rank(enum capture_kind kind, const char *mime)
{
	switch (kind) {
	case CAPTURE_PLAIN:
		return text_mime_rank(mime);
	case CAPTURE_HTML:
		return strncasecmp(mime, "text/html", 9) == 0 ? 100 : 0;
	case CAPTURE_URI:
		return strcasecmp(mime, "text/uri-list") == 0 ? 100 : 0;
	case CAPTURE_IMAGE:
		return image_mime_rank(mime);
	}
	return 0;
}

void
udroid_clipboard_capture(struct wl_array *mime_types,
			 udroid_clipboard_send_fn send, void *owner)
{
	struct clipboard_capture *capture;
	char **mime;
	char *chosen[MAX_CAPTURE_TRANSFERS] = { 0 };
	int best_rank[MAX_CAPTURE_TRANSFERS] = { 0 };
	struct wl_event_loop *loop;
	struct weston_compositor *compositor = NULL;
	size_t i;

	if (!mime_types || !send || !clipboard_seat)
		return;
	compositor = clipboard_seat->compositor;
	if (!compositor)
		return;

	wl_array_for_each(mime, mime_types) {
		int kind;
		for (kind = 0; kind < MAX_CAPTURE_TRANSFERS; kind++) {
			int rank = mime_rank((enum capture_kind) kind, *mime);
			if (rank > best_rank[kind]) {
				best_rank[kind] = rank;
				chosen[kind] = *mime;
			}
		}
	}

	capture = xzalloc(sizeof(*capture));
	capture->pending = 0;
	for (i = 0; i < MAX_CAPTURE_TRANSFERS; i++)
		capture->transfers[i].fd = -1;
	if (active_capture)
		clipboard_capture_destroy(active_capture);
	active_capture = capture;

	loop = wl_display_get_event_loop(compositor->wl_display);
	for (i = 0; i < MAX_CAPTURE_TRANSFERS; i++) {
		struct capture_transfer *transfer;
		int pipefd[2];
		if (!chosen[i])
			continue;
		if (capture->transfer_count >= MAX_CAPTURE_TRANSFERS)
			break;
		if (pipe(pipefd) < 0)
			continue;
		if (fcntl(pipefd[0], F_SETFL, O_NONBLOCK) < 0) {
			close(pipefd[0]);
			close(pipefd[1]);
			continue;
		}
		transfer = &capture->transfers[capture->transfer_count++];
		transfer->kind = (enum capture_kind) i;
		transfer->mime = strdup(chosen[i]);
		transfer->fd = pipefd[0];
		transfer->source = wl_event_loop_add_fd(
			loop, transfer->fd, WL_EVENT_READABLE,
			clipboard_transfer_read, capture);
		if (!transfer->source) {
			close(pipefd[0]);
			close(pipefd[1]);
			transfer->fd = -1;
			continue;
		}
		capture->pending++;
		send(owner, chosen[i], pipefd[1]);
	}
	if (capture->transfer_count == 0 || capture->pending == 0) {
		clipboard_capture_destroy(capture);
		return;
	}
	capture->timer =
		wl_event_loop_add_timer(loop, clipboard_capture_timeout, capture);
	if (capture->timer)
		wl_event_source_timer_update(capture->timer,
					     CLIPBOARD_TIMEOUT_MS);
}

static void
host_source_destroy(struct host_clipboard_source *source)
{
	char **mime;

	if (!source)
		return;
	if (host_source == source)
		host_source = NULL;
	wl_array_for_each(mime, &source->base.mime_types)
		free(*mime);
	wl_array_release(&source->base.mime_types);
	udroid_clipboard_data_unref(source->data);
	free(source);
}

static void
host_source_release_detached(struct host_clipboard_source *source)
{
	if (!source)
		return;
	wl_signal_emit_mutable(&source->base.destroy_signal, &source->base);
	host_source_destroy(source);
}

static void
host_source_accept(struct weston_data_source *source, uint32_t serial,
		   const char *mime_type)
{
	(void) source;
	(void) serial;
	(void) mime_type;
}

static void
host_source_send(struct weston_data_source *source, const char *mime_type,
		 int32_t fd)
{
	struct host_clipboard_source *host =
		container_of(source, struct host_clipboard_source, base);

	udroid_clipboard_data_send(host->data, mime_type, fd);
}

static void
host_source_cancel(struct weston_data_source *source)
{
	/* The seat detaches its listener immediately after this callback.
	 * Release the source once weston_seat_set_selection() has returned. */
	(void) source;
}

static struct host_clipboard_source *
host_source_create(struct udroid_clipboard_data *data)
{
	struct host_clipboard_source *source = xzalloc(sizeof(*source));
	size_t i;

	source->data = data;
	wl_signal_init(&source->base.destroy_signal);
	wl_array_init(&source->base.mime_types);
	for (i = 0; data && i < data->format_count; i++) {
		const char *mime = data->formats[i].mime;
		char **slot =
			wl_array_add(&source->base.mime_types, sizeof(*slot));
		if (slot)
			*slot = strdup(mime);
	}
	source->base.resource = NULL;
	source->base.offer = NULL;
	source->base.seat = NULL;
	source->base.accepted = false;
	source->base.actions_set = false;
	source->base.set_selection = false;
	source->base.dnd_actions = 0;
	source->base.current_dnd_action =
		WL_DATA_DEVICE_MANAGER_DND_ACTION_NONE;
	source->base.compositor_action =
		WL_DATA_DEVICE_MANAGER_DND_ACTION_NONE;
	source->base.accept = host_source_accept;
	source->base.send = host_source_send;
	source->base.cancel = host_source_cancel;
	return source;
}

static void
data_source_send_callback(void *owner, const char *mime, int fd)
{
	struct weston_data_source *source = owner;

	if (source && source->send)
		source->send(source, mime, fd);
	else
		close(fd);
}

static void
selection_signal_handler_v2(struct wl_listener *listener, void *data)
{
	struct weston_seat *seat = data;
	struct weston_data_source *source;

	(void) listener;
	if (!seat)
		return;
	source = seat->selection_data_source;
	if (!source || (host_source && source == &host_source->base))
		return;
	if (!source->mime_types.data)
		return;
	udroid_clipboard_capture(&source->mime_types,
				 data_source_send_callback, source);
}

void
udroid_clipboard_init(struct weston_seat *seat)
{
	clipboard_initialized = true;
	clipboard_seat = seat;
	host_source = NULL;
	active_capture = NULL;
	wl_list_init(&async_sends);
	clipboard_event_loop =
		seat && seat->compositor && seat->compositor->wl_display
			? wl_display_get_event_loop(seat->compositor->wl_display)
			: NULL;
	if (!seat)
		return;
	selection_listener.notify = selection_signal_handler_v2;
	wl_signal_add(&seat->selection_signal, &selection_listener);
	selection_listener_registered = true;
}

void
udroid_clipboard_shutdown(void)
{
	struct weston_seat *seat = clipboard_seat;
	struct host_clipboard_source *old_source = host_source;

	if (!clipboard_initialized)
		return;
	clipboard_initialized = false;
	while (!wl_list_empty(&async_sends)) {
		struct async_send *send =
			container_of(async_sends.next, struct async_send, link);
		async_send_destroy(send);
	}
	if (active_capture)
		clipboard_capture_destroy(active_capture);
	if (selection_listener_registered) {
		wl_list_remove(&selection_listener.link);
		wl_list_init(&selection_listener.link);
		selection_listener_registered = false;
	}
	host_source = NULL;
	if (seat && old_source &&
	    seat->selection_data_source == &old_source->base) {
		weston_seat_set_selection(
			seat, NULL,
			wl_display_next_serial(seat->compositor->wl_display));
	}
	host_source_release_detached(old_source);
	clipboard_seat = NULL;
	clipboard_event_loop = NULL;
}

void
udroid_clipboard_set_android_content(
	const char *plain,
	const char *html,
	const char *uri_list,
	const void *image,
	size_t image_len,
	const char *image_mime,
	const void *fallback_image,
	size_t fallback_image_len,
	const char *fallback_image_mime)
{
	struct udroid_clipboard_data *data;
	struct host_clipboard_source *source;
	struct host_clipboard_source *old_source = host_source;
	struct weston_seat *seat = clipboard_seat;
	size_t i;

	if (!seat)
		return;
	data = udroid_clipboard_data_create(plain, html, uri_list, image,
					    image_len, image_mime,
					    fallback_image, fallback_image_len,
					    fallback_image_mime);
	udroid_primary_selection_set_host_content(data);
	if (!data) {
		/* Publish an empty compositor-owned source instead of a NULL
		 * selection so Weston's clipboard cache does not restore the
		 * previous content. Clients see an offer with no MIME types. */
		source = host_source_create(NULL);
		host_source = source;
		weston_seat_set_selection(
			seat, &source->base,
			wl_display_next_serial(seat->compositor->wl_display));
		if (seat->selection_data_source != &source->base) {
			if (host_source == source)
				host_source = NULL;
			host_source_destroy(source);
			return;
		}
		if (old_source && old_source != source)
			host_source_release_detached(old_source);
		return;
	}

	if (host_source && host_source->data &&
	    seat->selection_data_source == &host_source->base &&
	    host_source->data->format_count == data->format_count) {
		bool same = true;
		for (i = 0; i < data->format_count && same; i++) {
			struct clipboard_format *a =
				&host_source->data->formats[i];
			struct clipboard_format *b = &data->formats[i];
			if (strcasecmp(a->mime, b->mime) != 0 ||
			    a->length != b->length ||
			    (a->length &&
			     memcmp(a->data, b->data, a->length) != 0))
				same = false;
		}
		if (same) {
			udroid_clipboard_data_unref(data);
			return;
		}
	}

	source = host_source_create(data);
	host_source = source;
	weston_seat_set_selection(
		seat, &source->base,
		wl_display_next_serial(seat->compositor->wl_display));
	if (seat->selection_data_source != &source->base) {
		if (host_source == source)
			host_source = NULL;
		host_source_destroy(source);
		return;
	}
	if (old_source && old_source != source)
		host_source_release_detached(old_source);
}
