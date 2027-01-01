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

#include "uwayland_backend.h"
#include "uwayland_bridge.h"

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
JNIEXPORT jboolean JNICALL
Java_org_randomcoder_udroid_wayland_WaylandNativeBridge_nativeResizeSurface(
	JNIEnv *env, jclass clazz, jint width, jint height);
JNIEXPORT jboolean JNICALL
Java_org_randomcoder_udroid_wayland_WaylandNativeBridge_nativeSetOutputConfig(
	JNIEnv *env, jclass clazz, jint scale, jint density_dpi,
	jint transform);
JNIEXPORT void JNICALL
Java_org_randomcoder_udroid_wayland_WaylandNativeBridge_nativePointerMotionAbsolute(
	JNIEnv *env, jclass clazz, jdouble x, jdouble y);
JNIEXPORT void JNICALL
Java_org_randomcoder_udroid_wayland_WaylandNativeBridge_nativePointerMotionRelative(
	JNIEnv *env, jclass clazz, jdouble dx, jdouble dy);
JNIEXPORT void JNICALL
Java_org_randomcoder_udroid_wayland_WaylandNativeBridge_nativePointerAxis(
	JNIEnv *env, jclass clazz, jdouble dx, jdouble dy, jint source,
	jboolean discrete_x, jint steps_x, jboolean discrete_y, jint steps_y);
JNIEXPORT void JNICALL
Java_org_randomcoder_udroid_wayland_WaylandNativeBridge_nativeTouchDown(
	JNIEnv *env, jclass clazz, jdouble x, jdouble y, jint id);
JNIEXPORT void JNICALL
Java_org_randomcoder_udroid_wayland_WaylandNativeBridge_nativeTouchMotion(
	JNIEnv *env, jclass clazz, jdouble x, jdouble y, jint id);
JNIEXPORT void JNICALL
Java_org_randomcoder_udroid_wayland_WaylandNativeBridge_nativeTouchUp(
	JNIEnv *env, jclass clazz, jint id);
JNIEXPORT void JNICALL
Java_org_randomcoder_udroid_wayland_WaylandNativeBridge_nativeTouchFrame(
	JNIEnv *env, jclass clazz);
JNIEXPORT void JNICALL
Java_org_randomcoder_udroid_wayland_WaylandNativeBridge_nativeTouchCancel(
	JNIEnv *env, jclass clazz);
JNIEXPORT void JNICALL
Java_org_randomcoder_udroid_wayland_WaylandNativeBridge_nativeGestureSwipeBegin(
	JNIEnv *env, jclass clazz, jint fingers);
JNIEXPORT void JNICALL
Java_org_randomcoder_udroid_wayland_WaylandNativeBridge_nativeGestureSwipeUpdate(
	JNIEnv *env, jclass clazz, jdouble dx, jdouble dy);
JNIEXPORT void JNICALL
Java_org_randomcoder_udroid_wayland_WaylandNativeBridge_nativeGestureSwipeEnd(
	JNIEnv *env, jclass clazz, jboolean cancelled);
JNIEXPORT void JNICALL
Java_org_randomcoder_udroid_wayland_WaylandNativeBridge_nativeGesturePinchBegin(
	JNIEnv *env, jclass clazz, jint fingers);
JNIEXPORT void JNICALL
Java_org_randomcoder_udroid_wayland_WaylandNativeBridge_nativeGesturePinchUpdate(
	JNIEnv *env, jclass clazz, jdouble dx, jdouble dy, jdouble scale,
	jdouble rotation);
JNIEXPORT void JNICALL
Java_org_randomcoder_udroid_wayland_WaylandNativeBridge_nativeGesturePinchEnd(
	JNIEnv *env, jclass clazz, jboolean cancelled);
JNIEXPORT void JNICALL
Java_org_randomcoder_udroid_wayland_WaylandNativeBridge_nativeGestureHoldBegin(
	JNIEnv *env, jclass clazz, jint fingers);
JNIEXPORT void JNICALL
Java_org_randomcoder_udroid_wayland_WaylandNativeBridge_nativeGestureHoldEnd(
	JNIEnv *env, jclass clazz, jboolean cancelled);
JNIEXPORT void JNICALL
Java_org_randomcoder_udroid_wayland_WaylandNativeBridge_nativeSetClipboardContent(
	JNIEnv *env, jclass clazz, jstring plain, jstring html,
	jstring uri_list, jstring image_path, jstring image_mime,
	jstring fallback_image_path, jstring fallback_image_mime);
JNIEXPORT void JNICALL
Java_org_randomcoder_udroid_wayland_WaylandNativeBridge_nativeDragBegin(
	JNIEnv *env, jclass clazz, jstring mime_types, jdouble x, jdouble y);
JNIEXPORT void JNICALL
Java_org_randomcoder_udroid_wayland_WaylandNativeBridge_nativeDragMove(
	JNIEnv *env, jclass clazz, jdouble x, jdouble y);
JNIEXPORT void JNICALL
Java_org_randomcoder_udroid_wayland_WaylandNativeBridge_nativeDragDrop(
	JNIEnv *env, jclass clazz, jdouble x, jdouble y, jstring plain,
	jstring html, jstring uri_list, jstring image_path, jstring image_mime,
	jstring fallback_image_path, jstring fallback_image_mime);
JNIEXPORT void JNICALL
Java_org_randomcoder_udroid_wayland_WaylandNativeBridge_nativeDragCancel(
	JNIEnv *env, jclass clazz);
JNIEXPORT void JNICALL
Java_org_randomcoder_udroid_wayland_WaylandNativeBridge_nativePointerButton(
	JNIEnv *env, jclass clazz, jint button, jboolean pressed);
JNIEXPORT void JNICALL
Java_org_randomcoder_udroid_wayland_WaylandNativeBridge_nativeKey(JNIEnv *env,
								  jclass clazz,
								  jint keycode,
								  jboolean pressed);
JNIEXPORT void JNICALL
Java_org_randomcoder_udroid_wayland_WaylandNativeBridge_nativeTextInputCommit(
	JNIEnv *env, jclass clazz, jstring text);
JNIEXPORT void JNICALL
Java_org_randomcoder_udroid_wayland_WaylandNativeBridge_nativeTextInputPreedit(
	JNIEnv *env, jclass clazz, jstring text, jint cursor_bytes);
JNIEXPORT void JNICALL
Java_org_randomcoder_udroid_wayland_WaylandNativeBridge_nativeTextInputDelete(
	JNIEnv *env, jclass clazz, jint before, jint after);
JNIEXPORT void JNICALL
Java_org_randomcoder_udroid_wayland_WaylandNativeBridge_nativeTextInputAction(
	JNIEnv *env, jclass clazz, jint action);

#define UDROID_INPUT_QUEUE_CAPACITY 256

enum udroid_input_type {
	UDROID_INPUT_POINTER_ABSOLUTE,
	UDROID_INPUT_POINTER_RELATIVE,
	UDROID_INPUT_POINTER_AXIS,
	UDROID_INPUT_POINTER_BUTTON,
	UDROID_INPUT_KEY,
	UDROID_INPUT_TOUCH_DOWN,
	UDROID_INPUT_TOUCH_MOTION,
	UDROID_INPUT_TOUCH_UP,
	UDROID_INPUT_TOUCH_FRAME,
	UDROID_INPUT_TOUCH_CANCEL,
	UDROID_INPUT_GESTURE_SWIPE_BEGIN,
	UDROID_INPUT_GESTURE_SWIPE_UPDATE,
	UDROID_INPUT_GESTURE_SWIPE_END,
	UDROID_INPUT_GESTURE_PINCH_BEGIN,
	UDROID_INPUT_GESTURE_PINCH_UPDATE,
	UDROID_INPUT_GESTURE_PINCH_END,
	UDROID_INPUT_GESTURE_HOLD_BEGIN,
	UDROID_INPUT_GESTURE_HOLD_END,
	UDROID_INPUT_TEXT_COMMIT,
	UDROID_INPUT_TEXT_PREEDIT,
	UDROID_INPUT_TEXT_DELETE,
	UDROID_INPUT_TEXT_ACTION,
	UDROID_INPUT_CLIPBOARD_SET,
	UDROID_INPUT_UPDATE_SURFACE,
	UDROID_INPUT_DRAG_BEGIN,
	UDROID_INPUT_DRAG_MOVE,
	UDROID_INPUT_DRAG_DROP,
	UDROID_INPUT_DRAG_CANCEL,
	UDROID_INPUT_OUTPUT_CONFIG,
};

struct udroid_input_event {
	enum udroid_input_type type;
	double a;
	double b;
	double c;
	double d;
	uint32_t code;
	uint32_t code2;
	uint32_t source;
	int32_t steps_x;
	int32_t steps_y;
	bool pressed;
	bool discrete_x;
	bool discrete_y;
	char *text;
	char *text2;
	char *text3;
	char *text4;
	char *text5;
	unsigned char *image;
	size_t image_len;
	unsigned char *fallback_image;
	size_t fallback_image_len;
	ANativeWindow *window;
	int width;
	int height;
};

struct udroid_wayland_state {
	struct wl_display *display;
	struct uwayland_backend *backend;
	struct wl_event_source *stop_source;
	int stop_pipe[2];
	struct wl_event_source *input_source;
	int input_pipe[2];
	pthread_mutex_t input_lock;
	struct udroid_input_event input_queue[UDROID_INPUT_QUEUE_CAPACITY];
	size_t input_head;
	size_t input_tail;
	pthread_t thread;
	bool thread_started;
	bool running;
};

static pthread_mutex_t state_lock = PTHREAD_MUTEX_INITIALIZER;
static struct udroid_wayland_state *global_state;

static JavaVM *bridge_vm;
static jclass bridge_class;
static jmethodID g_clipboard_callback;
static jmethodID g_drag_callback;
static jmethodID g_text_callback;
static jmethodID g_cursor_visible_callback;
static jmethodID g_cursor_shape_callback;
static jmethodID g_text_panel_callback;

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

static char *
jstring_to_utf8_opt(JNIEnv *env, jstring value)
{
	if (!value)
		return NULL;
	return jstring_to_utf8(env, value);
}

static unsigned char *
read_file_bytes(const char *path, size_t *length_out)
{
	FILE *file;
	long length;
	unsigned char *bytes;
	size_t read_length;

	*length_out = 0;
	if (!path || !*path)
		return NULL;
	file = fopen(path, "rb");
	if (!file)
		return NULL;
	if (fseek(file, 0, SEEK_END) != 0 || (length = ftell(file)) <= 0 ||
	    length > 8 * 1024 * 1024) {
		fclose(file);
		return NULL;
	}
	rewind(file);
	bytes = malloc((size_t) length);
	if (!bytes) {
		fclose(file);
		return NULL;
	}
	read_length = fread(bytes, 1, (size_t) length, file);
	fclose(file);
	if (read_length != (size_t) length) {
		free(bytes);
		return NULL;
	}
	*length_out = read_length;
	return bytes;
}

void
udroid_bridge_on_guest_clipboard_content(const char *plain, const char *html,
					 const char *uri_list,
					 const void *image, size_t image_len,
					 const char *image_mime)
{
	JNIEnv *env;
	bool detached;
	jstring plain_java = NULL;
	jstring html_java = NULL;
	jstring uri_java = NULL;
	jstring mime_java = NULL;
	jbyteArray image_java = NULL;

	if (!bridge_class || !g_clipboard_callback)
		return;
	env = attach_bridge_env(&detached);
	if (!env)
		return;
	if (plain)
		plain_java = utf8_to_jstring(env, plain);
	if (html)
		html_java = utf8_to_jstring(env, html);
	if (uri_list)
		uri_java = utf8_to_jstring(env, uri_list);
	if (image_mime)
		mime_java = utf8_to_jstring(env, image_mime);
	if (image && image_len > 0) {
		image_java = (*env)->NewByteArray(env, (jsize) image_len);
		if (image_java)
			(*env)->SetByteArrayRegion(env, image_java, 0,
						   (jsize) image_len,
						   (const jbyte *) image);
	}
	(*env)->CallStaticVoidMethod(env, bridge_class, g_clipboard_callback,
				     plain_java, html_java, uri_java,
				     image_java, mime_java);
	if (plain_java)
		(*env)->DeleteLocalRef(env, plain_java);
	if (html_java)
		(*env)->DeleteLocalRef(env, html_java);
	if (uri_java)
		(*env)->DeleteLocalRef(env, uri_java);
	if (mime_java)
		(*env)->DeleteLocalRef(env, mime_java);
	if (image_java)
		(*env)->DeleteLocalRef(env, image_java);
	detach_bridge_env(detached);
}

void
udroid_bridge_on_guest_drag_content(const char *plain, const char *html,
				     const char *uri_list,
				     const void *image, size_t image_len,
				     const char *image_mime)
{
	JNIEnv *env;
	bool detached;
	jstring plain_java = NULL;
	jstring html_java = NULL;
	jstring uri_java = NULL;
	jstring mime_java = NULL;
	jbyteArray image_java = NULL;

	if (!bridge_class || !g_drag_callback)
		return;
	env = attach_bridge_env(&detached);
	if (!env)
		return;
	if (plain)
		plain_java = utf8_to_jstring(env, plain);
	if (html)
		html_java = utf8_to_jstring(env, html);
	if (uri_list)
		uri_java = utf8_to_jstring(env, uri_list);
	if (image_mime)
		mime_java = utf8_to_jstring(env, image_mime);
	if (image && image_len > 0) {
		image_java = (*env)->NewByteArray(env, (jsize) image_len);
		if (image_java)
			(*env)->SetByteArrayRegion(env, image_java, 0,
						   (jsize) image_len,
						   (const jbyte *) image);
	}
	(*env)->CallStaticVoidMethod(env, bridge_class, g_drag_callback,
				     plain_java, html_java, uri_java,
				     image_java, mime_java);
	if (plain_java)
		(*env)->DeleteLocalRef(env, plain_java);
	if (html_java)
		(*env)->DeleteLocalRef(env, html_java);
	if (uri_java)
		(*env)->DeleteLocalRef(env, uri_java);
	if (mime_java)
		(*env)->DeleteLocalRef(env, mime_java);
	if (image_java)
		(*env)->DeleteLocalRef(env, image_java);
	detach_bridge_env(detached);
}

void
udroid_bridge_on_text_input_state(bool enabled, uint32_t hint,
				  uint32_t purpose, uint32_t available_actions,
				  const char *surrounding, int32_t cursor,
				  int32_t anchor, int32_t x, int32_t y,
				  int32_t width, int32_t height)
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
			(jint) purpose, (jint) available_actions, text,
			(jint) cursor, (jint) anchor, (jint) x, (jint) y,
			(jint) width, (jint) height);
		(*env)->DeleteLocalRef(env, text);
	}
	detach_bridge_env(detached);
}

void
udroid_bridge_on_pointer_cursor_visible(bool visible)
{
	JNIEnv *env;
	bool detached;

	if (!bridge_class || !g_cursor_visible_callback)
		return;
	env = attach_bridge_env(&detached);
	if (!env)
		return;
	(*env)->CallStaticVoidMethod(env, bridge_class,
				     g_cursor_visible_callback,
				     visible ? JNI_TRUE : JNI_FALSE);
	detach_bridge_env(detached);
}

void
udroid_bridge_on_pointer_cursor_shape(uint32_t shape)
{
	JNIEnv *env;
	bool detached;

	if (!bridge_class || !g_cursor_shape_callback)
		return;
	env = attach_bridge_env(&detached);
	if (!env)
		return;
	(*env)->CallStaticVoidMethod(env, bridge_class,
				     g_cursor_shape_callback, (jint) shape);
	detach_bridge_env(detached);
}

void
udroid_bridge_on_text_input_panel(bool show)
{
	JNIEnv *env;
	bool detached;

	if (!bridge_class || !g_text_panel_callback)
		return;
	env = attach_bridge_env(&detached);
	if (!env)
		return;
	(*env)->CallStaticVoidMethod(env, bridge_class,
				     g_text_panel_callback,
				     show ? JNI_TRUE : JNI_FALSE);
	detach_bridge_env(detached);
}

static void
destroy_event_payload(const struct udroid_input_event *event)
{
	free(event->text);
	free(event->text2);
	free(event->text3);
	free(event->text4);
	free(event->text5);
	free(event->image);
	free(event->fallback_image);
	if (event->window)
		ANativeWindow_release(event->window);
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

		{
			const struct uwayland_backend_ops *ops =
				state->backend ? state->backend->ops : NULL;

			if (!ops) {
				destroy_event_payload(&event);
				continue;
			}
			switch (event.type) {
			case UDROID_INPUT_POINTER_ABSOLUTE:
				ops->pointer_motion_absolute(event.a, event.b);
				break;
			case UDROID_INPUT_POINTER_RELATIVE:
				ops->pointer_motion_relative(event.a, event.b);
				break;
			case UDROID_INPUT_POINTER_AXIS:
				ops->pointer_axis(
					event.a, event.b, event.source,
					event.discrete_x, event.steps_x,
					event.discrete_y, event.steps_y);
				break;
			case UDROID_INPUT_POINTER_BUTTON:
				ops->pointer_button(event.code, event.pressed);
				break;
			case UDROID_INPUT_KEY:
				ops->key(event.code, event.pressed);
				break;
			case UDROID_INPUT_TOUCH_DOWN:
				ops->touch_down(event.a, event.b,
						(int32_t) event.code);
				break;
			case UDROID_INPUT_TOUCH_MOTION:
				ops->touch_motion(event.a, event.b,
						  (int32_t) event.code);
				break;
			case UDROID_INPUT_TOUCH_UP:
				ops->touch_up((int32_t) event.code);
				break;
			case UDROID_INPUT_TOUCH_FRAME:
				ops->touch_frame();
				break;
			case UDROID_INPUT_TOUCH_CANCEL:
				ops->touch_cancel();
				break;
			case UDROID_INPUT_GESTURE_SWIPE_BEGIN:
				ops->gesture_swipe_begin(event.code);
				break;
			case UDROID_INPUT_GESTURE_SWIPE_UPDATE:
				ops->gesture_swipe_update(event.a, event.b);
				break;
			case UDROID_INPUT_GESTURE_SWIPE_END:
				ops->gesture_swipe_end(event.pressed);
				break;
			case UDROID_INPUT_GESTURE_PINCH_BEGIN:
				ops->gesture_pinch_begin(event.code);
				break;
			case UDROID_INPUT_GESTURE_PINCH_UPDATE:
				ops->gesture_pinch_update(event.a, event.b,
							  event.c, event.d);
				break;
			case UDROID_INPUT_GESTURE_PINCH_END:
				ops->gesture_pinch_end(event.pressed);
				break;
			case UDROID_INPUT_GESTURE_HOLD_BEGIN:
				ops->gesture_hold_begin(event.code);
				break;
			case UDROID_INPUT_GESTURE_HOLD_END:
				ops->gesture_hold_end(event.pressed);
				break;
			case UDROID_INPUT_TEXT_COMMIT:
				ops->text_commit(event.text ? event.text : "");
				break;
			case UDROID_INPUT_TEXT_PREEDIT:
				ops->text_preedit(event.text ? event.text : "",
						  (int32_t) event.code);
				break;
			case UDROID_INPUT_TEXT_DELETE:
				ops->text_delete(event.code, event.code2);
				break;
			case UDROID_INPUT_TEXT_ACTION:
				ops->text_action(event.code);
				break;
			case UDROID_INPUT_CLIPBOARD_SET:
				ops->set_clipboard_content(
					event.text, event.text2, event.text3,
					event.image, event.image_len,
					event.text4, event.fallback_image,
					event.fallback_image_len, event.text5);
				break;
			case UDROID_INPUT_UPDATE_SURFACE:
				ops->update_surface(event.window, event.width,
						    event.height);
				event.window = NULL;
				break;
			case UDROID_INPUT_DRAG_BEGIN:
				if (ops->drag_begin)
					ops->drag_begin(event.text ? event.text : "",
							event.a, event.b);
				break;
			case UDROID_INPUT_DRAG_MOVE:
				if (ops->drag_move)
					ops->drag_move(event.a, event.b);
				break;
			case UDROID_INPUT_DRAG_DROP:
				if (ops->drag_drop)
					ops->drag_drop(
						event.text, event.text2,
						event.text3, event.image,
						event.image_len, event.text4,
						event.fallback_image,
						event.fallback_image_len,
						event.text5, event.a, event.b);
				break;
			case UDROID_INPUT_DRAG_CANCEL:
				if (ops->drag_cancel)
					ops->drag_cancel();
				break;
			case UDROID_INPUT_OUTPUT_CONFIG:
				if (ops->set_output_config)
					ops->set_output_config((int) event.code,
							       event.width,
							       (int) event.code2);
				break;
			}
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
	if (state->backend) {
		if (state->backend->ops && state->backend->ops->stop)
			state->backend->ops->stop(state->backend);
		uwayland_backend_destroy(state->backend);
		state->backend = NULL;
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
	const char *xdg_runtime_dir;
	ANativeWindow *window = NULL;
	struct wl_event_loop *loop;
	int ret;

	xdg_runtime_dir = getenv("XDG_RUNTIME_DIR");
	if (!xdg_runtime_dir || !xdg_runtime_dir[0]) {
		__android_log_print(ANDROID_LOG_ERROR, LOG_TAG,
				    "XDG_RUNTIME_DIR is not set");
		return false;
	}

	state->display = wl_display_create();
	if (!state->display) {
		__android_log_print(ANDROID_LOG_ERROR, LOG_TAG,
				    "wl_display_create failed");
		return false;
	}

	window = ANativeWindow_fromSurface(env, surface);
	if (!window) {
		__android_log_print(ANDROID_LOG_ERROR, LOG_TAG,
				    "ANativeWindow_fromSurface failed");
		return false;
	}

	state->backend = uwayland_backend_create(getenv("UWAYLAND_BACKEND"));
	if (!state->backend) {
		__android_log_print(ANDROID_LOG_ERROR, LOG_TAG,
				    "no compositor backend available (set UWAYLAND_BACKEND)");
		ANativeWindow_release(window);
		return false;
	}
	__android_log_print(ANDROID_LOG_INFO, LOG_TAG,
			    "using compositor backend: %s",
			    state->backend->ops->name);
	if (!state->backend->ops->start(state->backend, state->display, window,
					width, height, refresh)) {
		ANativeWindow_release(window);
		return false;
	}
	/* The backend acquired its own ANativeWindow reference. */
	ANativeWindow_release(window);
	window = NULL;

	if (wl_display_add_socket(state->display, socket_name) < 0) {
		__android_log_print(ANDROID_LOG_ERROR, LOG_TAG,
				    "wl_display_add_socket(%s) failed: %s",
				    socket_name, strerror(errno));
		return false;
	}

	if (pipe(state->stop_pipe) < 0) {
		__android_log_print(ANDROID_LOG_ERROR, LOG_TAG,
				    "stop pipe failed: %s", strerror(errno));
		return false;
	}
	if (pipe(state->input_pipe) < 0) {
		__android_log_print(ANDROID_LOG_ERROR, LOG_TAG,
				    "input pipe failed: %s", strerror(errno));
		return false;
	}
	loop = wl_display_get_event_loop(state->display);
	state->stop_source = wl_event_loop_add_fd(
		loop, state->stop_pipe[0], WL_EVENT_READABLE,
		stop_source_handler, state);
	if (!state->stop_source) {
		__android_log_print(ANDROID_LOG_ERROR, LOG_TAG,
				    "wl_event_loop_add_fd failed");
		return false;
	}
	if (fcntl(state->input_pipe[0], F_SETFL, O_NONBLOCK) < 0 ||
	    fcntl(state->input_pipe[1], F_SETFL, O_NONBLOCK) < 0) {
		__android_log_print(ANDROID_LOG_ERROR, LOG_TAG,
				    "input pipe nonblock failed: %s", strerror(errno));
		return false;
	}
	state->input_source = wl_event_loop_add_fd(
		loop, state->input_pipe[0], WL_EVENT_READABLE,
		input_source_handler, state);
	if (!state->input_source) {
		__android_log_print(ANDROID_LOG_ERROR, LOG_TAG,
				    "input wl_event_loop_add_fd failed");
		return false;
	}

	state->running = true;
	ret = pthread_create(&state->thread, NULL, compositor_thread, state);
	if (ret != 0) {
		state->running = false;
		__android_log_print(ANDROID_LOG_ERROR, LOG_TAG,
				    "pthread_create failed");
		return false;
	}
	state->thread_started = true;

	__android_log_print(ANDROID_LOG_INFO, LOG_TAG,
			    "compositor started (backend=%s): socket=%s size=%dx%d refresh=%d",
			    state->backend->ops->name, socket_name,
			    (int) width, (int) height, (int) refresh);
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
	if (state->backend) {
		if (state->backend->ops && state->backend->ops->stop)
			state->backend->ops->stop(state->backend);
		uwayland_backend_destroy(state->backend);
		state->backend = NULL;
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
	g_clipboard_callback = (*env)->GetStaticMethodID(
		env, clazz, "onGuestClipboardContent",
		"(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;[BLjava/lang/String;)V");
	g_drag_callback = (*env)->GetStaticMethodID(
		env, clazz, "onGuestDragContent",
		"(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;[BLjava/lang/String;)V");
	g_text_callback = (*env)->GetStaticMethodID(
		env, clazz, "onTextInputState",
		"(ZIIILjava/lang/String;IIIIII)V");
	g_cursor_visible_callback = (*env)->GetStaticMethodID(
		env, clazz, "onPointerCursorVisible", "(Z)V");
	g_cursor_shape_callback = (*env)->GetStaticMethodID(
		env, clazz, "onPointerCursorShape", "(I)V");
	g_text_panel_callback = (*env)->GetStaticMethodID(
		env, clazz, "onTextInputPanel", "(Z)V");
	if (!g_clipboard_callback)
		__android_log_print(ANDROID_LOG_ERROR, LOG_TAG,
				    "missing Java clipboard callback");
	if (!g_drag_callback)
		__android_log_print(ANDROID_LOG_ERROR, LOG_TAG,
				    "missing Java drag callback");
	if (!g_text_callback)
		__android_log_print(ANDROID_LOG_ERROR, LOG_TAG,
				    "missing Java text-input callback");
	if (!g_cursor_visible_callback || !g_cursor_shape_callback)
		__android_log_print(ANDROID_LOG_ERROR, LOG_TAG,
				    "missing Java cursor callback");
	if (!g_text_panel_callback)
		__android_log_print(ANDROID_LOG_ERROR, LOG_TAG,
				    "missing Java text panel callback");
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

JNIEXPORT jboolean JNICALL
Java_org_randomcoder_udroid_wayland_WaylandNativeBridge_nativeResizeSurface(
	JNIEnv *env, jclass clazz, jint width, jint height)
{
	struct udroid_input_event event = { 0 };

	(void) env;
	(void) clazz;
	event.type = UDROID_INPUT_UPDATE_SURFACE;
	event.window = NULL;
	event.width = (int) width;
	event.height = (int) height;
	return enqueue_input_event(&event) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_org_randomcoder_udroid_wayland_WaylandNativeBridge_nativeSetOutputConfig(
	JNIEnv *env, jclass clazz, jint scale, jint density_dpi,
	jint transform)
{
	struct udroid_input_event event = { 0 };

	(void) env;
	(void) clazz;
	event.type = UDROID_INPUT_OUTPUT_CONFIG;
	event.code = (uint32_t) scale;
	event.width = (int) density_dpi;
	event.code2 = (uint32_t) transform;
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
	JNIEnv *env, jclass clazz, jdouble dx, jdouble dy, jint source,
	jboolean discrete_x, jint steps_x, jboolean discrete_y, jint steps_y)
{
	struct udroid_input_event event = { 0 };

	(void) env;
	(void) clazz;
	event.type = UDROID_INPUT_POINTER_AXIS;
	event.a = dx;
	event.b = dy;
	event.source = (uint32_t) source;
	event.discrete_x = discrete_x == JNI_TRUE;
	event.discrete_y = discrete_y == JNI_TRUE;
	event.steps_x = (int32_t) steps_x;
	event.steps_y = (int32_t) steps_y;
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
Java_org_randomcoder_udroid_wayland_WaylandNativeBridge_nativeTouchDown(
	JNIEnv *env, jclass clazz, jdouble x, jdouble y, jint id)
{
	struct udroid_input_event event = { 0 };

	(void) env;
	(void) clazz;
	event.type = UDROID_INPUT_TOUCH_DOWN;
	event.a = x;
	event.b = y;
	event.code = (uint32_t) id;
	enqueue_input_event(&event);
}

JNIEXPORT void JNICALL
Java_org_randomcoder_udroid_wayland_WaylandNativeBridge_nativeTouchMotion(
	JNIEnv *env, jclass clazz, jdouble x, jdouble y, jint id)
{
	struct udroid_input_event event = { 0 };

	(void) env;
	(void) clazz;
	event.type = UDROID_INPUT_TOUCH_MOTION;
	event.a = x;
	event.b = y;
	event.code = (uint32_t) id;
	enqueue_input_event(&event);
}

JNIEXPORT void JNICALL
Java_org_randomcoder_udroid_wayland_WaylandNativeBridge_nativeTouchUp(
	JNIEnv *env, jclass clazz, jint id)
{
	struct udroid_input_event event = { 0 };

	(void) env;
	(void) clazz;
	event.type = UDROID_INPUT_TOUCH_UP;
	event.code = (uint32_t) id;
	enqueue_input_event(&event);
}

JNIEXPORT void JNICALL
Java_org_randomcoder_udroid_wayland_WaylandNativeBridge_nativeTouchFrame(
	JNIEnv *env, jclass clazz)
{
	struct udroid_input_event event = { 0 };

	(void) env;
	(void) clazz;
	event.type = UDROID_INPUT_TOUCH_FRAME;
	enqueue_input_event(&event);
}

JNIEXPORT void JNICALL
Java_org_randomcoder_udroid_wayland_WaylandNativeBridge_nativeTouchCancel(
	JNIEnv *env, jclass clazz)
{
	struct udroid_input_event event = { 0 };

	(void) env;
	(void) clazz;
	event.type = UDROID_INPUT_TOUCH_CANCEL;
	enqueue_input_event(&event);
}

JNIEXPORT void JNICALL
Java_org_randomcoder_udroid_wayland_WaylandNativeBridge_nativeGestureSwipeBegin(
	JNIEnv *env, jclass clazz, jint fingers)
{
	struct udroid_input_event event = { 0 };

	(void) env;
	(void) clazz;
	event.type = UDROID_INPUT_GESTURE_SWIPE_BEGIN;
	event.code = fingers > 0 ? (uint32_t) fingers : 0;
	enqueue_input_event(&event);
}

JNIEXPORT void JNICALL
Java_org_randomcoder_udroid_wayland_WaylandNativeBridge_nativeGestureSwipeUpdate(
	JNIEnv *env, jclass clazz, jdouble dx, jdouble dy)
{
	struct udroid_input_event event = { 0 };

	(void) env;
	(void) clazz;
	event.type = UDROID_INPUT_GESTURE_SWIPE_UPDATE;
	event.a = dx;
	event.b = dy;
	enqueue_input_event(&event);
}

JNIEXPORT void JNICALL
Java_org_randomcoder_udroid_wayland_WaylandNativeBridge_nativeGestureSwipeEnd(
	JNIEnv *env, jclass clazz, jboolean cancelled)
{
	struct udroid_input_event event = { 0 };

	(void) env;
	(void) clazz;
	event.type = UDROID_INPUT_GESTURE_SWIPE_END;
	event.pressed = cancelled == JNI_TRUE;
	enqueue_input_event(&event);
}

JNIEXPORT void JNICALL
Java_org_randomcoder_udroid_wayland_WaylandNativeBridge_nativeGesturePinchBegin(
	JNIEnv *env, jclass clazz, jint fingers)
{
	struct udroid_input_event event = { 0 };

	(void) env;
	(void) clazz;
	event.type = UDROID_INPUT_GESTURE_PINCH_BEGIN;
	event.code = fingers > 0 ? (uint32_t) fingers : 0;
	enqueue_input_event(&event);
}

JNIEXPORT void JNICALL
Java_org_randomcoder_udroid_wayland_WaylandNativeBridge_nativeGesturePinchUpdate(
	JNIEnv *env, jclass clazz, jdouble dx, jdouble dy, jdouble scale,
	jdouble rotation)
{
	struct udroid_input_event event = { 0 };

	(void) env;
	(void) clazz;
	event.type = UDROID_INPUT_GESTURE_PINCH_UPDATE;
	event.a = dx;
	event.b = dy;
	event.c = scale;
	event.d = rotation;
	enqueue_input_event(&event);
}

JNIEXPORT void JNICALL
Java_org_randomcoder_udroid_wayland_WaylandNativeBridge_nativeGesturePinchEnd(
	JNIEnv *env, jclass clazz, jboolean cancelled)
{
	struct udroid_input_event event = { 0 };

	(void) env;
	(void) clazz;
	event.type = UDROID_INPUT_GESTURE_PINCH_END;
	event.pressed = cancelled == JNI_TRUE;
	enqueue_input_event(&event);
}

JNIEXPORT void JNICALL
Java_org_randomcoder_udroid_wayland_WaylandNativeBridge_nativeGestureHoldBegin(
	JNIEnv *env, jclass clazz, jint fingers)
{
	struct udroid_input_event event = { 0 };

	(void) env;
	(void) clazz;
	event.type = UDROID_INPUT_GESTURE_HOLD_BEGIN;
	event.code = fingers > 0 ? (uint32_t) fingers : 0;
	enqueue_input_event(&event);
}

JNIEXPORT void JNICALL
Java_org_randomcoder_udroid_wayland_WaylandNativeBridge_nativeGestureHoldEnd(
	JNIEnv *env, jclass clazz, jboolean cancelled)
{
	struct udroid_input_event event = { 0 };

	(void) env;
	(void) clazz;
	event.type = UDROID_INPUT_GESTURE_HOLD_END;
	event.pressed = cancelled == JNI_TRUE;
	enqueue_input_event(&event);
}

JNIEXPORT void JNICALL
Java_org_randomcoder_udroid_wayland_WaylandNativeBridge_nativeSetClipboardContent(
	JNIEnv *env, jclass clazz, jstring plain, jstring html,
	jstring uri_list, jstring image_path, jstring image_mime,
	jstring fallback_image_path, jstring fallback_image_mime)
{
	struct udroid_input_event event = { 0 };
	char *path;

	(void) clazz;
	event.type = UDROID_INPUT_CLIPBOARD_SET;
	event.text = jstring_to_utf8_opt(env, plain);
	event.text2 = jstring_to_utf8_opt(env, html);
	event.text3 = jstring_to_utf8_opt(env, uri_list);
	event.text4 = jstring_to_utf8_opt(env, image_mime);
	event.text5 = jstring_to_utf8_opt(env, fallback_image_mime);
	path = jstring_to_utf8_opt(env, image_path);
	if (path) {
		event.image = read_file_bytes(path, &event.image_len);
		free(path);
	}
	path = jstring_to_utf8_opt(env, fallback_image_path);
	if (path) {
		event.fallback_image =
			read_file_bytes(path, &event.fallback_image_len);
		free(path);
	}
	enqueue_input_event(&event);
}

JNIEXPORT void JNICALL
Java_org_randomcoder_udroid_wayland_WaylandNativeBridge_nativeDragBegin(
	JNIEnv *env, jclass clazz, jstring mime_types, jdouble x, jdouble y)
{
	struct udroid_input_event event = { 0 };

	(void) clazz;
	event.type = UDROID_INPUT_DRAG_BEGIN;
	event.text = jstring_to_utf8_opt(env, mime_types);
	event.a = x;
	event.b = y;
	enqueue_input_event(&event);
}

JNIEXPORT void JNICALL
Java_org_randomcoder_udroid_wayland_WaylandNativeBridge_nativeDragMove(
	JNIEnv *env, jclass clazz, jdouble x, jdouble y)
{
	struct udroid_input_event event = { 0 };

	(void) env;
	(void) clazz;
	event.type = UDROID_INPUT_DRAG_MOVE;
	event.a = x;
	event.b = y;
	enqueue_input_event(&event);
}

JNIEXPORT void JNICALL
Java_org_randomcoder_udroid_wayland_WaylandNativeBridge_nativeDragDrop(
	JNIEnv *env, jclass clazz, jdouble x, jdouble y, jstring plain,
	jstring html, jstring uri_list, jstring image_path, jstring image_mime,
	jstring fallback_image_path, jstring fallback_image_mime)
{
	struct udroid_input_event event = { 0 };
	char *path;

	(void) clazz;
	event.type = UDROID_INPUT_DRAG_DROP;
	event.a = x;
	event.b = y;
	event.text = jstring_to_utf8_opt(env, plain);
	event.text2 = jstring_to_utf8_opt(env, html);
	event.text3 = jstring_to_utf8_opt(env, uri_list);
	event.text4 = jstring_to_utf8_opt(env, image_mime);
	event.text5 = jstring_to_utf8_opt(env, fallback_image_mime);
	path = jstring_to_utf8_opt(env, image_path);
	if (path) {
		event.image = read_file_bytes(path, &event.image_len);
		free(path);
	}
	path = jstring_to_utf8_opt(env, fallback_image_path);
	if (path) {
		event.fallback_image =
			read_file_bytes(path, &event.fallback_image_len);
		free(path);
	}
	enqueue_input_event(&event);
}

JNIEXPORT void JNICALL
Java_org_randomcoder_udroid_wayland_WaylandNativeBridge_nativeDragCancel(
	JNIEnv *env, jclass clazz)
{
	struct udroid_input_event event = { 0 };

	(void) env;
	(void) clazz;
	event.type = UDROID_INPUT_DRAG_CANCEL;
	enqueue_input_event(&event);
}


JNIEXPORT void JNICALL
Java_org_randomcoder_udroid_wayland_WaylandNativeBridge_nativeTextInputCommit(
	JNIEnv *env, jclass clazz, jstring text)
{
	struct udroid_input_event event = { 0 };

	(void) clazz;
	event.type = UDROID_INPUT_TEXT_COMMIT;
	event.text = jstring_to_utf8(env, text);
	if (!event.text)
		return;
	enqueue_input_event(&event);
}

JNIEXPORT void JNICALL
Java_org_randomcoder_udroid_wayland_WaylandNativeBridge_nativeTextInputPreedit(
	JNIEnv *env, jclass clazz, jstring text, jint cursor_bytes)
{
	struct udroid_input_event event = { 0 };

	(void) clazz;
	event.type = UDROID_INPUT_TEXT_PREEDIT;
	event.text = jstring_to_utf8(env, text);
	if (!event.text)
		return;
	event.code = cursor_bytes > 0 ? (uint32_t) cursor_bytes : 0;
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
