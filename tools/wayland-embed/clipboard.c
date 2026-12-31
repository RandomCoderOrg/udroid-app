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
#include "udroid_wayland.h"

#define MAX_CLIPBOARD_BYTES (1024 * 1024)
#define CLIPBOARD_TIMEOUT_MS 3000

struct host_clipboard_source {
	struct weston_data_source base;
	char *text;
};

static const char *const text_mimes[] = {
	"text/plain;charset=utf-8",
	"text/plain;charset=UTF-8",
	"text/plain",
	"UTF8_STRING",
};

static struct weston_seat *clipboard_seat;
static struct wl_listener selection_listener;
static bool selection_listener_registered;
static struct host_clipboard_source *host_source;

static bool clipboard_initialized;
static struct wl_event_source *read_source;
static struct wl_event_source *read_timer;
static int read_fd = -1;
static char *read_text;
static size_t read_length;
static size_t read_capacity;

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
	free(source->text);
	free(source);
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
	size_t offset = 0;
	size_t length = host->text ? strlen(host->text) : 0;

	(void) mime_type;
	if (length > 0) {
		while (offset < length) {
			ssize_t written = write(fd, host->text + offset,
						length - offset);
			if (written < 0) {
				if (errno == EINTR)
					continue;
				break;
			}
			offset += (size_t) written;
		}
	}
	close(fd);
}

static void
host_source_cancel(struct weston_data_source *source)
{
	struct host_clipboard_source *host =
		container_of(source, struct host_clipboard_source, base);

	wl_signal_emit_mutable(&source->destroy_signal, source);
	host_source_destroy(host);
}

static void
cancel_pending_read(void)
{
	if (read_timer) {
		wl_event_source_remove(read_timer);
		read_timer = NULL;
	}
	if (read_source) {
		wl_event_source_remove(read_source);
		read_source = NULL;
	}
	if (read_fd >= 0) {
		close(read_fd);
		read_fd = -1;
	}
	free(read_text);
	read_text = NULL;
	read_length = 0;
	read_capacity = 0;
}

static void
finish_pending_read(void)
{
	char *text = read_text;
	size_t length = read_length;

	read_text = NULL;
	read_length = 0;
	read_capacity = 0;
	if (read_timer) {
		wl_event_source_remove(read_timer);
		read_timer = NULL;
	}
	if (read_source) {
		wl_event_source_remove(read_source);
		read_source = NULL;
	}
	if (read_fd >= 0) {
		close(read_fd);
		read_fd = -1;
	}
	if (!text)
		return;
	text[length < MAX_CLIPBOARD_BYTES ? length : MAX_CLIPBOARD_BYTES] = '\0';
	udroid_bridge_on_guest_clipboard_text(text);
	free(text);
}

static int
clipboard_read_handler(int fd, uint32_t mask, void *data)
{
	char buffer[4096];
	ssize_t count;
	bool done = false;

	(void) mask;
	(void) data;
	for (;;) {
		count = read(fd, buffer, sizeof(buffer));
		if (count > 0) {
			size_t available = read_capacity - read_length;
			size_t copy = (size_t) count;
			if (copy > available) {
				size_t target = read_capacity ? read_capacity : 8192;
				while (target < read_length + copy &&
				       target < MAX_CLIPBOARD_BYTES)
					target *= 2;
				if (target > MAX_CLIPBOARD_BYTES)
					target = MAX_CLIPBOARD_BYTES;
				if (target <= read_length)
					copy = 0;
				else {
					char *grown = realloc(read_text, target + 1);
					if (!grown) {
						done = true;
						break;
					}
					read_text = grown;
					read_capacity = target;
				}
			}
			if (copy > 0) {
				memcpy(read_text + read_length, buffer, copy);
				read_length += copy;
			}
			if (read_length >= MAX_CLIPBOARD_BYTES) {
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
		if (!read_text) {
			read_text = calloc(1, 1);
			read_capacity = 0;
		}
		finish_pending_read();
	}
	return 0;
}

static int
clipboard_timeout_handler(void *data)
{
	(void) data;
	/* If some bytes arrived, deliver them; otherwise drop the transfer. */
	if (read_text)
		finish_pending_read();
	else
		cancel_pending_read();
	return 0;
}

static bool
contains_utf8_charset(const char *mime)
{
	const char *cursor = mime;

	while (cursor && *cursor) {
		if (strncasecmp(cursor, "charset=utf-8", 13) == 0)
			return true;
		cursor++;
	}
	return false;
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
	    contains_utf8_charset(mime))
		return 80;
	if (strcasecmp(mime, "text/plain") == 0)
		return 60;
	if (strcasecmp(mime, "UTF8_STRING") == 0)
		return 40;
	return 0;
}

static char *
choose_text_mime(struct weston_data_source *source)
{
	char **mime;
	char *best = NULL;
	int best_rank = 0;

	if (!source)
		return NULL;
	wl_array_for_each(mime, &source->mime_types) {
		int rank = text_mime_rank(*mime);
		if (rank > best_rank) {
			best_rank = rank;
			best = *mime;
		}
	}
	return best;
}

static void
begin_read_from_source(struct weston_data_source *source)
{
	char *mime;
	int pipefd[2];
	struct wl_event_loop *loop;

	if (!source)
		return;
	mime = choose_text_mime(source);
	if (!mime) {
		cancel_pending_read();
		return;
	}

	cancel_pending_read();
	if (pipe(pipefd) < 0) {
		udroid_bridge_on_guest_clipboard_text("");
		return;
	}
	if (fcntl(pipefd[0], F_SETFL, O_NONBLOCK) < 0) {
		close(pipefd[0]);
		close(pipefd[1]);
		return;
	}

	read_text = calloc(1, 1);
	if (!read_text) {
		close(pipefd[0]);
		close(pipefd[1]);
		return;
	}
	read_capacity = 0;
	read_length = 0;
	read_fd = pipefd[0];
	loop = wl_display_get_event_loop(source->seat ?
						 source->seat->compositor->wl_display :
						 clipboard_seat->compositor->wl_display);
	read_source = wl_event_loop_add_fd(loop, read_fd, WL_EVENT_READABLE,
					   clipboard_read_handler, NULL);
	read_timer =
		wl_event_loop_add_timer(loop, clipboard_timeout_handler, NULL);
	if (read_timer)
		wl_event_source_timer_update(read_timer, CLIPBOARD_TIMEOUT_MS);
	if (!read_source) {
		cancel_pending_read();
		return;
	}

	source->send(source, mime, pipefd[1]);
}

static void
selection_signal_handler(struct wl_listener *listener, void *data)
{
	struct weston_seat *seat = data;
	struct weston_data_source *source;

	(void) listener;
	if (!seat)
		return;
	source = seat->selection_data_source;
	if (!source) {
		cancel_pending_read();
		return;
	}
	if (host_source && source == &host_source->base)
		return;
	begin_read_from_source(source);
}

void
udroid_clipboard_init(struct weston_seat *seat)
{
	clipboard_initialized = true;
	clipboard_seat = seat;
	host_source = NULL;
	read_fd = -1;
	read_source = NULL;
	read_timer = NULL;
	read_text = NULL;
	read_length = 0;
	read_capacity = 0;
	if (!seat)
		return;
	selection_listener.notify = selection_signal_handler;
	wl_signal_add(&seat->selection_signal, &selection_listener);
	selection_listener_registered = true;
}

void
udroid_clipboard_shutdown(void)
{
	struct weston_seat *seat = clipboard_seat;

	if (!clipboard_initialized)
		return;
	clipboard_initialized = false;
	cancel_pending_read();
	if (selection_listener_registered) {
		wl_list_remove(&selection_listener.link);
		wl_list_init(&selection_listener.link);
		selection_listener_registered = false;
	}
	if (seat && host_source &&
	    seat->selection_data_source == &host_source->base) {
		weston_seat_set_selection(
			seat, NULL,
			wl_display_next_serial(seat->compositor->wl_display));
	}
	host_source = NULL;
	clipboard_seat = NULL;
}

void
udroid_clipboard_set_android_text(const char *text)
{
	struct host_clipboard_source *source;
	struct weston_seat *seat = clipboard_seat;
	size_t i;

	if (!seat)
		return;
	if (!text)
		text = "";
	if (host_source && host_source->text &&
	    strcmp(host_source->text, text) == 0 &&
	    seat->selection_data_source == &host_source->base)
		return;

	source = xzalloc(sizeof(*source));
	source->text = strdup(text);
	if (!source->text) {
		free(source);
		return;
	}
	wl_signal_init(&source->base.destroy_signal);
	wl_array_init(&source->base.mime_types);
	for (i = 0; i < ARRAY_LENGTH(text_mimes); i++) {
		char **slot = wl_array_add(&source->base.mime_types,
					   sizeof(*slot));
		if (slot)
			*slot = strdup(text_mimes[i]);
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

	host_source = source;
	weston_seat_set_selection(
		seat, &source->base,
		wl_display_next_serial(seat->compositor->wl_display));
	if (seat->selection_data_source != &source->base && host_source == source) {
		/* Selected serial was considered stale; do not keep a dangling source. */
		host_source = NULL;
		host_source_destroy(source);
	}
}
