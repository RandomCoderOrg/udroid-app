#include <android/log.h>
#include <android/native_window.h>
#include <android/native_window_jni.h>
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <pthread.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#include <wayland-server.h>
#include <libweston/libweston.h>

#include "udroid_clipboard.h"
#include "udroid_text_input.h"
#include "udroid_wayland.h"

#define LOG_TAG "uDroid-Wayland"

JNIEXPORT jboolean JNICALL
Java_org_randomcoder_udroid_wayland_WaylandNativeBridge_nativeStart(
	JNIEnv *env, jclass clazz, jobject surface, jint width, jint height,
	jint refresh, jstring socket_name);
JNIEXPORT void JNICALL
Java_org_randomcoder_udroid_wayland_WaylandNativeBridge_nativeStop(JNIEnv *env,
								   jclass clazz);
JNIEXPORT jboolean JNICALL
Java_org_randomcoder_udroid_wayland_WaylandNativeBridge_nativeUpdateSurface(
	JNIEnv *env, jclass clazz, jobject surface, jint width, jint height);
JNIEXPORT void JNICALL
Java_org_randomcoder_udroid_wayland_WaylandNativeBridge_nativePointerMotionAbsolute(
	JNIEnv *env, jclass clazz, jdouble x, jdouble y);
JNIEXPORT void JNICALL
Java_org_randomcoder_udroid_wayland_WaylandNativeBridge_nativePointerMotionRelative(
	JNIEnv *env, jclass clazz, jdouble dx, jdouble dy);
JNIEXPORT void JNICALL
Java_org_randomcoder_udroid_wayland_WaylandNativeBridge_nativePointerAxis(
	JNIEnv *env, jclass clazz, jdouble dx, jdouble dy);
JNIEXPORT void JNICALL
Java_org_randomcoder_udroid_wayland_WaylandNativeBridge_nativePointerButton(
	JNIEnv *env, jclass clazz, jint button, jboolean pressed);
JNIEXPORT void JNICALL
Java_org_randomcoder_udroid_wayland_WaylandNativeBridge_nativeKey(JNIEnv *env,
								  jclass clazz,
								  jint keycode,
								  jboolean pressed);
JNIEXPORT void JNICALL
Java_org_randomcoder_udroid_wayland_WaylandNativeBridge_nativeSetClipboardText(
	JNIEnv *env, jclass clazz, jstring text);
JNIEXPORT void JNICALL
Java_org_randomcoder_udroid_wayland_WaylandNativeBridge_nativeTextInputCommit(
	JNIEnv *env, jclass clazz, jstring text);
JNIEXPORT void JNICALL
Java_org_randomcoder_udroid_wayland_WaylandNativeBridge_nativeTextInputPreedit(
	JNIEnv *env, jclass clazz, jstring text);
JNIEXPORT void JNICALL
Java_org_randomcoder_udroid_wayland_WaylandNativeBridge_nativeTextInputDelete(
	JNIEnv *env, jclass clazz, jint before, jint after);
JNIEXPORT void JNICALL
Java_org_randomcoder_udroid_wayland_WaylandNativeBridge_nativeTextInputAction(
	JNIEnv *env, jclass clazz, jint action);

/* Kiosk shell and screenshooter symbols normally supplied by weston frontend. */
struct weston_config;
extern int wet_shell_init(struct weston_compositor *ec, int *argc, char *argv[]);
extern void screenshooter_create(struct weston_compositor *ec);
WL_EXPORT struct weston_config *wet_get_config(struct weston_compositor *ec);

WL_EXPORT struct weston_config *
wet_get_config(struct weston_compositor *ec)
{
	(void) ec;
	return NULL;
}

WL_EXPORT void
screenshooter_create(struct weston_compositor *ec)
{
	(void) ec;
}

#define UDROID_INPUT_QUEUE_CAPACITY 256

enum udroid_input_type {
	UDROID_INPUT_POINTER_ABSOLUTE,
	UDROID_INPUT_POINTER_RELATIVE,
	UDROID_INPUT_POINTER_AXIS,
	UDROID_INPUT_POINTER_BUTTON,
	UDROID_INPUT_KEY,
	UDROID_INPUT_TEXT_COMMIT,
	UDROID_INPUT_TEXT_PREEDIT,
	UDROID_INPUT_TEXT_DELETE,
	UDROID_INPUT_TEXT_ACTION,
	UDROID_INPUT_CLIPBOARD_SET,
	UDROID_INPUT_UPDATE_SURFACE,
};

struct udroid_input_event {
	enum udroid_input_type type;
	double a;
	double b;
	uint32_t code;
	uint32_t code2;
	bool pressed;
	char *text;
	ANativeWindow *window;
	int width;
	int height;
};

struct udroid_wayland_state {
	struct wl_display *display;
	struct weston_compositor *compositor;
	struct weston_log_context *log_ctx;
	struct wl_event_source *stop_source;
	int stop_pipe[2];
	struct wl_event_source *input_source;
	int input_pipe[2];
	pthread_mutex_t input_lock;
	struct udroid_input_event input_queue[UDROID_INPUT_QUEUE_CAPACITY];
	size_t input_head;
	size_t input_tail;
	ANativeWindow *window;
	pthread_t thread;
	bool thread_started;
	bool running;
};

static pthread_mutex_t state_lock = PTHREAD_MUTEX_INITIALIZER;
static struct udroid_wayland_state *global_state;

static JavaVM *bridge_vm;
static jclass bridge_class;
static jmethodID g_clipboard_callback;
static jmethodID g_text_callback;

static int
log_android(const char *fmt, va_list ap)
{
	return __android_log_vprint(ANDROID_LOG_INFO, LOG_TAG, fmt, ap);
}

static int
log_android_continue(const char *fmt, va_list ap)
{
	return __android_log_vprint(ANDROID_LOG_INFO, LOG_TAG, fmt, ap);
}

static JNIEnv *
attach_bridge_env(bool *detached)
{
	JNIEnv *env = NULL;
	jint result;

	*detached = false;
	if (!bridge_vm)
		return NULL;
	result = (*bridge_vm)->GetEnv(bridge_vm, (void **) &env,
				      JNI_VERSION_1_6);
	if (result == JNI_EDETACHED) {
		if ((*bridge_vm)->AttachCurrentThread(bridge_vm,
						      (JNIEnv **) &env,
						      NULL) != JNI_OK)
			return NULL;
		*detached = true;
	} else if (result != JNI_OK) {
		return NULL;
	}
	return env;
}

static void
detach_bridge_env(bool detached)
{
	if (detached && bridge_vm)
		(*bridge_vm)->DetachCurrentThread(bridge_vm);
}

static jstring
utf8_to_jstring(JNIEnv *env, const char *text)
{
	const unsigned char *cursor = (const unsigned char *) (text ? text : "");
	size_t capacity = strlen((const char *) cursor) + 1;
	jchar *utf16;
	size_t length = 0;
	jstring result;

	utf16 = malloc(capacity * sizeof(jchar));
	if (!utf16)
		return NULL;
	while (*cursor) {
		uint32_t codepoint;
		if (*cursor < 0x80) {
			codepoint = *cursor++;
		} else if ((*cursor & 0xe0) == 0xc0 && cursor[1]) {
			codepoint = ((uint32_t) (cursor[0] & 0x1f) << 6) |
				    (cursor[1] & 0x3f);
			cursor += 2;
		} else if ((*cursor & 0xf0) == 0xe0 && cursor[1] &&
			   cursor[2]) {
			codepoint = ((uint32_t) (cursor[0] & 0x0f) << 12) |
				    ((uint32_t) (cursor[1] & 0x3f) << 6) |
				    (cursor[2] & 0x3f);
			cursor += 3;
		} else if ((*cursor & 0xf8) == 0xf0 && cursor[1] &&
			   cursor[2] && cursor[3]) {
			codepoint = ((uint32_t) (cursor[0] & 0x07) << 18) |
				    ((uint32_t) (cursor[1] & 0x3f) << 12) |
				    ((uint32_t) (cursor[2] & 0x3f) << 6) |
				    (cursor[3] & 0x3f);
			cursor += 4;
		} else {
			codepoint = 0xfffd;
			cursor++;
		}
		if (codepoint <= 0xffff) {
			utf16[length++] = (jchar) codepoint;
		} else {
			codepoint -= 0x10000;
			utf16[length++] =
				(jchar) (0xd800 | (codepoint >> 10));
			utf16[length++] =
				(jchar) (0xdc00 | (codepoint & 0x3ff));
		}
	}
	result = (*env)->NewString(env, utf16, (jsize) length);
	free(utf16);
	return result;
}

static char *
jstring_to_utf8(JNIEnv *env, jstring value)
{
	const jchar *chars;
	jsize length;
	char *result;
	size_t capacity;
	size_t out = 0;
	jsize i;

	if (!value)
		return strdup("");
	length = (*env)->GetStringLength(env, value);
	chars = (*env)->GetStringChars(env, value, NULL);
	if (!chars)
		return NULL;
	capacity = (size_t) length * 4 + 1;
	result = malloc(capacity);
	if (!result) {
		(*env)->ReleaseStringChars(env, value, chars);
		return NULL;
	}
	for (i = 0; i < length; i++) {
		uint32_t codepoint = chars[i];
		if (codepoint >= 0xd800 && codepoint <= 0xdbff &&
		    i + 1 < length && chars[i + 1] >= 0xdc00 &&
		    chars[i + 1] <= 0xdfff) {
			codepoint = 0x10000 +
				    (((codepoint - 0xd800) << 10) |
				     (chars[i + 1] - 0xdc00));
			i++;
		}
		if (codepoint < 0x80) {
			result[out++] = (char) codepoint;
		} else if (codepoint < 0x800) {
			result[out++] = (char) (0xc0 | (codepoint >> 6));
			result[out++] = (char) (0x80 | (codepoint & 0x3f));
		} else if (codepoint < 0x10000) {
			result[out++] = (char) (0xe0 | (codepoint >> 12));
			result[out++] =
				(char) (0x80 | ((codepoint >> 6) & 0x3f));
			result[out++] = (char) (0x80 | (codepoint & 0x3f));
		} else {
			result[out++] = (char) (0xf0 | (codepoint >> 18));
			result[out++] =
				(char) (0x80 | ((codepoint >> 12) & 0x3f));
			result[out++] =
				(char) (0x80 | ((codepoint >> 6) & 0x3f));
			result[out++] = (char) (0x80 | (codepoint & 0x3f));
		}
	}
	result[out] = '\0';
	(*env)->ReleaseStringChars(env, value, chars);
	return result;
}

void
udroid_bridge_on_guest_clipboard_text(const char *text)
{
	JNIEnv *env;
	bool detached;
	jstring value;

	if (!bridge_class || !g_clipboard_callback)
		return;
	env = attach_bridge_env(&detached);
	if (!env)
		return;
	value = utf8_to_jstring(env, text);
	if (value) {
		(*env)->CallStaticVoidMethod(env, bridge_class,
					     g_clipboard_callback, value);
		(*env)->DeleteLocalRef(env, value);
	}
	detach_bridge_env(detached);
}

void
udroid_bridge_on_text_input_state(bool enabled, uint32_t hint,
				  uint32_t purpose, const char *surrounding,
				  int32_t cursor, int32_t anchor, int32_t x,
				  int32_t y, int32_t width, int32_t height)
{
	JNIEnv *env;
	bool detached;
	jstring text;

	if (!bridge_class || !g_text_callback)
		return;
	env = attach_bridge_env(&detached);
	if (!env)
		return;
	text = utf8_to_jstring(env, surrounding);
	if (text) {
		(*env)->CallStaticVoidMethod(
			env, bridge_class, g_text_callback,
			enabled ? JNI_TRUE : JNI_FALSE, (jint) hint,
			(jint) purpose, text, (jint) cursor, (jint) anchor,
			(jint) x, (jint) y, (jint) width, (jint) height);
		(*env)->DeleteLocalRef(env, text);
	}
	detach_bridge_env(detached);
}

static void
destroy_event_payload(const struct udroid_input_event *event)
{
	if (event->text)
		free(event->text);
	if (event->window)
		ANativeWindow_release(event->window);
}

static void
handle_exit(struct weston_compositor *compositor)
{
	wl_display_terminate(compositor->wl_display);
}

static int
stop_source_handler(int fd, uint32_t mask, void *data)
{
	struct udroid_wayland_state *state = data;
	char byte;

	(void) mask;
	if (read(fd, &byte, 1) < 0)
		__android_log_print(ANDROID_LOG_WARN, LOG_TAG, "stop pipe read: %s",
				    strerror(errno));
	wl_display_terminate(state->display);
	return 0;
}

static int
input_source_handler(int fd, uint32_t mask, void *data)
{
	struct udroid_wayland_state *state = data;
	char buf[64];
	struct udroid_input_event event;

	(void) mask;
	while (read(fd, buf, sizeof(buf)) > 0)
		;

	for (;;) {
		pthread_mutex_lock(&state->input_lock);
		if (state->input_head == state->input_tail) {
			pthread_mutex_unlock(&state->input_lock);
			break;
		}
		event = state->input_queue[state->input_head];
		state->input_head =
			(state->input_head + 1) % UDROID_INPUT_QUEUE_CAPACITY;
		pthread_mutex_unlock(&state->input_lock);

		switch (event.type) {
		case UDROID_INPUT_POINTER_ABSOLUTE:
			udroid_wayland_pointer_motion_absolute(event.a, event.b);
			break;
		case UDROID_INPUT_POINTER_RELATIVE:
			udroid_wayland_pointer_motion_relative(event.a, event.b);
			break;
		case UDROID_INPUT_POINTER_AXIS:
			udroid_wayland_pointer_axis(event.a, event.b);
			break;
		case UDROID_INPUT_POINTER_BUTTON:
			udroid_wayland_pointer_button(event.code, event.pressed);
			break;
		case UDROID_INPUT_KEY:
			udroid_wayland_key(event.code, event.pressed);
			break;
		case UDROID_INPUT_TEXT_COMMIT:
			udroid_text_input_commit_text(event.text ? event.text : "");
			break;
		case UDROID_INPUT_TEXT_PREEDIT:
			udroid_text_input_set_preedit(event.text ? event.text : "");
			break;
		case UDROID_INPUT_TEXT_DELETE:
			udroid_text_input_delete_surrounding(event.code,
							     event.code2);
			break;
		case UDROID_INPUT_TEXT_ACTION:
			udroid_text_input_action(event.code);
			break;
		case UDROID_INPUT_CLIPBOARD_SET:
			udroid_clipboard_set_android_text(event.text ? event.text : "");
			break;
		case UDROID_INPUT_UPDATE_SURFACE:
			udroid_android_backend_update_surface(
				event.window, event.width, event.height);
			event.window = NULL;
			break;
		}
		destroy_event_payload(&event);
	}
	return 0;
}

static bool
enqueue_input_event(const struct udroid_input_event *event)
{
	struct udroid_wayland_state *state;
	size_t next;
	char byte = 1;
	bool queued = false;

	pthread_mutex_lock(&state_lock);
	state = global_state;
	if (state && state->input_pipe[1] >= 0) {
		pthread_mutex_lock(&state->input_lock);
		next = (state->input_tail + 1) % UDROID_INPUT_QUEUE_CAPACITY;
		if (next != state->input_head) {
			state->input_queue[state->input_tail] = *event;
			state->input_tail = next;
			queued = true;
		}
		pthread_mutex_unlock(&state->input_lock);
		if (queued)
			(void) write(state->input_pipe[1], &byte, sizeof(byte));
	}
	pthread_mutex_unlock(&state_lock);
	if (!queued)
		destroy_event_payload(event);
	return queued;
}

static void *
compositor_thread(void *data)
{
	struct udroid_wayland_state *state = data;

	wl_display_run(state->display);

	if (state->input_source) {
		wl_event_source_remove(state->input_source);
		state->input_source = NULL;
	}
	if (state->stop_source) {
		wl_event_source_remove(state->stop_source);
		state->stop_source = NULL;
	}
	if (state->compositor) {
		udroid_text_input_shutdown();
		udroid_clipboard_shutdown();
		udroid_android_backend_release_seat();
		weston_compositor_destroy(state->compositor);
		state->compositor = NULL;
	}
	if (state->display) {
		wl_display_destroy(state->display);
		state->display = NULL;
	}
	if (state->stop_pipe[0] >= 0) {
		close(state->stop_pipe[0]);
		state->stop_pipe[0] = -1;
	}
	if (state->stop_pipe[1] >= 0) {
		close(state->stop_pipe[1]);
		state->stop_pipe[1] = -1;
	}
	if (state->input_pipe[0] >= 0) {
		close(state->input_pipe[0]);
		state->input_pipe[0] = -1;
	}
	if (state->input_pipe[1] >= 0) {
		close(state->input_pipe[1]);
		state->input_pipe[1] = -1;
	}
	if (state->window) {
		ANativeWindow_release(state->window);
		state->window = NULL;
	}
	if (state->log_ctx) {
		weston_log_ctx_destroy(state->log_ctx);
		state->log_ctx = NULL;
	}

	pthread_mutex_lock(&state_lock);
	state->running = false;
	pthread_mutex_unlock(&state_lock);

	__android_log_print(ANDROID_LOG_INFO, LOG_TAG, "compositor thread stopped");
	return NULL;
}

static bool
start_compositor(struct udroid_wayland_state *state, JNIEnv *env,
		 jobject surface, jint width, jint height, jint refresh,
		 const char *socket_name)
{
	struct weston_compositor *ec = NULL;
	const char *xdg_runtime_dir;
	char *argv[] = { (char *) "udroid-wayland", NULL };
	int argc = 1;
	int ret;

	xdg_runtime_dir = getenv("XDG_RUNTIME_DIR");
	if (!xdg_runtime_dir || !xdg_runtime_dir[0]) {
		__android_log_print(ANDROID_LOG_ERROR, LOG_TAG,
				    "XDG_RUNTIME_DIR is not set");
		return false;
	}

	weston_log_set_handler(log_android, log_android_continue);
	state->log_ctx = weston_log_ctx_create();
	if (!state->log_ctx) {
		__android_log_print(ANDROID_LOG_ERROR, LOG_TAG,
				    "weston_log_ctx_create failed");
		return false;
	}

	state->display = wl_display_create();
	if (!state->display) {
		__android_log_print(ANDROID_LOG_ERROR, LOG_TAG,
				    "wl_display_create failed");
		return false;
	}

	state->window = ANativeWindow_fromSurface(env, surface);
	if (!state->window) {
		__android_log_print(ANDROID_LOG_ERROR, LOG_TAG,
				    "ANativeWindow_fromSurface failed");
		return false;
	}

	ec = weston_compositor_create(state->display, state->log_ctx, state, NULL);
	if (!ec) {
		__android_log_print(ANDROID_LOG_ERROR, LOG_TAG,
				    "weston_compositor_create failed");
		return false;
	}
	state->compositor = ec;
	ec->idle_time = 300;
	ec->default_pointer_grab = NULL;
	ec->exit = handle_exit;
	ec->kb_repeat_rate = 25;
	ec->kb_repeat_delay = 600;
	if (weston_compositor_set_xkb_rule_names(ec, NULL) < 0) {
		__android_log_print(ANDROID_LOG_ERROR, LOG_TAG,
				    "failed to initialize XKB rules");
		return false;
	}

	ret = udroid_android_backend_init(ec, state->window, width, height, refresh);
	if (ret < 0) {
		__android_log_print(ANDROID_LOG_ERROR, LOG_TAG,
				    "android backend init failed");
		return false;
	}
	/* The backend acquired its own ANativeWindow reference. */
	ANativeWindow_release(state->window);
	state->window = NULL;

	if (weston_compositor_backends_loaded(ec) < 0) {
		__android_log_print(ANDROID_LOG_ERROR, LOG_TAG,
				    "weston_compositor_backends_loaded failed");
		return false;
	}

	if (udroid_android_backend_start_output(ec) < 0) {
		__android_log_print(ANDROID_LOG_ERROR, LOG_TAG,
				    "android output start failed");
		return false;
	}

	if (wet_shell_init(ec, &argc, argv) < 0) {
		__android_log_print(ANDROID_LOG_ERROR, LOG_TAG,
				    "kiosk shell init failed");
		return false;
	}

	{
		struct weston_seat *seat = udroid_android_backend_get_seat();
		if (seat) {
			udroid_clipboard_init(seat);
			udroid_text_input_init(ec, seat);
		}
	}

	if (wl_display_add_socket(state->display, socket_name) < 0) {
		__android_log_print(ANDROID_LOG_ERROR, LOG_TAG,
				    "wl_display_add_socket(%s) failed: %s", socket_name,
				    strerror(errno));
		return false;
	}

	if (pipe(state->stop_pipe) < 0) {
		__android_log_print(ANDROID_LOG_ERROR, LOG_TAG,
				    "stop pipe failed: %s", strerror(errno));
		return false;
	}
	state->stop_source = wl_event_loop_add_fd(
		wl_display_get_event_loop(state->display), state->stop_pipe[0],
		WL_EVENT_READABLE, stop_source_handler, state);
	if (!state->stop_source) {
		__android_log_print(ANDROID_LOG_ERROR, LOG_TAG,
				    "wl_event_loop_add_fd failed");
		return false;
	}

	if (pipe(state->input_pipe) < 0) {
		__android_log_print(ANDROID_LOG_ERROR, LOG_TAG,
				    "input pipe failed: %s", strerror(errno));
		return false;
	}
	if (fcntl(state->input_pipe[0], F_SETFL, O_NONBLOCK) < 0 ||
	    fcntl(state->input_pipe[1], F_SETFL, O_NONBLOCK) < 0) {
		__android_log_print(ANDROID_LOG_ERROR, LOG_TAG,
				    "input pipe nonblock failed: %s", strerror(errno));
		return false;
	}
	state->input_source = wl_event_loop_add_fd(
		wl_display_get_event_loop(state->display), state->input_pipe[0],
		WL_EVENT_READABLE, input_source_handler, state);
	if (!state->input_source) {
		__android_log_print(ANDROID_LOG_ERROR, LOG_TAG,
				    "input wl_event_loop_add_fd failed");
		return false;
	}

	state->running = true;
	if (pthread_create(&state->thread, NULL, compositor_thread, state) != 0) {
		state->running = false;
		__android_log_print(ANDROID_LOG_ERROR, LOG_TAG,
				    "pthread_create failed");
		return false;
	}
	state->thread_started = true;

	__android_log_print(ANDROID_LOG_INFO, LOG_TAG,
			    "compositor started: socket=%s size=%dx%d refresh=%d",
			    socket_name, (int) width, (int) height, (int) refresh);
	return true;
}

static void
cleanup_failed_start(struct udroid_wayland_state *state)
{
	if (state->input_source) {
		wl_event_source_remove(state->input_source);
		state->input_source = NULL;
	}
	if (state->stop_source) {
		wl_event_source_remove(state->stop_source);
		state->stop_source = NULL;
	}
	if (state->compositor) {
		udroid_text_input_shutdown();
		udroid_clipboard_shutdown();
		udroid_android_backend_release_seat();
		weston_compositor_destroy(state->compositor);
		state->compositor = NULL;
	}
	if (state->display) {
		wl_display_destroy(state->display);
		state->display = NULL;
	}
	if (state->window) {
		ANativeWindow_release(state->window);
		state->window = NULL;
	}
	if (state->stop_pipe[0] >= 0) {
		close(state->stop_pipe[0]);
		state->stop_pipe[0] = -1;
	}
	if (state->stop_pipe[1] >= 0) {
		close(state->stop_pipe[1]);
		state->stop_pipe[1] = -1;
	}
	if (state->input_pipe[0] >= 0) {
		close(state->input_pipe[0]);
		state->input_pipe[0] = -1;
	}
	if (state->input_pipe[1] >= 0) {
		close(state->input_pipe[1]);
		state->input_pipe[1] = -1;
	}
	if (state->log_ctx) {
		weston_log_ctx_destroy(state->log_ctx);
		state->log_ctx = NULL;
	}
	pthread_mutex_destroy(&state->input_lock);
	free(state);
}

JNIEXPORT jint JNICALL
JNI_OnLoad(JavaVM *vm, void *reserved)
{
	(void) reserved;
	bridge_vm = vm;
	return JNI_VERSION_1_6;
}

static void
init_bridge_callbacks(JNIEnv *env, jclass clazz)
{
	bridge_class = (*env)->NewGlobalRef(env, clazz);
	g_clipboard_callback =
		(*env)->GetStaticMethodID(env, clazz, "onGuestClipboardText",
					  "(Ljava/lang/String;)V");
	g_text_callback = (*env)->GetStaticMethodID(
		env, clazz, "onTextInputState",
		"(ZIILjava/lang/String;IIIIII)V");
	if (!g_clipboard_callback)
		__android_log_print(ANDROID_LOG_ERROR, LOG_TAG,
				    "missing Java clipboard callback");
	if (!g_text_callback)
		__android_log_print(ANDROID_LOG_ERROR, LOG_TAG,
				    "missing Java text-input callback");
}

JNIEXPORT jboolean JNICALL
Java_org_randomcoder_udroid_wayland_WaylandNativeBridge_nativeStart(
	JNIEnv *env, jclass clazz, jobject surface, jint width, jint height,
	jint refresh, jstring socket_name)
{
	struct udroid_wayland_state *state;
	const char *socket_chars;
	bool started;

	if (!bridge_vm)
		(*env)->GetJavaVM(env, &bridge_vm);
	if (!bridge_class)
		init_bridge_callbacks(env, clazz);
	pthread_mutex_lock(&state_lock);
	if (global_state) {
		pthread_mutex_unlock(&state_lock);
		__android_log_print(ANDROID_LOG_WARN, LOG_TAG,
				    "compositor already running");
		return JNI_FALSE;
	}
	pthread_mutex_unlock(&state_lock);

	if (!surface || !socket_name)
		return JNI_FALSE;
	socket_chars = (*env)->GetStringUTFChars(env, socket_name, NULL);
	if (!socket_chars)
		return JNI_FALSE;

	state = calloc(1, sizeof(*state));
	if (!state) {
		(*env)->ReleaseStringUTFChars(env, socket_name, socket_chars);
		return JNI_FALSE;
	}
	state->stop_pipe[0] = -1;
	state->stop_pipe[1] = -1;
	state->input_pipe[0] = -1;
	state->input_pipe[1] = -1;
	pthread_mutex_init(&state->input_lock, NULL);

	started = start_compositor(state, env, surface, width, height, refresh,
				   socket_chars);
	(*env)->ReleaseStringUTFChars(env, socket_name, socket_chars);
	if (!started) {
		cleanup_failed_start(state);
		return JNI_FALSE;
	}

	pthread_mutex_lock(&state_lock);
	global_state = state;
	pthread_mutex_unlock(&state_lock);
	return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_org_randomcoder_udroid_wayland_WaylandNativeBridge_nativeStop(JNIEnv *env,
								   jclass clazz)
{
	struct udroid_wayland_state *state;
	pthread_t thread;
	bool join = false;

	(void) env;
	(void) clazz;

	pthread_mutex_lock(&state_lock);
	state = global_state;
	global_state = NULL;
	pthread_mutex_unlock(&state_lock);
	if (!state)
		return;

	if (state->stop_pipe[1] >= 0) {
		char byte = 1;
		if (write(state->stop_pipe[1], &byte, 1) < 0) {
			__android_log_print(ANDROID_LOG_WARN, LOG_TAG,
					    "stop pipe write: %s", strerror(errno));
		}
	}
	if (state->thread_started) {
		thread = state->thread;
		join = true;
	}
	if (join)
		pthread_join(thread, NULL);
	pthread_mutex_destroy(&state->input_lock);
	free(state);
}

JNIEXPORT jboolean JNICALL
Java_org_randomcoder_udroid_wayland_WaylandNativeBridge_nativeUpdateSurface(
	JNIEnv *env, jclass clazz, jobject surface, jint width, jint height)
{
	struct udroid_input_event event = { 0 };
	ANativeWindow *window = NULL;

	(void) clazz;
	if (surface) {
		window = ANativeWindow_fromSurface(env, surface);
		if (!window)
			return JNI_FALSE;
	}
	event.type = UDROID_INPUT_UPDATE_SURFACE;
	event.window = window;
	event.width = (int) width;
	event.height = (int) height;
	return enqueue_input_event(&event) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_org_randomcoder_udroid_wayland_WaylandNativeBridge_nativePointerMotionAbsolute(
	JNIEnv *env, jclass clazz, jdouble x, jdouble y)
{
	struct udroid_input_event event = { 0 };

	(void) env;
	(void) clazz;
	event.type = UDROID_INPUT_POINTER_ABSOLUTE;
	event.a = x;
	event.b = y;
	enqueue_input_event(&event);
}

JNIEXPORT void JNICALL
Java_org_randomcoder_udroid_wayland_WaylandNativeBridge_nativePointerMotionRelative(
	JNIEnv *env, jclass clazz, jdouble dx, jdouble dy)
{
	struct udroid_input_event event = { 0 };

	(void) env;
	(void) clazz;
	event.type = UDROID_INPUT_POINTER_RELATIVE;
	event.a = dx;
	event.b = dy;
	enqueue_input_event(&event);
}

JNIEXPORT void JNICALL
Java_org_randomcoder_udroid_wayland_WaylandNativeBridge_nativePointerAxis(
	JNIEnv *env, jclass clazz, jdouble dx, jdouble dy)
{
	struct udroid_input_event event = { 0 };

	(void) env;
	(void) clazz;
	event.type = UDROID_INPUT_POINTER_AXIS;
	event.a = dx;
	event.b = dy;
	enqueue_input_event(&event);
}

JNIEXPORT void JNICALL
Java_org_randomcoder_udroid_wayland_WaylandNativeBridge_nativePointerButton(
	JNIEnv *env, jclass clazz, jint button, jboolean pressed)
{
	struct udroid_input_event event = { 0 };

	(void) env;
	(void) clazz;
	event.type = UDROID_INPUT_POINTER_BUTTON;
	event.code = (uint32_t) button;
	event.pressed = pressed == JNI_TRUE;
	enqueue_input_event(&event);
}

JNIEXPORT void JNICALL
Java_org_randomcoder_udroid_wayland_WaylandNativeBridge_nativeKey(JNIEnv *env,
								  jclass clazz,
								  jint keycode,
								  jboolean pressed)
{
	struct udroid_input_event event = { 0 };

	(void) env;
	(void) clazz;
	event.type = UDROID_INPUT_KEY;
	event.code = (uint32_t) keycode;
	event.pressed = pressed == JNI_TRUE;
	enqueue_input_event(&event);
}

JNIEXPORT void JNICALL
Java_org_randomcoder_udroid_wayland_WaylandNativeBridge_nativeSetClipboardText(
	JNIEnv *env, jclass clazz, jstring text)
{
	struct udroid_input_event event = { 0 };
	char *utf8;

	(void) clazz;
	utf8 = jstring_to_utf8(env, text);
	if (!utf8)
		return;
	event.type = UDROID_INPUT_CLIPBOARD_SET;
	event.text = utf8;
	enqueue_input_event(&event);
}

JNIEXPORT void JNICALL
Java_org_randomcoder_udroid_wayland_WaylandNativeBridge_nativeTextInputCommit(
	JNIEnv *env, jclass clazz, jstring text)
{
	struct udroid_input_event event = { 0 };
	char *utf8;

	(void) clazz;
	utf8 = jstring_to_utf8(env, text);
	if (!utf8)
		return;
	event.type = UDROID_INPUT_TEXT_COMMIT;
	event.text = utf8;
	enqueue_input_event(&event);
}

JNIEXPORT void JNICALL
Java_org_randomcoder_udroid_wayland_WaylandNativeBridge_nativeTextInputPreedit(
	JNIEnv *env, jclass clazz, jstring text)
{
	struct udroid_input_event event = { 0 };
	char *utf8;

	(void) clazz;
	utf8 = jstring_to_utf8(env, text);
	if (!utf8)
		return;
	event.type = UDROID_INPUT_TEXT_PREEDIT;
	event.text = utf8;
	enqueue_input_event(&event);
}

JNIEXPORT void JNICALL
Java_org_randomcoder_udroid_wayland_WaylandNativeBridge_nativeTextInputDelete(
	JNIEnv *env, jclass clazz, jint before, jint after)
{
	struct udroid_input_event event = { 0 };

	(void) env;
	(void) clazz;
	event.type = UDROID_INPUT_TEXT_DELETE;
	event.code = before > 0 ? (uint32_t) before : 0;
	event.code2 = after > 0 ? (uint32_t) after : 0;
	enqueue_input_event(&event);
}

JNIEXPORT void JNICALL
Java_org_randomcoder_udroid_wayland_WaylandNativeBridge_nativeTextInputAction(
	JNIEnv *env, jclass clazz, jint action)
{
	struct udroid_input_event event = { 0 };

	(void) env;
	(void) clazz;
	event.type = UDROID_INPUT_TEXT_ACTION;
	event.code = action > 0 ? (uint32_t) action : 0;
	enqueue_input_event(&event);
}
