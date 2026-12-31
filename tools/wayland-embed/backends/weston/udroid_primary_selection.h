#ifndef UDROID_PRIMARY_SELECTION_H
#define UDROID_PRIMARY_SELECTION_H

struct weston_compositor;
struct weston_seat;
struct udroid_clipboard_data;

void udroid_primary_selection_init(struct weston_compositor *ec,
				   struct weston_seat *seat);
void udroid_primary_selection_shutdown(void);
void udroid_primary_selection_set_host_content(
	struct udroid_clipboard_data *data);

#endif
