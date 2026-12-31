#include "config.h"

#include <stdbool.h>
#include <stdint.h>
#include <stdlib.h>

#include <wayland-server.h>
#include <libweston/libweston.h>

#include "shared/helpers.h"
#include "shared/xalloc.h"
#include "cursor-shape-v1-server-protocol.h"
#include "udroid_cursor_shape.h"
#include "uwayland_bridge.h"

struct cursor_shape_device {
	struct wl_resource *resource;
	struct wl_list link;
};

struct cursor_shape_host {
	struct wl_global *manager;
	struct wl_list devices;
	uint32_t last_shape;
	bool initialized;
};

static struct cursor_shape_host host;

static void
cursor_shape_device_destroy(struct wl_resource *resource)
{
	struct cursor_shape_device *device = wl_resource_get_user_data(resource);

	if (!device)
		return;
	wl_list_remove(&device->link);
	free(device);
	if (host.initialized && wl_list_empty(&host.devices) &&
	    host.last_shape != 1) {
		host.last_shape = 1;
		udroid_bridge_on_pointer_cursor_shape(1);
	}
}

static void
cursor_shape_device_destroy_request(struct wl_client *client,
				    struct wl_resource *resource)
{
	(void) client;
	wl_resource_destroy(resource);
}

static void
cursor_shape_device_set_shape(struct wl_client *client,
			      struct wl_resource *resource, uint32_t serial,
			      uint32_t shape)
{
	struct cursor_shape_device *device =
		wl_resource_get_user_data(resource);

	(void) client;
	(void) serial;
	(void) device;
	if (!host.initialized)
		return;
	if (shape == 0)
		return;
	if (shape != host.last_shape) {
		host.last_shape = shape;
		udroid_bridge_on_pointer_cursor_shape(shape);
	}
}

static const struct wp_cursor_shape_device_v1_interface
	cursor_shape_device_impl = {
		.destroy = cursor_shape_device_destroy_request,
		.set_shape = cursor_shape_device_set_shape,
	};

static struct cursor_shape_device *
cursor_shape_device_create(struct wl_client *client, uint32_t version,
			   uint32_t id)
{
	struct cursor_shape_device *device = xzalloc(sizeof(*device));

	device->resource = wl_resource_create(
		client, &wp_cursor_shape_device_v1_interface,
		version > 2 ? 2 : version, id);
	if (!device->resource) {
		free(device);
		wl_client_post_no_memory(client);
		return NULL;
	}
	wl_list_insert(&host.devices, &device->link);
	wl_resource_set_implementation(device->resource,
				       &cursor_shape_device_impl, device,
				       cursor_shape_device_destroy);
	return device;
}

static void
cursor_shape_manager_get_pointer(struct wl_client *client,
				 struct wl_resource *resource,
				 uint32_t id, struct wl_resource *pointer)
{
	(void) pointer;
	cursor_shape_device_create(client, wl_resource_get_version(resource),
				   id);
}

static void
cursor_shape_manager_get_tablet_tool_v2(struct wl_client *client,
					struct wl_resource *resource,
					uint32_t id,
					struct wl_resource *tablet_tool)
{
	(void) tablet_tool;
	cursor_shape_device_create(client, wl_resource_get_version(resource),
				   id);
}

static void
cursor_shape_manager_destroy(struct wl_client *client,
			     struct wl_resource *resource)
{
	(void) client;
	wl_resource_destroy(resource);
}

static const struct wp_cursor_shape_manager_v1_interface
	cursor_shape_manager_impl = {
		.destroy = cursor_shape_manager_destroy,
		.get_pointer = cursor_shape_manager_get_pointer,
		.get_tablet_tool_v2 = cursor_shape_manager_get_tablet_tool_v2,
	};

static void
cursor_shape_bind(struct wl_client *client, void *data, uint32_t version,
		  uint32_t id)
{
	struct wl_resource *resource = wl_resource_create(
		client, &wp_cursor_shape_manager_v1_interface,
		version > 2 ? 2 : version, id);

	(void) data;
	if (!resource) {
		wl_client_post_no_memory(client);
		return;
	}
	wl_resource_set_implementation(resource, &cursor_shape_manager_impl,
				       NULL, NULL);
}

void
udroid_cursor_shape_init(struct weston_compositor *ec)
{
	host.initialized = true;
	host.last_shape = 1;
	wl_list_init(&host.devices);
	host.manager = wl_global_create(
		ec->wl_display, &wp_cursor_shape_manager_v1_interface, 2, &host,
		cursor_shape_bind);
	if (!host.manager)
		weston_log("uDroid: failed to create cursor-shape manager\n");
}

void
udroid_cursor_shape_shutdown(void)
{
	if (!host.initialized)
		return;
	host.initialized = false;
	if (host.manager) {
		wl_global_destroy(host.manager);
		host.manager = NULL;
	}
	host.last_shape = 1;
}
