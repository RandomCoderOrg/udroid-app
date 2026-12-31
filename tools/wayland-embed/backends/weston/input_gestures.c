#include "config.h"

#include <stdbool.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

#include <wayland-server.h>
#include <libweston/libweston.h>

#include "shared/helpers.h"
#include "shared/xalloc.h"
#include "pointer-gestures-unstable-v1-server-protocol.h"
#include "udroid_input_gestures.h"

enum gesture_kind {
	GESTURE_SWIPE,
	GESTURE_PINCH,
	GESTURE_HOLD,
};

struct gesture_resource {
	struct wl_resource *resource;
	struct wl_resource *pointer;
	struct wl_listener pointer_destroy_listener;
	bool pointer_listener_added;
	struct wl_list link;
	enum gesture_kind kind;
	bool active;
};

struct gesture_host {
	struct weston_compositor *ec;
	struct weston_seat *seat;
	struct wl_global *manager;
	struct wl_list gestures;
	bool initialized;
};

static struct gesture_host host;

static uint32_t
gesture_time_ms(void)
{
	struct timespec ts;
	clock_gettime(CLOCK_MONOTONIC, &ts);
	return (uint32_t) (ts.tv_sec * 1000 + ts.tv_nsec / 1000000);
}

static struct wl_resource *
focused_surface_resource(struct wl_client **client_out)
{
	struct weston_pointer *pointer;
	struct weston_view *focus;
	struct wl_resource *surface;

	if (!host.seat)
		return NULL;
	pointer = weston_seat_get_pointer(host.seat);
	if (!pointer || !pointer->focus)
		return NULL;
	focus = pointer->focus;
	if (!focus->surface || !focus->surface->resource)
		return NULL;
	surface = focus->surface->resource;
	if (client_out)
		*client_out = wl_resource_get_client(surface);
	return surface;
}

static void
gesture_resource_destroy(struct wl_resource *resource)
{
	struct gesture_resource *gesture = wl_resource_get_user_data(resource);

	if (!gesture)
		return;
	if (gesture->pointer_listener_added) {
		wl_list_remove(&gesture->pointer_destroy_listener.link);
		wl_list_init(&gesture->pointer_destroy_listener.link);
		gesture->pointer_listener_added = false;
	}
	wl_list_remove(&gesture->link);
	free(gesture);
}

static void
gesture_pointer_destroyed(struct wl_listener *listener, void *data)
{
	struct gesture_resource *gesture =
		container_of(listener, struct gesture_resource,
			     pointer_destroy_listener);

	(void) data;
	gesture->pointer = NULL;
	gesture->pointer_listener_added = false;
	wl_list_init(&gesture->pointer_destroy_listener.link);
}

static void
gesture_destroy_request(struct wl_client *client, struct wl_resource *resource)
{
	(void) client;
	wl_resource_destroy(resource);
}

static const struct zwp_pointer_gesture_swipe_v1_interface swipe_impl = {
	.destroy = gesture_destroy_request,
};

static const struct zwp_pointer_gesture_pinch_v1_interface pinch_impl = {
	.destroy = gesture_destroy_request,
};

static const struct zwp_pointer_gesture_hold_v1_interface hold_impl = {
	.destroy = gesture_destroy_request,
};

static struct gesture_resource *
gesture_resource_create(struct wl_client *client, uint32_t id,
			uint32_t version, struct wl_resource *pointer,
			enum gesture_kind kind)
{
	struct gesture_resource *gesture = xzalloc(sizeof(*gesture));
	const struct wl_interface *iface;
	const void *impl;

	switch (kind) {
	case GESTURE_SWIPE:
		iface = &zwp_pointer_gesture_swipe_v1_interface;
		impl = &swipe_impl;
		break;
	case GESTURE_PINCH:
		iface = &zwp_pointer_gesture_pinch_v1_interface;
		impl = &pinch_impl;
		break;
	case GESTURE_HOLD:
		iface = &zwp_pointer_gesture_hold_v1_interface;
		impl = &hold_impl;
		break;
	default:
		free(gesture);
		return NULL;
	}
	gesture->resource = wl_resource_create(client, iface, version, id);
	if (!gesture->resource) {
		free(gesture);
		wl_client_post_no_memory(client);
		return NULL;
	}
	gesture->kind = kind;
	gesture->pointer = pointer;
	wl_list_init(&gesture->pointer_destroy_listener.link);
	if (pointer) {
		gesture->pointer_destroy_listener.notify =
			gesture_pointer_destroyed;
		wl_resource_add_destroy_listener(
			pointer, &gesture->pointer_destroy_listener);
		gesture->pointer_listener_added = true;
	}
	wl_list_insert(&host.gestures, &gesture->link);
	wl_resource_set_implementation(gesture->resource, impl, gesture,
				       gesture_resource_destroy);
	return gesture;
}

static void
gestures_get_swipe(struct wl_client *client, struct wl_resource *resource,
		   uint32_t id, struct wl_resource *pointer)
{
	gesture_resource_create(client, id, wl_resource_get_version(resource),
				pointer, GESTURE_SWIPE);
}

static void
gestures_get_pinch(struct wl_client *client, struct wl_resource *resource,
		   uint32_t id, struct wl_resource *pointer)
{
	gesture_resource_create(client, id, wl_resource_get_version(resource),
				pointer, GESTURE_PINCH);
}

static void
gestures_release(struct wl_client *client, struct wl_resource *resource)
{
	(void) client;
	wl_resource_destroy(resource);
}

static void
gestures_get_hold(struct wl_client *client, struct wl_resource *resource,
		  uint32_t id, struct wl_resource *pointer)
{
	gesture_resource_create(client, id, wl_resource_get_version(resource),
				pointer, GESTURE_HOLD);
}

static const struct zwp_pointer_gestures_v1_interface gestures_impl = {
	.get_swipe_gesture = gestures_get_swipe,
	.get_pinch_gesture = gestures_get_pinch,
	.release = gestures_release,
	.get_hold_gesture = gestures_get_hold,
};

static void
gestures_bind(struct wl_client *client, void *data, uint32_t version,
	      uint32_t id)
{
	struct wl_resource *resource;

	(void) data;
	resource = wl_resource_create(
		client, &zwp_pointer_gestures_v1_interface,
		version > 3 ? 3 : version, id);
	if (!resource) {
		wl_client_post_no_memory(client);
		return;
	}
	wl_resource_set_implementation(resource, &gestures_impl, NULL, NULL);
}

static void
gesture_swipe_begin(unsigned int fingers)
{
	struct wl_client *client = NULL;
	struct wl_resource *surface = focused_surface_resource(&client);
	struct gesture_resource *gesture;
	uint32_t serial;
	uint32_t time;

	if (!surface || !client)
		return;
	serial = wl_display_next_serial(host.ec->wl_display);
	time = gesture_time_ms();
	wl_list_for_each(gesture, &host.gestures, link) {
		if (gesture->kind != GESTURE_SWIPE || !gesture->pointer ||
		    wl_resource_get_client(gesture->resource) != client)
			continue;
		gesture->active = true;
		zwp_pointer_gesture_swipe_v1_send_begin(
			gesture->resource, serial, time, surface, fingers);
	}
}

void
udroid_input_gestures_swipe_begin(unsigned int fingers)
{
	if (host.initialized)
		gesture_swipe_begin(fingers);
}

void
udroid_input_gestures_swipe_update(double dx, double dy)
{
	struct wl_client *client = NULL;
	struct gesture_resource *gesture;
	uint32_t time;

	if (!host.initialized)
		return;
	if (!focused_surface_resource(&client))
		return;
	time = gesture_time_ms();
	wl_list_for_each(gesture, &host.gestures, link) {
		if (gesture->kind != GESTURE_SWIPE || !gesture->active ||
		    wl_resource_get_client(gesture->resource) != client)
			continue;
		zwp_pointer_gesture_swipe_v1_send_update(
			gesture->resource, time, wl_fixed_from_double(dx),
			wl_fixed_from_double(dy));
	}
}

void
udroid_input_gestures_swipe_end(bool cancelled)
{
	struct wl_client *client = NULL;
	struct gesture_resource *gesture;
	uint32_t serial;
	uint32_t time;

	if (!host.initialized)
		return;
	serial = wl_display_next_serial(host.ec->wl_display);
	time = gesture_time_ms();
	(void) focused_surface_resource(&client);
	wl_list_for_each(gesture, &host.gestures, link) {
		if (gesture->kind != GESTURE_SWIPE || !gesture->active)
			continue;
		zwp_pointer_gesture_swipe_v1_send_end(
			gesture->resource, serial, time, cancelled ? 1 : 0);
		gesture->active = false;
	}
}

void
udroid_input_gestures_pinch_begin(unsigned int fingers)
{
	struct wl_client *client = NULL;
	struct wl_resource *surface = focused_surface_resource(&client);
	struct gesture_resource *gesture;
	uint32_t serial;
	uint32_t time;

	if (!host.initialized || !surface || !client)
		return;
	serial = wl_display_next_serial(host.ec->wl_display);
	time = gesture_time_ms();
	wl_list_for_each(gesture, &host.gestures, link) {
		if (gesture->kind != GESTURE_PINCH || !gesture->pointer ||
		    wl_resource_get_client(gesture->resource) != client)
			continue;
		gesture->active = true;
		zwp_pointer_gesture_pinch_v1_send_begin(
			gesture->resource, serial, time, surface, fingers);
	}
}

void
udroid_input_gestures_pinch_update(double dx, double dy, double scale,
				   double rotation)
{
	struct wl_client *client = NULL;
	struct gesture_resource *gesture;
	uint32_t time;

	if (!host.initialized || !focused_surface_resource(&client))
		return;
	time = gesture_time_ms();
	wl_list_for_each(gesture, &host.gestures, link) {
		if (gesture->kind != GESTURE_PINCH || !gesture->active ||
		    wl_resource_get_client(gesture->resource) != client)
			continue;
		zwp_pointer_gesture_pinch_v1_send_update(
			gesture->resource, time, wl_fixed_from_double(dx),
			wl_fixed_from_double(dy), wl_fixed_from_double(scale),
			wl_fixed_from_double(rotation));
	}
}

void
udroid_input_gestures_pinch_end(bool cancelled)
{
	struct gesture_resource *gesture;
	uint32_t serial;
	uint32_t time;

	if (!host.initialized)
		return;
	serial = wl_display_next_serial(host.ec->wl_display);
	time = gesture_time_ms();
	wl_list_for_each(gesture, &host.gestures, link) {
		if (gesture->kind != GESTURE_PINCH || !gesture->active)
			continue;
		zwp_pointer_gesture_pinch_v1_send_end(
			gesture->resource, serial, time, cancelled ? 1 : 0);
		gesture->active = false;
	}
}

void
udroid_input_gestures_hold_begin(unsigned int fingers)
{
	struct wl_client *client = NULL;
	struct wl_resource *surface = focused_surface_resource(&client);
	struct gesture_resource *gesture;
	uint32_t serial;
	uint32_t time;

	if (!host.initialized || !surface || !client)
		return;
	serial = wl_display_next_serial(host.ec->wl_display);
	time = gesture_time_ms();
	wl_list_for_each(gesture, &host.gestures, link) {
		if (gesture->kind != GESTURE_HOLD || !gesture->pointer ||
		    wl_resource_get_client(gesture->resource) != client)
			continue;
		gesture->active = true;
		zwp_pointer_gesture_hold_v1_send_begin(
			gesture->resource, serial, time, surface, fingers);
	}
}

void
udroid_input_gestures_hold_end(bool cancelled)
{
	struct gesture_resource *gesture;
	uint32_t serial;
	uint32_t time;

	if (!host.initialized)
		return;
	serial = wl_display_next_serial(host.ec->wl_display);
	time = gesture_time_ms();
	wl_list_for_each(gesture, &host.gestures, link) {
		if (gesture->kind != GESTURE_HOLD || !gesture->active)
			continue;
		zwp_pointer_gesture_hold_v1_send_end(
			gesture->resource, serial, time, cancelled ? 1 : 0);
		gesture->active = false;
	}
}

void
udroid_input_gestures_init(struct weston_compositor *ec,
			   struct weston_seat *seat)
{
	host.ec = ec;
	host.seat = seat;
	host.initialized = true;
	wl_list_init(&host.gestures);
	host.manager = wl_global_create(
		ec->wl_display, &zwp_pointer_gestures_v1_interface, 3, &host,
		gestures_bind);
	if (!host.manager)
		weston_log("uDroid: failed to create pointer gestures manager\n");
}

void
udroid_input_gestures_shutdown(void)
{
	if (!host.initialized)
		return;
	host.initialized = false;
	if (host.manager) {
		wl_global_destroy(host.manager);
		host.manager = NULL;
	}
	host.seat = NULL;
}
