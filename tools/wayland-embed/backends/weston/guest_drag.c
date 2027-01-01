/*
 * Guest-initiated Wayland drag capture for Android system drags.
 *
 * Weston owns the client wl_data_source; when a guest client calls
 * wl_data_device.start_drag we ask the source for its MIME payload through
 * normal wl_data_source.send pipes, cancel the in-compositor drag, and hand
 * the captured content to the Android host to start a system drag.
 */
#include "config.h"

#include <errno.h>
#include <fcntl.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <strings.h>
#include <unistd.h>

#include <wayland-server.h>
#include <libweston/libweston.h>

#include "shared/helpers.h"
#include "backend_weston.h"
#include "uwayland_bridge.h"

#define MAX_DRAG_BYTES (8 * 1024 * 1024)
#define GUEST_DRAG_TIMEOUT_MS 2000
#define MAX_DRAG_TRANSFERS 4

extern void weston_seat_cancel_drag(struct weston_seat *seat);

enum guest_drag_kind {
	GUEST_DRAG_PLAIN = 0,
	GUEST_DRAG_HTML,
	GUEST_DRAG_URI,
	GUEST_DRAG_IMAGE,
};

struct guest_drag_transfer {
	enum guest_drag_kind kind;
	char *mime;
	int fd;
	struct wl_event_source *source;
	unsigned char *data;
	size_t length;
	size_t capacity;
	bool done;
};

struct guest_drag_capture {
	struct weston_seat *seat;
	struct guest_drag_transfer transfers[MAX_DRAG_TRANSFERS];
	size_t transfer_count;
	size_t pending;
	struct wl_event_source *timer;
};

static struct guest_drag_capture *guest_drag_capture;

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
	if (strncasecmp(mime, "image/", 6) == 0)
		return 50;
	return 0;
}

static int
mime_rank(enum guest_drag_kind kind, const char *mime)
{
	switch (kind) {
	case GUEST_DRAG_PLAIN:
		return text_mime_rank(mime);
	case GUEST_DRAG_HTML:
		return strncasecmp(mime, "text/html", 9) == 0 ? 100 : 0;
	case GUEST_DRAG_URI:
		return strcasecmp(mime, "text/uri-list") == 0 ? 100 : 0;
	case GUEST_DRAG_IMAGE:
		return image_mime_rank(mime);
	}
	return 0;
}

static void
guest_drag_capture_destroy(struct guest_drag_capture *capture)
{
	size_t i;

	if (!capture)
		return;
	if (guest_drag_capture == capture)
		guest_drag_capture = NULL;
	if (capture->timer) {
		wl_event_source_remove(capture->timer);
		capture->timer = NULL;
	}
	for (i = 0; i < capture->transfer_count; i++) {
		struct guest_drag_transfer *transfer = &capture->transfers[i];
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
	free(capture);
}

static void
guest_drag_capture_finish(struct guest_drag_capture *capture)
{
	const char *plain = NULL;
	const char *html = NULL;
	const char *uri = NULL;
	const unsigned char *image = NULL;
	size_t image_len = 0;
	const char *image_mime = NULL;
	struct weston_seat *seat;
	bool any = false;
	size_t i;

	for (i = 0; i < capture->transfer_count; i++) {
		struct guest_drag_transfer *transfer = &capture->transfers[i];
		if (!transfer->data || transfer->length == 0)
			continue;
		if (transfer->kind != GUEST_DRAG_IMAGE) {
			char *terminated =
				realloc(transfer->data, transfer->length + 1);
			if (!terminated)
				continue;
			transfer->data = (unsigned char *) terminated;
			transfer->data[transfer->length] = '\0';
		}
		switch (transfer->kind) {
		case GUEST_DRAG_PLAIN:
			plain = (const char *) transfer->data;
			any = true;
			break;
		case GUEST_DRAG_HTML:
			html = (const char *) transfer->data;
			any = true;
			break;
		case GUEST_DRAG_URI:
			uri = (const char *) transfer->data;
			any = true;
			break;
		case GUEST_DRAG_IMAGE:
			image = transfer->data;
			image_len = transfer->length;
			image_mime = transfer->mime;
			any = true;
			break;
		}
	}
	seat = capture->seat;
	/* The Android drag owns the gesture now; cancel the guest drag before
	 * notifying the host so Weston's pointer/touch grab is released first. */
	if (seat)
		weston_seat_cancel_drag(seat);
	if (any)
		udroid_bridge_on_guest_drag_content(
			plain, html, uri, image, image_len, image_mime);
	guest_drag_capture_destroy(capture);
}

static int
guest_drag_capture_timeout(void *data)
{
	struct guest_drag_capture *capture = data;

	guest_drag_capture_finish(capture);
	return 0;
}

static int
guest_drag_transfer_read(int fd, uint32_t mask, void *data)
{
	struct guest_drag_capture *capture = data;
	struct guest_drag_transfer *transfer = NULL;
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
			size_t allowed = MAX_DRAG_BYTES - transfer->length;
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
				if (new_capacity > MAX_DRAG_BYTES)
					new_capacity = MAX_DRAG_BYTES;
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
			if (done || transfer->length >= MAX_DRAG_BYTES) {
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
			guest_drag_capture_finish(capture);
	}
	return 0;
}

void
udroid_guest_drag_started(struct weston_data_source *source)
{
	struct guest_drag_capture *capture;
	struct wl_event_loop *loop;
	char *chosen[MAX_DRAG_TRANSFERS] = { 0 };
	int best_rank[MAX_DRAG_TRANSFERS] = { 0 };
	char **mime;
	size_t i;

	if (!source || !source->resource || !source->seat ||
	    !source->mime_types.data)
		return;
	if (guest_drag_capture)
		guest_drag_capture_destroy(guest_drag_capture);

	wl_array_for_each(mime, &source->mime_types) {
		int kind;
		for (kind = 0; kind < MAX_DRAG_TRANSFERS; kind++) {
			int rank = mime_rank((enum guest_drag_kind) kind, *mime);
			if (rank > best_rank[kind]) {
				best_rank[kind] = rank;
				chosen[kind] = *mime;
			}
		}
	}

	capture = calloc(1, sizeof(*capture));
	if (!capture)
		return;
	capture->seat = source->seat;
	for (i = 0; i < MAX_DRAG_TRANSFERS; i++)
		capture->transfers[i].fd = -1;
	loop = wl_display_get_event_loop(source->seat->compositor->wl_display);
	for (i = 0; i < MAX_DRAG_TRANSFERS; i++) {
		struct guest_drag_transfer *transfer;
		int pipefd[2];
		if (!chosen[i])
			continue;
		if (capture->transfer_count >= MAX_DRAG_TRANSFERS)
			break;
		if (pipe(pipefd) < 0)
			continue;
		if (fcntl(pipefd[0], F_SETFL, O_NONBLOCK) < 0) {
			close(pipefd[0]);
			close(pipefd[1]);
			continue;
		}
		transfer = &capture->transfers[capture->transfer_count++];
		transfer->kind = (enum guest_drag_kind) i;
		transfer->mime = strdup(chosen[i]);
		transfer->fd = pipefd[0];
		transfer->source = wl_event_loop_add_fd(
			loop, transfer->fd, WL_EVENT_READABLE,
			guest_drag_transfer_read, capture);
		if (!transfer->source) {
			close(pipefd[0]);
			close(pipefd[1]);
			transfer->fd = -1;
			continue;
		}
		capture->pending++;
		if (source->send)
			source->send(source, chosen[i], pipefd[1]);
		else
			close(pipefd[1]);
	}
	if (capture->transfer_count == 0 || capture->pending == 0) {
		guest_drag_capture_destroy(capture);
		return;
	}
	guest_drag_capture = capture;
	capture->timer =
		wl_event_loop_add_timer(loop, guest_drag_capture_timeout, capture);
	if (capture->timer)
		wl_event_source_timer_update(capture->timer,
					     GUEST_DRAG_TIMEOUT_MS);
}

void
udroid_guest_drag_cleanup(void)
{
	guest_drag_capture_destroy(guest_drag_capture);
}
