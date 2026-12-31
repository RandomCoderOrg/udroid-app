#include <stdlib.h>
#include <string.h>

#include "uwayland_backend.h"

extern const struct uwayland_backend_ops uwayland_backend_weston_ops;

static const struct uwayland_backend_ops *const BACKENDS[] = {
	&uwayland_backend_weston_ops,
};

struct uwayland_backend *
uwayland_backend_create(const char *requested_name)
{
	const char *name = requested_name;
	size_t i;

	if (!name || !*name)
		name = getenv("UWAYLAND_BACKEND");
	for (i = 0; i < sizeof(BACKENDS) / sizeof(BACKENDS[0]); i++) {
		if (name && *name && strcmp(name, BACKENDS[i]->name) != 0)
			continue;
		struct uwayland_backend *backend = calloc(1, sizeof(*backend));
		if (!backend)
			return NULL;
		backend->ops = BACKENDS[i];
		backend->impl = NULL;
		return backend;
	}
	return NULL;
}

void
uwayland_backend_destroy(struct uwayland_backend *backend)
{
	free(backend);
}
