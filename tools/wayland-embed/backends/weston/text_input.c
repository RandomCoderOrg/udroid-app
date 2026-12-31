#include "config.h"

#include <stdbool.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>

#include <wayland-server.h>
#include <libweston/libweston.h>
#include <xkbcommon/xkbcommon-keysyms.h>

#include "shared/helpers.h"
#include "shared/xalloc.h"
#include "text-input-unstable-v1-server-protocol.h"
#include "text-input-unstable-v3-server-protocol.h"
#include "udroid_text_input.h"
#include "backend_weston.h"
#include "uwayland_bridge.h"

struct udroid_text_input {
	struct wl_resource *resource;
	struct udroid_text_input_host *host;
	struct wl_list link;
	bool v3;

	struct wl_resource *entered_surface;
	struct wl_listener surface_destroy_listener;
	bool surface_listener_added;

	bool pending_enabled;
	bool enabled;
	uint32_t pending_hint;
	uint32_t pending_purpose;
	uint32_t current_hint;
	uint32_t current_purpose;
	char *pending_surrounding;
	char *current_surrounding;
	int32_t pending_cursor;
	int32_t pending_anchor;
	int32_t current_cursor;
	int32_t current_anchor;
	int32_t pending_x;
	int32_t pending_y;
	int32_t pending_width;
	int32_t pending_height;
	int32_t current_x;
	int32_t current_y;
	int32_t current_width;
	int32_t current_height;
	uint32_t commit_count;
	uint32_t v1_serial;
	uint32_t pending_available_actions;
	uint32_t current_available_actions;
	bool panel_visible;
};

struct udroid_text_input_host {
	struct weston_compositor *ec;
	struct weston_seat *seat;
	struct weston_keyboard *keyboard;
	struct wl_global *v3_manager;
	struct wl_global *v1_manager;
	struct wl_list inputs;
	struct wl_listener keyboard_focus_listener;
	bool keyboard_listener_added;
	struct udroid_text_input *active;
	bool initialized;
};

static struct udroid_text_input_host host;

static void
text_input_resource_destroy(struct wl_resource *resource);

static struct udroid_text_input *
text_input_from_resource(struct wl_resource *resource)
{
	return wl_resource_get_user_data(resource);
}

static void
text_input_notify_android(struct udroid_text_input *ti, bool enabled)
{
	udroid_bridge_on_text_input_state(
		enabled, ti->current_hint, ti->current_purpose,
		ti->current_available_actions,
		ti->current_surrounding ? ti->current_surrounding : "",
		ti->current_cursor, ti->current_anchor, ti->current_x,
		ti->current_y, ti->current_width, ti->current_height);
}

static void
text_input_send_leave(struct udroid_text_input *ti)
{
	if (!ti->entered_surface)
		return;
	if (ti->v3)
		zwp_text_input_v3_send_leave(ti->resource, ti->entered_surface);
	else
		zwp_text_input_v1_send_leave(ti->resource);
	if (ti->surface_listener_added) {
		wl_list_remove(&ti->surface_destroy_listener.link);
		wl_list_init(&ti->surface_destroy_listener.link);
		ti->surface_listener_added = false;
	}
	ti->entered_surface = NULL;
}

static void
text_input_surface_destroyed(struct wl_listener *listener, void *data)
{
	struct udroid_text_input *ti =
		container_of(listener, struct udroid_text_input,
			     surface_destroy_listener);

	(void) data;
	ti->entered_surface = NULL;
	ti->surface_listener_added = false;
	wl_list_init(&ti->surface_destroy_listener.link);
}

static void
text_input_send_enter(struct udroid_text_input *ti, struct wl_resource *surface)
{
	if (!surface || !ti->resource ||
	    wl_resource_get_client(surface) !=
		    wl_resource_get_client(ti->resource))
		return;
	if (ti->entered_surface == surface)
		return;
	text_input_send_leave(ti);
	ti->entered_surface = surface;
	ti->surface_destroy_listener.notify = text_input_surface_destroyed;
	wl_resource_add_destroy_listener(surface,
					 &ti->surface_destroy_listener);
	ti->surface_listener_added = true;
	if (ti->v3)
		zwp_text_input_v3_send_enter(ti->resource, surface);
	else
		zwp_text_input_v1_send_enter(ti->resource, surface);
}

static void
text_input_deactivate(struct udroid_text_input *ti, bool notify)
{
	if (!ti->enabled && host.active != ti)
		return;
	ti->enabled = false;
	if (host.active == ti)
		host.active = NULL;
	text_input_send_leave(ti);
	if (notify)
		text_input_notify_android(ti, false);
}

static void
text_input_activate(struct udroid_text_input *ti, bool notify)
{
	if (host.active && host.active != ti)
		text_input_deactivate(host.active, true);
	ti->enabled = true;
	host.active = ti;
	if (notify)
		text_input_notify_android(ti, true);
}


static void
text_input_resource_destroy(struct wl_resource *resource)
{
	struct udroid_text_input *ti = text_input_from_resource(resource);

	if (!ti)
		return;
	if (host.active == ti) {
		ti->enabled = false;
		host.active = NULL;
		text_input_notify_android(ti, false);
	}
	if (ti->surface_listener_added) {
		wl_list_remove(&ti->surface_destroy_listener.link);
		wl_list_init(&ti->surface_destroy_listener.link);
		ti->surface_listener_added = false;
	}
	ti->entered_surface = NULL;
	wl_list_remove(&ti->link);
	free(ti->pending_surrounding);
	free(ti->current_surrounding);
	free(ti);
}

static void
text_input_v3_destroy(struct wl_client *client, struct wl_resource *resource)
{
	(void) client;
	wl_resource_destroy(resource);
}

static void
text_input_v3_enable(struct wl_client *client, struct wl_resource *resource)
{
	struct udroid_text_input *ti = text_input_from_resource(resource);

	(void) client;
	ti->pending_enabled = true;
}

static void
text_input_v3_disable(struct wl_client *client, struct wl_resource *resource)
{
	struct udroid_text_input *ti = text_input_from_resource(resource);

	(void) client;
	ti->pending_enabled = false;
}

static void
text_input_v3_set_surrounding_text(struct wl_client *client,
				   struct wl_resource *resource,
				   const char *text, int32_t cursor,
				   int32_t anchor)
{
	struct udroid_text_input *ti = text_input_from_resource(resource);

	(void) client;
	free(ti->pending_surrounding);
	ti->pending_surrounding = strdup(text ? text : "");
	ti->pending_cursor = cursor;
	ti->pending_anchor = anchor;
}

static void
text_input_v3_set_text_change_cause(struct wl_client *client,
				    struct wl_resource *resource,
				    uint32_t cause)
{
	(void) client;
	(void) resource;
	(void) cause;
}

static void
text_input_v3_set_content_type(struct wl_client *client,
			       struct wl_resource *resource,
			       uint32_t hint, uint32_t purpose)
{
	struct udroid_text_input *ti = text_input_from_resource(resource);

	(void) client;
	ti->pending_hint = hint;
	ti->pending_purpose = purpose;
}

static void
text_input_v3_set_cursor_rectangle(struct wl_client *client,
				   struct wl_resource *resource,
				   int32_t x, int32_t y, int32_t width,
				   int32_t height)
{
	struct udroid_text_input *ti = text_input_from_resource(resource);

	(void) client;
	ti->pending_x = x;
	ti->pending_y = y;
	ti->pending_width = width;
	ti->pending_height = height;
}

static void
text_input_v3_commit(struct wl_client *client, struct wl_resource *resource)
{
	struct udroid_text_input *ti = text_input_from_resource(resource);
	bool enabled;

	(void) client;
	ti->commit_count++;
	enabled = ti->pending_enabled;
	ti->current_available_actions = ti->pending_available_actions;

	if (enabled) {
		if (host.active && host.active != ti)
			text_input_deactivate(host.active, true);
		ti->enabled = true;
		host.active = ti;
		ti->current_hint = ti->pending_hint;
		ti->current_purpose = ti->pending_purpose;
		ti->current_cursor = ti->pending_cursor;
		ti->current_anchor = ti->pending_anchor;
		ti->current_x = ti->pending_x;
		ti->current_y = ti->pending_y;
		ti->current_width = ti->pending_width;
		ti->current_height = ti->pending_height;
		free(ti->current_surrounding);
		ti->current_surrounding =
			strdup(ti->pending_surrounding
				      ? ti->pending_surrounding
				      : "");
		text_input_notify_android(ti, true);
	} else if (ti->enabled) {
		ti->enabled = false;
		if (host.active == ti)
			host.active = NULL;
		text_input_notify_android(ti, false);
	}
	if (ti->resource)
		zwp_text_input_v3_send_done(ti->resource, ti->commit_count);
}

static void
text_input_v3_set_available_actions(struct wl_client *client,
				    struct wl_resource *resource,
				    struct wl_array *available_actions)
{
	struct udroid_text_input *ti = text_input_from_resource(resource);
	uint32_t *action;
	uint32_t seen = 0;

	(void) client;
	ti->pending_available_actions = 0;
	if (!available_actions)
		return;
	wl_array_for_each(action, available_actions) {
		uint32_t bit;
		if (*action == 0 || *action > 31) {
			wl_resource_post_error(
				resource,
				ZWP_TEXT_INPUT_V3_ERROR_INVALID_ACTION,
				"invalid available action %u", *action);
			return;
		}
		bit = 1u << *action;
		if (seen & bit) {
			wl_resource_post_error(
				resource,
				ZWP_TEXT_INPUT_V3_ERROR_INVALID_ACTION,
				"duplicate available action %u", *action);
			return;
		}
		seen |= bit;
		ti->pending_available_actions |= bit;
	}
}

static void
text_input_v3_show_input_panel(struct wl_client *client,
			       struct wl_resource *resource)
{
	struct udroid_text_input *ti = text_input_from_resource(resource);

	(void) client;
	ti->panel_visible = true;
	udroid_bridge_on_text_input_panel(true);
	if (ti->enabled)
		text_input_notify_android(ti, true);
}

static void
text_input_v3_hide_input_panel(struct wl_client *client,
			       struct wl_resource *resource)
{
	struct udroid_text_input *ti = text_input_from_resource(resource);

	(void) client;
	ti->panel_visible = false;
	udroid_bridge_on_text_input_panel(false);
}

static const struct zwp_text_input_v3_interface text_input_v3_implementation = {
	.destroy = text_input_v3_destroy,
	.enable = text_input_v3_enable,
	.disable = text_input_v3_disable,
	.set_surrounding_text = text_input_v3_set_surrounding_text,
	.set_text_change_cause = text_input_v3_set_text_change_cause,
	.set_content_type = text_input_v3_set_content_type,
	.set_cursor_rectangle = text_input_v3_set_cursor_rectangle,
	.commit = text_input_v3_commit,
	.set_available_actions = text_input_v3_set_available_actions,
	.show_input_panel = text_input_v3_show_input_panel,
	.hide_input_panel = text_input_v3_hide_input_panel,
};

static void
text_input_v1_activate(struct wl_client *client, struct wl_resource *resource,
		       struct wl_resource *seat, struct wl_resource *surface)
{
	struct udroid_text_input *ti = text_input_from_resource(resource);

	(void) client;
	(void) seat;
	ti->pending_enabled = true;
	ti->enabled = true;
	ti->current_hint = ti->pending_hint;
	ti->current_purpose = ti->pending_purpose;
	ti->current_cursor = ti->pending_cursor;
	ti->current_anchor = ti->pending_anchor;
	ti->current_x = ti->pending_x;
	ti->current_y = ti->pending_y;
	ti->current_width = ti->pending_width;
	ti->current_height = ti->pending_height;
	free(ti->current_surrounding);
	ti->current_surrounding =
		strdup(ti->pending_surrounding ? ti->pending_surrounding : "");
	if (surface)
		text_input_send_enter(ti, surface);
	text_input_activate(ti, true);
}

static void
text_input_v1_deactivate(struct wl_client *client,
			 struct wl_resource *resource, struct wl_resource *seat)
{
	struct udroid_text_input *ti = text_input_from_resource(resource);

	(void) client;
	(void) seat;
	ti->pending_enabled = false;
	text_input_deactivate(ti, true);
	text_input_send_leave(ti);
}

static void
text_input_v1_show_input_panel(struct wl_client *client,
			       struct wl_resource *resource)
{
	struct udroid_text_input *ti = text_input_from_resource(resource);

	(void) client;
	ti->panel_visible = true;
	udroid_bridge_on_text_input_panel(true);
	if (ti->enabled)
		text_input_notify_android(ti, true);
}

static void
text_input_v1_hide_input_panel(struct wl_client *client,
			       struct wl_resource *resource)
{
	struct udroid_text_input *ti = text_input_from_resource(resource);

	(void) client;
	ti->panel_visible = false;
	udroid_bridge_on_text_input_panel(false);
}

static void
text_input_v1_reset(struct wl_client *client, struct wl_resource *resource)
{
	(void) client;
	(void) resource;
}

static void
text_input_v1_set_surrounding_text(struct wl_client *client,
				   struct wl_resource *resource,
				   const char *text, uint32_t cursor,
				   uint32_t anchor)
{
	struct udroid_text_input *ti = text_input_from_resource(resource);

	(void) client;
	free(ti->pending_surrounding);
	ti->pending_surrounding = strdup(text ? text : "");
	ti->pending_cursor = (int32_t) cursor;
	ti->pending_anchor = (int32_t) anchor;
}

static void
text_input_v1_set_content_type(struct wl_client *client,
			       struct wl_resource *resource,
			       uint32_t hint, uint32_t purpose)
{
	struct udroid_text_input *ti = text_input_from_resource(resource);

	(void) client;
	ti->pending_hint = hint;
	ti->pending_purpose = purpose;
}

static void
text_input_v1_set_cursor_rectangle(struct wl_client *client,
				   struct wl_resource *resource,
				   int32_t x, int32_t y, int32_t width,
				   int32_t height)
{
	struct udroid_text_input *ti = text_input_from_resource(resource);

	(void) client;
	ti->pending_x = x;
	ti->pending_y = y;
	ti->pending_width = width;
	ti->pending_height = height;
}

static void
text_input_v1_set_preferred_language(struct wl_client *client,
				     struct wl_resource *resource,
				     const char *language)
{
	(void) client;
	(void) resource;
	(void) language;
}

static void
text_input_v1_commit_state(struct wl_client *client,
			   struct wl_resource *resource, uint32_t serial)
{
	struct udroid_text_input *ti = text_input_from_resource(resource);

	(void) client;
	ti->v1_serial = serial;
	ti->current_hint = ti->pending_hint;
	ti->current_purpose = ti->pending_purpose;
	ti->current_cursor = ti->pending_cursor;
	ti->current_anchor = ti->pending_anchor;
	ti->current_x = ti->pending_x;
	ti->current_y = ti->pending_y;
	ti->current_width = ti->pending_width;
	ti->current_height = ti->pending_height;
	free(ti->current_surrounding);
	ti->current_surrounding =
		strdup(ti->pending_surrounding ? ti->pending_surrounding : "");
	if (ti->enabled)
		text_input_notify_android(ti, true);
}

static void
text_input_v1_invoke_action(struct wl_client *client,
			    struct wl_resource *resource, uint32_t button,
			    uint32_t index)
{
	(void) client;
	(void) resource;
	(void) button;
	(void) index;
}

static const struct zwp_text_input_v1_interface text_input_v1_implementation = {
	.activate = text_input_v1_activate,
	.deactivate = text_input_v1_deactivate,
	.show_input_panel = text_input_v1_show_input_panel,
	.hide_input_panel = text_input_v1_hide_input_panel,
	.reset = text_input_v1_reset,
	.set_surrounding_text = text_input_v1_set_surrounding_text,
	.set_content_type = text_input_v1_set_content_type,
	.set_cursor_rectangle = text_input_v1_set_cursor_rectangle,
	.set_preferred_language = text_input_v1_set_preferred_language,
	.commit_state = text_input_v1_commit_state,
	.invoke_action = text_input_v1_invoke_action,
};

static void
text_input_manager_v3_destroy(struct wl_client *client,
			      struct wl_resource *resource)
{
	(void) client;
	wl_resource_destroy(resource);
}

static void
text_input_manager_v3_get_text_input(struct wl_client *client,
				     struct wl_resource *resource,
				     uint32_t id,
				     struct wl_resource *seat)
{
	struct udroid_text_input *ti;
	uint32_t version = wl_resource_get_version(resource);

	(void) seat;
	ti = xzalloc(sizeof(*ti));
	ti->resource =
		wl_resource_create(client, &zwp_text_input_v3_interface,
				   version, id);
	if (!ti->resource) {
		free(ti);
		wl_client_post_no_memory(client);
		return;
	}
	ti->host = &host;
	ti->v3 = true;
	wl_list_insert(&host.inputs, &ti->link);
	wl_resource_set_implementation(ti->resource,
				       &text_input_v3_implementation, ti,
				       text_input_resource_destroy);
}

static const struct zwp_text_input_manager_v3_interface
	text_input_manager_v3_implementation = {
		.destroy = text_input_manager_v3_destroy,
		.get_text_input = text_input_manager_v3_get_text_input,
};

static void
text_input_manager_v1_create_text_input(struct wl_client *client,
					struct wl_resource *resource,
					uint32_t id)
{
	struct udroid_text_input *ti;

	(void) resource;
	ti = xzalloc(sizeof(*ti));
	ti->resource =
		wl_resource_create(client, &zwp_text_input_v1_interface, 1, id);
	if (!ti->resource) {
		free(ti);
		wl_client_post_no_memory(client);
		return;
	}
	ti->host = &host;
	ti->v3 = false;
	wl_list_insert(&host.inputs, &ti->link);
	wl_resource_set_implementation(ti->resource,
				       &text_input_v1_implementation, ti,
				       text_input_resource_destroy);
}

static const struct zwp_text_input_manager_v1_interface
	text_input_manager_v1_implementation = {
		.create_text_input = text_input_manager_v1_create_text_input,
};

static void
bind_text_input_manager_v3(struct wl_client *client, void *data,
			   uint32_t version, uint32_t id)
{
	struct wl_resource *resource =
		wl_resource_create(client, &zwp_text_input_manager_v3_interface,
				   version > 2 ? 2 : version, id);
	(void) data;
	if (!resource) {
		wl_client_post_no_memory(client);
		return;
	}
	wl_resource_set_implementation(resource,
				       &text_input_manager_v3_implementation, NULL,
				       NULL);
}

static void
bind_text_input_manager_v1(struct wl_client *client, void *data,
			   uint32_t version, uint32_t id)
{
	struct wl_resource *resource =
		wl_resource_create(client, &zwp_text_input_manager_v1_interface,
				   1, id);
	(void) data;
	(void) version;
	if (!resource) {
		wl_client_post_no_memory(client);
		return;
	}
	wl_resource_set_implementation(resource,
				       &text_input_manager_v1_implementation, NULL,
				       NULL);
}

static void
keyboard_focus_handler(struct wl_listener *listener, void *data)
{
	struct weston_keyboard *keyboard = data;
	struct weston_surface *focus =
		keyboard && keyboard->focus ? keyboard->focus : NULL;
	struct wl_resource *surface =
		focus && focus->resource ? focus->resource : NULL;
	struct wl_client *focus_client =
		surface ? wl_resource_get_client(surface) : NULL;
	struct udroid_text_input *ti;
	struct udroid_text_input *next;

	(void) listener;
	wl_list_for_each_safe(ti, next, &host.inputs, link) {
		if (surface && focus_client &&
		    wl_resource_get_client(ti->resource) == focus_client)
			text_input_send_enter(ti, surface);
		else
			text_input_send_leave(ti);
	}
}

void
udroid_text_input_init(struct weston_compositor *ec, struct weston_seat *seat)
{
	host.initialized = true;
	host.ec = ec;
	host.seat = seat;
	host.active = NULL;
	wl_list_init(&host.inputs);
	wl_list_init(&host.keyboard_focus_listener.link);
	host.v3_manager = wl_global_create(
		ec->wl_display, &zwp_text_input_manager_v3_interface, 2, &host,
		bind_text_input_manager_v3);
	host.v1_manager = wl_global_create(
		ec->wl_display, &zwp_text_input_manager_v1_interface, 1, &host,
		bind_text_input_manager_v1);
	host.keyboard = seat ? weston_seat_get_keyboard(seat) : NULL;
	if (host.keyboard) {
		host.keyboard_focus_listener.notify = keyboard_focus_handler;
		wl_signal_add(&host.keyboard->focus_signal,
			      &host.keyboard_focus_listener);
		host.keyboard_listener_added = true;
	}
	if (!host.v3_manager)
		weston_log("uDroid: failed to create text-input-v3 manager\n");
	if (!host.v1_manager)
		weston_log("uDroid: failed to create text-input-v1 manager\n");
}

void
udroid_text_input_shutdown(void)
{
	struct udroid_text_input *ti;
	struct udroid_text_input *next;

	if (!host.initialized)
		return;
	host.initialized = false;
	if (host.keyboard_listener_added) {
		wl_list_remove(&host.keyboard_focus_listener.link);
		wl_list_init(&host.keyboard_focus_listener.link);
		host.keyboard_listener_added = false;
	}
	if (host.v3_manager) {
		wl_global_destroy(host.v3_manager);
		host.v3_manager = NULL;
	}
	if (host.v1_manager) {
		wl_global_destroy(host.v1_manager);
		host.v1_manager = NULL;
	}
	wl_list_for_each_safe(ti, next, &host.inputs, link) {
		ti->enabled = false;
		if (ti->surface_listener_added) {
			wl_list_remove(&ti->surface_destroy_listener.link);
			wl_list_init(&ti->surface_destroy_listener.link);
			ti->surface_listener_added = false;
		}
		ti->entered_surface = NULL;
	}
	host.active = NULL;
	host.keyboard = NULL;
}

static void
text_input_send_done_if_v3(struct udroid_text_input *ti)
{
	if (ti && ti->v3 && ti->resource)
		zwp_text_input_v3_send_done(ti->resource, ti->commit_count);
}

void
udroid_text_input_commit_text(const char *text)
{
	struct udroid_text_input *ti = host.active;
	size_t length;

	if (!ti || !ti->enabled || !ti->resource)
		return;
	if (!text)
		text = "";
	length = strlen(text);
	if (ti->v3) {
		zwp_text_input_v3_send_preedit_string(ti->resource, "", 0, 0);
		if (length > 0)
			zwp_text_input_v3_send_commit_string(ti->resource, text);
		text_input_send_done_if_v3(ti);
	} else {
		zwp_text_input_v1_send_preedit_string(ti->resource,
						      ti->v1_serial, "", "");
		zwp_text_input_v1_send_commit_string(ti->resource,
						     ti->v1_serial, text);
	}
}

static uint32_t
text_input_time_ms(void)
{
	struct timespec ts;
	clock_gettime(CLOCK_MONOTONIC, &ts);
	return (uint32_t) (ts.tv_sec * 1000 + ts.tv_nsec / 1000000);
}

void
udroid_text_input_set_preedit(const char *text, int32_t cursor_bytes)
{
	struct udroid_text_input *ti = host.active;
	size_t length;
	int32_t cursor;

	if (!ti || !ti->enabled || !ti->resource)
		return;
	if (!text)
		text = "";
	length = strlen(text);
	if (cursor_bytes < 0)
		cursor = 0;
	else if ((size_t) cursor_bytes > length)
		cursor = (int32_t) length;
	else
		cursor = cursor_bytes;
	if (ti->v3) {
		if (wl_resource_get_version(ti->resource) >= 2 && length > 0)
			zwp_text_input_v3_send_preedit_hint(
				ti->resource, 0, (uint32_t) length,
				ZWP_TEXT_INPUT_V3_PREEDIT_HINT_WHOLE);
		zwp_text_input_v3_send_preedit_string(
			ti->resource, text, cursor, cursor);
		text_input_send_done_if_v3(ti);
	} else {
		if (length > 0) {
			zwp_text_input_v1_send_preedit_styling(
				ti->resource, 0, (uint32_t) length,
				ZWP_TEXT_INPUT_V1_PREEDIT_STYLE_DEFAULT);
			zwp_text_input_v1_send_preedit_cursor(ti->resource,
							     cursor);
		}
		zwp_text_input_v1_send_preedit_string(ti->resource,
						      ti->v1_serial, text, "");
	}
}

void
udroid_text_input_delete_surrounding(uint32_t before, uint32_t after)
{
	struct udroid_text_input *ti = host.active;

	if (!ti || !ti->enabled || !ti->resource)
		return;
	if (ti->v3) {
		zwp_text_input_v3_send_delete_surrounding_text(
			ti->resource, before, after);
		text_input_send_done_if_v3(ti);
	} else {
		uint32_t total = before + after;
		zwp_text_input_v1_send_delete_surrounding_text(
			ti->resource, -(int32_t) before, total);
		zwp_text_input_v1_send_commit_string(ti->resource,
						     ti->v1_serial, "");
	}
}

void
udroid_text_input_action(uint32_t action)
{
	struct udroid_text_input *ti = host.active;
	uint32_t time;
	uint32_t key;

	if (!ti || !ti->enabled || !ti->resource)
		return;
	if (ti->v3) {
		if (wl_resource_get_version(ti->resource) >= 2 &&
		    action != 0 &&
		    (ti->current_available_actions & (1u << action))) {
			zwp_text_input_v3_send_action(ti->resource, action,
						      ti->commit_count);
			text_input_send_done_if_v3(ti);
			return;
		}
		if (action == 1) {
			udroid_wayland_key(28, true);
			udroid_wayland_key(28, false);
			text_input_send_done_if_v3(ti);
		}
		return;
	}
	if (action != 1)
		return;
	time = text_input_time_ms();
	key = XKB_KEY_Return;
	zwp_text_input_v1_send_keysym(ti->resource, ti->v1_serial, time,
				      key, WL_KEYBOARD_KEY_STATE_PRESSED, 0);
	zwp_text_input_v1_send_keysym(ti->resource, ti->v1_serial, time,
				      key, WL_KEYBOARD_KEY_STATE_RELEASED, 0);
}
