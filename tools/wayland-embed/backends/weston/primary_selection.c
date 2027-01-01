#include "config.h"

#include <stdbool.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#include <wayland-server.h>
#include <libweston/libweston.h>

#include "shared/helpers.h"
#include "shared/xalloc.h"
#include "primary-selection-unstable-v1-server-protocol.h"
#include "udroid_clipboard.h"
#include "udroid_primary_selection.h"

struct primary_source {
	struct wl_resource *resource;
	struct wl_array mime_types;
	struct wl_list link;
	bool active;
};

struct primary_offer {
	struct wl_resource *resource;
	struct wl_list link;
	bool active;
	struct primary_source *source;
	struct udroid_clipboard_data *host_data;
};

struct primary_device {
	struct wl_resource *resource;
	struct wl_list link;
};

struct primary_host {
	struct weston_compositor *ec;
	struct weston_seat *seat;
	struct wl_global *manager;
	struct wl_list devices;
	struct wl_list sources;
	struct wl_list offers;
	struct primary_source *active_source;
	struct udroid_clipboard_data *host_data;
	struct wl_listener keyboard_focus_listener;
	bool keyboard_listener_added;
	bool initialized;
};

static struct primary_host host;

static void
primary_offer_invalidate(struct primary_offer *offer)
{
	offer->active = false;
}

static void
primary_notify_selection(void);

static struct wl_client *
primary_focused_client(void)
{
	struct weston_keyboard *keyboard =
		host.seat ? weston_seat_get_keyboard(host.seat) : NULL;
	struct weston_surface *focus;

	if (!keyboard)
		return NULL;
	focus = keyboard->focus;
	if (!focus || !focus->resource)
		return NULL;
	return wl_resource_get_client(focus->resource);
}

static struct primary_offer *
primary_offer_create(struct primary_device *device,
		     struct wl_client *client)
{
	struct primary_offer *offer = xzalloc(sizeof(*offer));

	offer->resource =
		wl_resource_create(client, &zwp_primary_selection_offer_v1_interface,
				   1, 0);
	if (!offer->resource) {
		free(offer);
		return NULL;
	}
	offer->active = true;
	offer->source = host.active_source;
	if (host.active_source) {
		offer->active = true;
	} else if (host.host_data) {
		udroid_clipboard_data_ref(host.host_data);
		offer->host_data = host.host_data;
	}
	wl_list_insert(&host.offers, &offer->link);
	return offer;
}

static void
primary_offer_resource_destroy(struct wl_resource *resource);

static const struct zwp_primary_selection_offer_v1_interface
	primary_offer_implementation;

static void
primary_offer_resource_destroy(struct wl_resource *resource)
{
	struct primary_offer *offer = wl_resource_get_user_data(resource);

	if (!offer)
		return;
	wl_list_remove(&offer->link);
	udroid_clipboard_data_unref(offer->host_data);
	free(offer);
}

static void
primary_offer_receive(struct wl_client *client, struct wl_resource *resource,
		      const char *mime_type, int32_t fd)
{
	struct primary_offer *offer = wl_resource_get_user_data(resource);

	(void) client;
	if (!offer || !offer->active) {
		close(fd);
		return;
	}
	if (offer->source && offer->source->resource) {
		zwp_primary_selection_source_v1_send_send(
			offer->source->resource, mime_type, fd);
		close(fd);
		return;
	}
	if (offer->host_data) {
		udroid_clipboard_data_send(offer->host_data, mime_type, fd);
		return;
	}
	close(fd);
}

static void
primary_offer_destroy_request(struct wl_client *client,
			      struct wl_resource *resource)
{
	(void) client;
	wl_resource_destroy(resource);
}

static const struct zwp_primary_selection_offer_v1_interface
	primary_offer_implementation = {
		.receive = primary_offer_receive,
		.destroy = primary_offer_destroy_request,
	};

static void
primary_send_offer_to_device(struct primary_device *device,
			     struct wl_client *focused)
{
	struct wl_client *device_client =
		wl_resource_get_client(device->resource);
	struct primary_offer *offer;
	char **mime;
	size_t i;

	if (!focused || device_client != focused ||
	    (!host.active_source && !host.host_data)) {
		zwp_primary_selection_device_v1_send_selection(device->resource,
							      NULL);
		return;
	}
	offer = primary_offer_create(device, device_client);
	if (!offer) {
		zwp_primary_selection_device_v1_send_selection(device->resource,
							      NULL);
		return;
	}
	wl_resource_set_implementation(offer->resource,
				       &primary_offer_implementation, offer,
				       primary_offer_resource_destroy);
	zwp_primary_selection_device_v1_send_data_offer(device->resource,
						       offer->resource);
	if (host.active_source) {
		wl_array_for_each(mime, &host.active_source->mime_types) {
			zwp_primary_selection_offer_v1_send_offer(
				offer->resource, *mime);
		}
	} else if (host.host_data) {
		for (i = 0; i < udroid_clipboard_data_format_count(
					host.host_data);
		     i++) {
			const char *mime_type =
				udroid_clipboard_data_format_mime(
					host.host_data, i);
			if (mime_type)
				zwp_primary_selection_offer_v1_send_offer(
					offer->resource, mime_type);
		}
	}
	zwp_primary_selection_device_v1_send_selection(device->resource,
						      offer->resource);
}

static void
primary_notify_selection(void)
{
	struct primary_offer *offer;
	struct primary_offer *next;
	struct primary_device *device;
	struct wl_client *focused = primary_focused_client();

	wl_list_for_each_safe(offer, next, &host.offers, link)
		primary_offer_invalidate(offer);
	wl_list_for_each(device, &host.devices, link)
		primary_send_offer_to_device(device, focused);
}

static void
primary_source_offer(struct wl_client *client, struct wl_resource *resource,
		     const char *mime_type)
{
	struct primary_source *source = wl_resource_get_user_data(resource);
	char **slot;

	(void) client;
	if (!source || !mime_type)
		return;
	slot = wl_array_add(&source->mime_types, sizeof(*slot));
	if (!slot)
		return;
	*slot = strdup(mime_type);
	if (!*slot)
		return;
	if (source->active)
		primary_notify_selection();
}

static void
primary_source_cancel_offers(struct primary_source *source)
{
	struct primary_offer *offer;
	wl_list_for_each(offer, &host.offers, link) {
		if (offer->source == source) {
			offer->source = NULL;
			offer->active = false;
		}
	}
}

static void
primary_source_destroy(struct wl_resource *resource)
{
	struct primary_source *source = wl_resource_get_user_data(resource);
	char **mime;

	if (!source)
		return;
	if (host.active_source == source) {
		host.active_source = NULL;
		primary_source_cancel_offers(source);
		if (host.initialized)
			primary_notify_selection();
	} else {
		primary_source_cancel_offers(source);
	}
	wl_list_remove(&source->link);
	wl_array_for_each(mime, &source->mime_types)
		free(*mime);
	wl_array_release(&source->mime_types);
	free(source);
}

static void
primary_source_destroy_request(struct wl_client *client,
			       struct wl_resource *resource)
{
	(void) client;
	wl_resource_destroy(resource);
}

static const struct zwp_primary_selection_source_v1_interface
	primary_source_implementation = {
		.offer = primary_source_offer,
		.destroy = primary_source_destroy_request,
	};

static void
primary_manager_create_source(struct wl_client *client,
			      struct wl_resource *resource, uint32_t id)
{
	struct primary_source *source = xzalloc(sizeof(*source));

	(void) resource;
	source->resource = wl_resource_create(
		client, &zwp_primary_selection_source_v1_interface, 1, id);
	if (!source->resource) {
		free(source);
		wl_client_post_no_memory(client);
		return;
	}
	wl_array_init(&source->mime_types);
	wl_list_insert(&host.sources, &source->link);
	source->active = false;
	wl_resource_set_implementation(source->resource,
				       &primary_source_implementation, source,
				       primary_source_destroy);
}

static void
primary_device_set_selection(struct wl_client *client,
			     struct wl_resource *resource,
			     struct wl_resource *source_resource,
			     uint32_t serial)
{
	struct primary_source *source = NULL;

	(void) client;
	(void) resource;
	(void) serial;
	if (source_resource) {
		source = wl_resource_get_user_data(source_resource);
		if (!source ||
		    wl_resource_get_client(source_resource) !=
			    wl_resource_get_client(resource))
			return;
	}
	if (source == host.active_source) {
		primary_notify_selection();
		return;
	}
	if (host.active_source && host.active_source->resource) {
		zwp_primary_selection_source_v1_send_cancelled(
			host.active_source->resource);
		host.active_source->active = false;
	}
	host.active_source = source;
	if (source)
		source->active = true;
	if (host.host_data) {
		udroid_clipboard_data_unref(host.host_data);
		host.host_data = NULL;
	}
	primary_notify_selection();
	/* Guest primary selections stay guest-local: Wayland apps publish a
	 * primary selection on every text selection, and Android has no
	 * separate primary selection channel. Mirroring it into Android's
	 * clipboard here overwrote the user's clipboard on every drag-select
	 * (and triggered Gboard's copied-text suggestion). Guest-to-guest
	 * primary offers still work through active_source; Android clipboard
	 * -> guest primary is still provided by set_host_content(). */
}

static void
primary_device_destroy_request(struct wl_client *client,
			       struct wl_resource *resource)
{
	(void) client;
	wl_resource_destroy(resource);
}

static const struct zwp_primary_selection_device_v1_interface
	primary_device_implementation = {
		.set_selection = primary_device_set_selection,
		.destroy = primary_device_destroy_request,
	};

static void
primary_device_resource_destroy(struct wl_resource *resource)
{
	struct primary_device *device = wl_resource_get_user_data(resource);

	if (!device)
		return;
	wl_list_remove(&device->link);
	free(device);
}

static void
primary_manager_get_device(struct wl_client *client,
			   struct wl_resource *resource, uint32_t id,
			   struct wl_resource *seat)
{
	struct primary_device *device = xzalloc(sizeof(*device));

	(void) resource;
	(void) seat;
	device->resource = wl_resource_create(
		client, &zwp_primary_selection_device_v1_interface, 1, id);
	if (!device->resource) {
		free(device);
		wl_client_post_no_memory(client);
		return;
	}
	wl_list_insert(&host.devices, &device->link);
	wl_resource_set_implementation(device->resource,
				       &primary_device_implementation, device,
				       primary_device_resource_destroy);
	if (host.initialized) {
		struct wl_client *focused = primary_focused_client();
		struct wl_client *device_client =
			wl_resource_get_client(device->resource);

		/* Like wl_data_device, do not emit a selection event to a
		 * client that does not currently hold keyboard focus; Qt
		 * 6.8 crashes if it receives one before its platform
		 * integration finishes initializing. Focus changes deliver
		 * the initial selection below when the client is ready. */
		if (focused && focused == device_client)
			primary_send_offer_to_device(device, focused);
	}
}

static void
primary_manager_destroy(struct wl_client *client, struct wl_resource *resource)
{
	(void) client;
	wl_resource_destroy(resource);
}

static const struct zwp_primary_selection_device_manager_v1_interface
	primary_manager_implementation = {
		.create_source = primary_manager_create_source,
		.get_device = primary_manager_get_device,
		.destroy = primary_manager_destroy,
	};

static void
primary_manager_bind(struct wl_client *client, void *data, uint32_t version,
		     uint32_t id)
{
	struct wl_resource *resource = wl_resource_create(
		client, &zwp_primary_selection_device_manager_v1_interface,
		version > 1 ? 1 : version, id);

	(void) data;
	if (!resource) {
		wl_client_post_no_memory(client);
		return;
	}
	wl_resource_set_implementation(resource,
				       &primary_manager_implementation, NULL,
				       NULL);
}

static void
primary_keyboard_focus_handler(struct wl_listener *listener, void *data)
{
	(void) listener;
	(void) data;
	if (host.initialized)
		primary_notify_selection();
}

void
udroid_primary_selection_init(struct weston_compositor *ec,
			      struct weston_seat *seat)
{
	struct weston_keyboard *keyboard;

	host.ec = ec;
	host.seat = seat;
	host.active_source = NULL;
	host.host_data = NULL;
	host.initialized = true;
	wl_list_init(&host.devices);
	wl_list_init(&host.sources);
	wl_list_init(&host.offers);
	wl_list_init(&host.keyboard_focus_listener.link);
	host.manager = wl_global_create(
		ec->wl_display,
		&zwp_primary_selection_device_manager_v1_interface, 1, &host,
		primary_manager_bind);
	if (!host.manager)
		weston_log("uDroid: failed to create primary-selection manager\n");
	keyboard = seat ? weston_seat_get_keyboard(seat) : NULL;
	if (keyboard) {
		host.keyboard_focus_listener.notify =
			primary_keyboard_focus_handler;
		wl_signal_add(&keyboard->focus_signal,
			      &host.keyboard_focus_listener);
		host.keyboard_listener_added = true;
	}
}

void
udroid_primary_selection_shutdown(void)
{
	if (!host.initialized)
		return;
	host.initialized = false;
	if (host.keyboard_listener_added) {
		wl_list_remove(&host.keyboard_focus_listener.link);
		wl_list_init(&host.keyboard_focus_listener.link);
		host.keyboard_listener_added = false;
	}
	if (host.manager) {
		wl_global_destroy(host.manager);
		host.manager = NULL;
	}
	if (host.host_data) {
		udroid_clipboard_data_unref(host.host_data);
		host.host_data = NULL;
	}
	host.active_source = NULL;
}

void
udroid_primary_selection_set_host_content(struct udroid_clipboard_data *data)
{
	if (!host.initialized)
		return;
	if (host.host_data == data)
		return;
	if (host.active_source && host.active_source->resource) {
		zwp_primary_selection_source_v1_send_cancelled(
			host.active_source->resource);
		host.active_source->active = false;
	}
	host.active_source = NULL;
	if (host.host_data)
		udroid_clipboard_data_unref(host.host_data);
	host.host_data = data;
	if (host.host_data)
		udroid_clipboard_data_ref(host.host_data);
	primary_notify_selection();
}
