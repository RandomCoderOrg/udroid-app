/*
 * Minimal wp_fractional_scale_v1 global for the single embedded Android
 * output. Weston 14 generates the protocol headers but does not advertise the
 * server global; this lets clients render at exact Android density scales
 * while wl_output.scale keeps an integer fallback for legacy clients.
 */
#include "config.h"

#include <stdbool.h>
#include <stdint.h>
#include <stdlib.h>

#include <wayland-server.h>
#include <libweston/libweston.h>
#include "shared/helpers.h"

#include "fractional-scale-v1-server-protocol.h"
#include "udroid_fractional_scale.h"

struct fractional_scale_obj {
	struct wl_resource *resource;
	struct wl_resource *surface;
	struct wl_listener surface_destroy;
	struct wl_list link;
};

static struct {
	struct wl_global *global;
	struct wl_list objects;
	double preferred_scale;
	bool initialized;
} host = {
	.objects = { NULL, NULL },
	.preferred_scale = 1.0,
};

static uint32_t
preferred_scale_120(void)
{
	double scaled = host.preferred_scale * 120.0;
	uint32_t value = (uint32_t) (scaled + 0.5);

	if (value < 120)
		value = 120;
	return value;
}

static void
fractional_scale_send_preferred(struct fractional_scale_obj *obj)
{
	if (!obj || !obj->resource)
		return;
	wp_fractional_scale_v1_send_preferred_scale(obj->resource,
						    preferred_scale_120());
}

static void
fractional_scale_handle_surface_destroy(struct wl_listener *listener,
					void *data)
{
	struct fractional_scale_obj *obj =
		container_of(listener, struct fractional_scale_obj,
			     surface_destroy);

	(void) data;
	obj->surface = NULL;
	wl_list_remove(&obj->surface_destroy.link);
	wl_list_init(&obj->surface_destroy.link);
}

static void
fractional_scale_resource_destroy(struct wl_resource *resource)
{
	struct fractional_scale_obj *obj = wl_resource_get_user_data(resource);

	if (!obj)
		return;
	wl_list_remove(&obj->link);
	if (obj->surface)
		wl_list_remove(&obj->surface_destroy.link);
	free(obj);
}

static void
fractional_scale_destroy(struct wl_client *client, struct wl_resource *resource)
{
	(void) client;
	wl_resource_destroy(resource);
}

static const struct wp_fractional_scale_v1_interface
	fractional_scale_impl = {
		.destroy = fractional_scale_destroy,
	};

static void
fractional_scale_manager_destroy(struct wl_client *client,
				 struct wl_resource *resource)
{
	(void) client;
	wl_resource_destroy(resource);
}

static bool
surface_has_fractional_scale(struct wl_resource *surface)
{
	struct fractional_scale_obj *obj;

	wl_list_for_each(obj, &host.objects, link) {
		if (obj->surface == surface)
			return true;
	}
	return false;
}

static void
fractional_scale_manager_get_fractional_scale(
	struct wl_client *client, struct wl_resource *resource, uint32_t id,
	struct wl_resource *surface)
{
	struct fractional_scale_obj *obj;

	if (!surface) {
		wl_resource_post_error(
			resource,
			WP_FRACTIONAL_SCALE_MANAGER_V1_ERROR_FRACTIONAL_SCALE_EXISTS,
			"invalid surface");
		return;
	}
	if (surface_has_fractional_scale(surface)) {
		wl_resource_post_error(
			resource,
			WP_FRACTIONAL_SCALE_MANAGER_V1_ERROR_FRACTIONAL_SCALE_EXISTS,
			"surface already has a fractional scale object");
		return;
	}
	obj = calloc(1, sizeof(*obj));
	if (!obj) {
		wl_resource_post_no_memory(resource);
		return;
	}
	obj->resource = wl_resource_create(
		client, &wp_fractional_scale_v1_interface,
		wl_resource_get_version(resource), id);
	if (!obj->resource) {
		free(obj);
		wl_resource_post_no_memory(resource);
		return;
	}
	obj->surface = surface;
	obj->surface_destroy.notify = fractional_scale_handle_surface_destroy;
	wl_resource_add_destroy_listener(surface, &obj->surface_destroy);
	wl_list_insert(&host.objects, &obj->link);
	wl_resource_set_implementation(obj->resource, &fractional_scale_impl,
				       obj, fractional_scale_resource_destroy);
	fractional_scale_send_preferred(obj);
}

static const struct wp_fractional_scale_manager_v1_interface
	fractional_scale_manager_impl = {
		.destroy = fractional_scale_manager_destroy,
		.get_fractional_scale = fractional_scale_manager_get_fractional_scale,
	};

static void
fractional_scale_manager_bind(struct wl_client *client, void *data,
			      uint32_t version, uint32_t id)
{
	struct wl_resource *resource;

	(void) data;
	resource = wl_resource_create(
		client, &wp_fractional_scale_manager_v1_interface,
		version > 1 ? 1 : version, id);
	if (!resource) {
		wl_resource_post_no_memory(client);
		return;
	}
	wl_resource_set_implementation(resource, &fractional_scale_manager_impl,
				       NULL, NULL);
}

void
udroid_fractional_scale_init(struct weston_compositor *ec)
{
	if (!ec || host.initialized)
		return;
	wl_list_init(&host.objects);
	host.initialized = true;
	host.global = wl_global_create(
		ec->wl_display, &wp_fractional_scale_manager_v1_interface, 1,
		&host, fractional_scale_manager_bind);
	if (!host.global)
		weston_log("uDroid: failed to create fractional-scale manager\n");
}

void
udroid_fractional_scale_shutdown(void)
{
	struct fractional_scale_obj *obj, *tmp;

	if (!host.initialized)
		return;
	host.initialized = false;
	if (host.global) {
		wl_global_destroy(host.global);
		host.global = NULL;
	}
	wl_list_for_each_safe(obj, tmp, &host.objects, link) {
		if (obj->resource)
			wl_resource_destroy(obj->resource);
		else
			free(obj);
	}
	wl_list_init(&host.objects);
}

void
udroid_fractional_scale_set_scale(double scale)
{
	struct fractional_scale_obj *obj;

	if (scale <= 0.0)
		scale = 1.0;
	if (host.preferred_scale == scale)
		return;
	host.preferred_scale = scale;
	if (!host.initialized)
		return;
	wl_list_for_each(obj, &host.objects, link)
		fractional_scale_send_preferred(obj);
}
