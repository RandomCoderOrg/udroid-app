/* SPDX-License-Identifier: MIT */

#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES2/gl2.h>
#include <GLES2/gl2ext.h>
#include <android/hardware_buffer.h>
#include <android/log.h>
#include <android/native_window.h>
#include <android/native_window_jni.h>
#include <dlfcn.h>
#include <fcntl.h>
#include <jni.h>
#include <poll.h>
#include <unistd.h>

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <string>

namespace {

constexpr char kLogTag[] = "uDroid-ZeroCopy";
constexpr int kDefaultSurfaceWidth = 1;
constexpr int kDefaultSurfaceHeight = 1;

const char kVertexShader[] = R"(
attribute vec2 aPosition;
varying vec2 vUv;
void main() {
    vUv = aPosition * 0.5 + 0.5;
    gl_Position = vec4(aPosition, 0.0, 1.0);
}
)";

const char kPatternShader[] = R"(
precision mediump float;
varying vec2 vUv;
uniform float uTime;
void main() {
    vec2 p = vec2(vUv.x, 1.0 - vUv.y);
    vec3 cellA = vec3(0.045, 0.075, 0.110);
    vec3 cellB = vec3(0.105, 0.155, 0.210);
    float checker = mod(floor(p.x * 8.0) + floor(p.y * 16.0), 2.0);
    vec3 color = mix(cellA, cellB, checker);
    if (p.x < 0.16 && p.y < 0.16) {
        color = vec3(1.0, 0.0, 0.0);
    } else if (p.x > 0.84 && p.y < 0.16) {
        color = vec3(0.0, 1.0, 0.0);
    } else if (p.x < 0.16 && p.y > 0.84) {
        color = vec3(0.0, 0.0, 1.0);
    } else if (p.x > 0.84 && p.y > 0.84) {
        color = vec3(1.0, 1.0, 0.0);
    } else if (abs(p.x - 0.5) < 0.055 && abs(p.y - 0.5) < 0.055) {
        color = vec3(1.0, 0.0, 1.0);
    }
    float bar = fract(uTime * 0.15);
    if (abs(p.x - bar) < 0.012 && p.y > 0.22 && p.y < 0.78) {
        color = vec3(1.0, 1.0, 1.0);
    }
    gl_FragColor = vec4(color, 1.0);
}
)";

const char kPresentShader[] = R"(
precision mediump float;
varying vec2 vUv;
uniform sampler2D uFrame;
uniform int uTransform;
void main() {
    vec2 d = vec2(vUv.x, 1.0 - vUv.y);
    vec2 s;
    if (uTransform == 1) {
        s = vec2(d.y, 1.0 - d.x);
    } else if (uTransform == 2) {
        s = vec2(1.0 - d.x, 1.0 - d.y);
    } else if (uTransform == 3) {
        s = vec2(1.0 - d.y, d.x);
    } else {
        s = d;
    }
    gl_FragColor = texture2D(uFrame, vec2(s.x, 1.0 - s.y));
}
)";

constexpr GLfloat kFullscreenQuad[] = {
        -1.0f, -1.0f,
         1.0f, -1.0f,
        -1.0f,  1.0f,
         1.0f,  1.0f,
};

float normalizeScale(float value) {
    if (!std::isfinite(value) || value < 1.0f) return 1.0f;
    return std::min(value, 4.0f);
}

int normalizeTransform(int value) {
    return value >= 0 && value <= 3 ? value : 0;
}

int floorDivToInt(int pixels, float scale) {
    const double exact = static_cast<double>(pixels) / static_cast<double>(scale);
    const int result = static_cast<int>(std::floor(exact));
    return std::max(result, 1);
}

class ZeroCopyProbe {
public:
    ZeroCopyProbe(float scale, int transform)
        : scale_(normalizeScale(scale)), transform_(normalizeTransform(transform)) {}

    ~ZeroCopyProbe() { shutdown(); }

    bool initialize() {
        if (initialized_) return true;
        display_ = eglGetDisplay(EGL_DEFAULT_DISPLAY);
        if (display_ == EGL_NO_DISPLAY || !eglInitialize(display_, nullptr, nullptr)) {
            setStatus("EGL display initialization failed");
            return false;
        }

        const EGLint config_attributes[] = {
                EGL_SURFACE_TYPE, EGL_WINDOW_BIT | EGL_PBUFFER_BIT,
                EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT,
                EGL_RED_SIZE, 8,
                EGL_GREEN_SIZE, 8,
                EGL_BLUE_SIZE, 8,
                EGL_ALPHA_SIZE, 8,
                EGL_NONE,
        };
        EGLint config_count = 0;
        if (!eglChooseConfig(display_, config_attributes, &config_, 1, &config_count) ||
            config_count != 1) {
            setStatus("no compatible EGL window configuration");
            return false;
        }

        const EGLint context_attributes[] = {
                EGL_CONTEXT_CLIENT_VERSION, 2,
                EGL_NONE,
        };
        context_ = eglCreateContext(display_, config_, EGL_NO_CONTEXT, context_attributes);
        const EGLint pbuffer_attributes[] = {
                EGL_WIDTH, kDefaultSurfaceWidth,
                EGL_HEIGHT, kDefaultSurfaceHeight,
                EGL_NONE,
        };
        pbuffer_ = eglCreatePbufferSurface(display_, config_, pbuffer_attributes);
        if (context_ == EGL_NO_CONTEXT || pbuffer_ == EGL_NO_SURFACE ||
            !makeCurrent(pbuffer_)) {
            setStatus("probe EGL context initialization failed");
            return false;
        }

        const char *egl_extensions = eglQueryString(display_, EGL_EXTENSIONS);
        const char *gl_extensions =
                reinterpret_cast<const char *>(glGetString(GL_EXTENSIONS));
        const char *vendor = eglQueryString(display_, EGL_VENDOR);
        const char *version = eglQueryString(display_, EGL_VERSION);
        const char *renderer = reinterpret_cast<const char *>(glGetString(GL_RENDERER));
        egl_extensions_ = egl_extensions == nullptr ? "" : egl_extensions;
        egl_vendor_ = vendor == nullptr ? "unknown" : vendor;
        egl_version_ = version == nullptr ? "unknown" : version;
        renderer_ = renderer == nullptr ? "unknown" : renderer;

        egl_create_image_ = reinterpret_cast<PFNEGLCREATEIMAGEKHRPROC>(
                eglGetProcAddress("eglCreateImageKHR"));
        egl_destroy_image_ = reinterpret_cast<PFNEGLDESTROYIMAGEKHRPROC>(
                eglGetProcAddress("eglDestroyImageKHR"));
        egl_get_native_client_buffer_ =
                reinterpret_cast<PFNEGLGETNATIVECLIENTBUFFERANDROIDPROC>(
                        eglGetProcAddress("eglGetNativeClientBufferANDROID"));
        gl_egl_image_target_texture_ =
                reinterpret_cast<PFNGLEGLIMAGETARGETTEXTURE2DOESPROC>(
                        eglGetProcAddress("glEGLImageTargetTexture2DOES"));
        egl_create_sync_ = reinterpret_cast<PFNEGLCREATESYNCKHRPROC>(
                eglGetProcAddress("eglCreateSyncKHR"));
        egl_destroy_sync_ = reinterpret_cast<PFNEGLDESTROYSYNCKHRPROC>(
                eglGetProcAddress("eglDestroySyncKHR"));
        egl_dup_native_fence_fd_ =
                reinterpret_cast<PFNEGLDUPNATIVEFENCEFDANDROIDPROC>(
                        eglGetProcAddress("eglDupNativeFenceFDANDROID"));
        egl_wait_sync_ = reinterpret_cast<PFNEGLWAITSYNCKHRPROC>(
                eglGetProcAddress("eglWaitSyncKHR"));

        has_ahb_image_ext_ =
                egl_extensions_.find("EGL_ANDROID_image_native_buffer") != std::string::npos;
        has_native_fence_ext_ =
                egl_extensions_.find("EGL_ANDROID_native_fence_sync") != std::string::npos;
        has_wait_sync_ext_ =
                egl_extensions_.find("EGL_KHR_wait_sync") != std::string::npos;
        has_egl_image_gl_ext_ =
                gl_extensions != nullptr &&
                std::string(gl_extensions).find("GL_OES_EGL_image") != std::string::npos;

        const bool functions_ready =
                egl_create_image_ != nullptr && egl_destroy_image_ != nullptr &&
                egl_get_native_client_buffer_ != nullptr &&
                gl_egl_image_target_texture_ != nullptr &&
                egl_create_sync_ != nullptr && egl_destroy_sync_ != nullptr &&
                egl_dup_native_fence_fd_ != nullptr && egl_wait_sync_ != nullptr;
        if (!functions_ready || !has_ahb_image_ext_ || !has_native_fence_ext_ ||
            !has_wait_sync_ext_ || !has_egl_image_gl_ext_) {
            setStatus("required AHardwareBuffer/native-fence EGL extension missing");
            __android_log_print(ANDROID_LOG_ERROR, kLogTag,
                                "capability failure: ahbImage=%d nativeFence=%d "
                                "waitSync=%d glOesEglImage=%d functions=%d",
                                has_ahb_image_ext_, has_native_fence_ext_,
                                has_wait_sync_ext_, has_egl_image_gl_ext_,
                                functions_ready);
            return false;
        }

        pattern_program_ = createProgram(kVertexShader, kPatternShader);
        present_program_ = createProgram(kVertexShader, kPresentShader);
        if (pattern_program_ == 0 || present_program_ == 0) {
            setStatus("probe shader compilation failed");
            return false;
        }
        initialized_ = true;
        setStatus("EGL ready; waiting for Android Surface");
        __android_log_print(ANDROID_LOG_INFO, kLogTag,
                            "capabilities: ahbImage=%d nativeFence=%d waitSync=%d "
                            "glOesEglImage=%d renderer=%s egl=%s/%s",
                            has_ahb_image_ext_, has_native_fence_ext_,
                            has_wait_sync_ext_, has_egl_image_gl_ext_,
                            renderer_.c_str(), egl_vendor_.c_str(),
                            egl_version_.c_str());
        return true;
    }

    void setSurface(ANativeWindow *window) {
        if (window == window_) return;
        if (!initialized_) {
            if (window != nullptr) ANativeWindow_release(window);
            return;
        }
        destroyWindowResources();
        if (window == nullptr) return;
        window_ = window;
        surface_width_ = ANativeWindow_getWidth(window_);
        surface_height_ = ANativeWindow_getHeight(window_);
        if (surface_width_ <= 0 || surface_height_ <= 0) {
            setStatus("Android Surface has invalid geometry");
            return;
        }
        if (!makeCurrent(pbuffer_)) {
            setStatus("failed to restore probe context");
            return;
        }
        window_surface_ = eglCreateWindowSurface(display_, config_, window_, nullptr);
        if (window_surface_ == EGL_NO_SURFACE) {
            setStatus("Android window EGL surface creation failed");
            return;
        }
        if (!makeCurrent(window_surface_)) {
            setStatus("Android window EGL context activation failed");
            return;
        }
        eglSwapInterval(display_, 1);
        if (!configureResource()) {
            return;
        }
        setStatus("surface attached; waiting for frames");
    }

    void surfaceResized() {
        if (!initialized_ || window_ == nullptr) return;
        const int width = ANativeWindow_getWidth(window_);
        const int height = ANativeWindow_getHeight(window_);
        if (width <= 0 || height <= 0 || (width == surface_width_ && height == surface_height_)) {
            return;
        }
        surface_width_ = width;
        surface_height_ = height;
        if (!makeCurrent(pbuffer_)) {
            setStatus("failed to switch context during resize");
            return;
        }
        configureResource();
    }

    void configure(float scale, int transform) {
        const float normalized_scale = normalizeScale(scale);
        const int normalized_transform = normalizeTransform(transform);
        if (normalized_scale == scale_ && normalized_transform == transform_) return;
        scale_ = normalized_scale;
        transform_ = normalized_transform;
        if (!initialized_ || window_ == nullptr) return;
        if (!makeCurrent(pbuffer_)) {
            setStatus("failed to switch context during configuration");
            return;
        }
        configureResource();
    }

    bool drawFrame(int64_t frame_time_nanos) {
        if (!initialized_ || window_ == nullptr || window_surface_ == EGL_NO_SURFACE ||
            source_buffer_ == nullptr || source_fbo_ == 0) {
            return false;
        }
        if (first_frame_time_nanos_ == 0) first_frame_time_nanos_ = frame_time_nanos;
        const float elapsed_seconds = static_cast<float>(
                frame_time_nanos - first_frame_time_nanos_) / 1000000000.0f;

        if (!makeCurrent(pbuffer_)) {
            setStatus("producer context switch failed");
            return false;
        }
        if (release_fence_fd_ >= 0) {
            const int fence = release_fence_fd_;
            release_fence_fd_ = -1;
            if (!waitNativeFence(fence)) {
                ++fence_wait_failures_;
                setStatus("producer failed to wait for previous release fence");
                return false;
            }
            ++release_fence_waits_;
        }
        glBindFramebuffer(GL_FRAMEBUFFER, source_fbo_);
        glViewport(0, 0, source_width_, source_height_);
        glDisable(GL_BLEND);
        glDisable(GL_DEPTH_TEST);
        glUseProgram(pattern_program_);
        glUniform1f(glGetUniformLocation(pattern_program_, "uTime"), elapsed_seconds);
        drawQuad();
        if (!checkGl("producer draw")) return false;

        const int acquire_fence_fd = exportNativeFence();
        if (acquire_fence_fd < 0) {
            ++fence_export_failures_;
            setStatus("producer failed to export acquire fence");
            return false;
        }
        ++acquire_fences_exported_;

        if (!makeCurrent(window_surface_)) {
            close(acquire_fence_fd);
            setStatus("presenter context switch failed");
            return false;
        }
        if (!waitNativeFence(acquire_fence_fd)) {
            ++fence_wait_failures_;
            setStatus("consumer failed to wait for acquire fence");
            return false;
        }
        ++acquire_fence_waits_;
        glBindFramebuffer(GL_FRAMEBUFFER, 0);
        glViewport(0, 0, surface_width_, surface_height_);
        glDisable(GL_BLEND);
        glDisable(GL_DEPTH_TEST);
        glClearColor(0.0f, 0.0f, 0.0f, 1.0f);
        glClear(GL_COLOR_BUFFER_BIT);
        glUseProgram(present_program_);
        glActiveTexture(GL_TEXTURE0);
        glBindTexture(GL_TEXTURE_2D, source_texture_);
        glUniform1i(glGetUniformLocation(present_program_, "uFrame"), 0);
        glUniform1i(glGetUniformLocation(present_program_, "uTransform"), transform_);
        drawQuad();
        if (!checkGl("presenter draw")) return false;

        const int release_fence_fd = exportNativeFence();
        if (release_fence_fd < 0) {
            ++fence_export_failures_;
            setStatus("presenter failed to export release fence");
            return false;
        }
        release_fence_fd_ = release_fence_fd;
        ++release_fences_exported_;

        if (eglSwapBuffers(display_, window_surface_) != EGL_TRUE) {
            ++swap_failures_;
            setStatus("eglSwapBuffers failed");
            return false;
        }
        ++swaps_succeeded_;
        ++frames_presented_;
        if (frames_presented_ == 1 || frames_presented_ % 60 == 0) {
            __android_log_print(
                    ANDROID_LOG_INFO, kLogTag,
                    "frame=%llu output=%dx%d source=%dx%d logical=%dx%d "
                    "scale=%.3f transform=%d stride=%u zeroCopy=true "
                    "cpuCopyBytes=%llu anativeWindowLocks=%llu "
                    "glTexSubImage2DCalls=%llu dmaBufSyncCalls=%llu "
                    "ahbLockCalls=%llu acquireFences=%llu releaseFences=%llu",
                    static_cast<unsigned long long>(frames_presented_),
                    surface_width_, surface_height_, source_width_, source_height_,
                    logical_width_, logical_height_, static_cast<double>(scale_),
                    transform_, source_stride_,
                    static_cast<unsigned long long>(cpu_copy_bytes_),
                    static_cast<unsigned long long>(anative_window_locks_),
                    static_cast<unsigned long long>(gl_tex_sub_image_calls_),
                    static_cast<unsigned long long>(dma_buf_sync_calls_),
                    static_cast<unsigned long long>(ahb_lock_calls_),
                    static_cast<unsigned long long>(acquire_fences_exported_),
                    static_cast<unsigned long long>(release_fences_exported_));
        }
        return true;
    }

    std::string stats() const {
        char text[1400];
        std::snprintf(
                text, sizeof(text),
                "uDroid zero-copy presenter probe\n"
                "route: AHardwareBuffer -> EGLImage -> GLES -> EGLSurface\n"
                "zeroCopy: %s  cpuCopyBytes: %llu\n"
                "nativeWindowLocks: %llu  texSubImage2D: %llu\n"
                "dmaBufSync: %llu  ahbLock: %llu\n"
                "extensions: ahbImage=%d nativeFence=%d waitSync=%d glEglImage=%d\n"
                "surface: %dx%d  source: %dx%d  logical: %dx%d\n"
                "scale: %.3f  transform: %d  stride: %u\n"
                "GPU: %s\n"
                "EGL: %s / %s\n"
                "frames: %llu  swaps: %llu  swap failures: %llu\n"
                "fences: acquire=%llu release=%llu waits=%llu failures=%llu\n"
                "status: %s",
                zeroCopyPath() ? "true" : "false",
                static_cast<unsigned long long>(cpu_copy_bytes_),
                static_cast<unsigned long long>(anative_window_locks_),
                static_cast<unsigned long long>(gl_tex_sub_image_calls_),
                static_cast<unsigned long long>(dma_buf_sync_calls_),
                static_cast<unsigned long long>(ahb_lock_calls_),
                has_ahb_image_ext_ ? 1 : 0, has_native_fence_ext_ ? 1 : 0,
                has_wait_sync_ext_ ? 1 : 0, has_egl_image_gl_ext_ ? 1 : 0,
                surface_width_, surface_height_, source_width_, source_height_,
                logical_width_, logical_height_, static_cast<double>(scale_),
                transform_, source_stride_, renderer_.c_str(), egl_vendor_.c_str(),
                egl_version_.c_str(),
                static_cast<unsigned long long>(frames_presented_),
                static_cast<unsigned long long>(swaps_succeeded_),
                static_cast<unsigned long long>(swap_failures_),
                static_cast<unsigned long long>(acquire_fences_exported_),
                static_cast<unsigned long long>(release_fences_exported_),
                static_cast<unsigned long long>(acquire_fence_waits_ +
                                                release_fence_waits_),
                static_cast<unsigned long long>(fence_wait_failures_ +
                                                fence_export_failures_),
                status_.c_str());
        return text;
    }

    void shutdown() {
        if (display_ == EGL_NO_DISPLAY) return;
        destroyWindowResources();
        if (makeCurrent(pbuffer_)) {
            if (pattern_program_ != 0) {
                glDeleteProgram(pattern_program_);
                pattern_program_ = 0;
            }
            if (present_program_ != 0) {
                glDeleteProgram(present_program_);
                present_program_ = 0;
            }
        }
        eglMakeCurrent(display_, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
        if (pbuffer_ != EGL_NO_SURFACE) {
            eglDestroySurface(display_, pbuffer_);
            pbuffer_ = EGL_NO_SURFACE;
        }
        if (context_ != EGL_NO_CONTEXT) {
            eglDestroyContext(display_, context_);
            context_ = EGL_NO_CONTEXT;
        }
        eglTerminate(display_);
        display_ = EGL_NO_DISPLAY;
        initialized_ = false;
    }

private:
    bool makeCurrent(EGLSurface surface) {
        return eglMakeCurrent(display_, surface, surface, context_) == EGL_TRUE;
    }

    bool zeroCopyPath() const {
        return source_buffer_ != nullptr && source_image_ != EGL_NO_IMAGE_KHR &&
               cpu_copy_bytes_ == 0 && anative_window_locks_ == 0 &&
               gl_tex_sub_image_calls_ == 0 && dma_buf_sync_calls_ == 0 &&
               ahb_lock_calls_ == 0;
    }

    void setStatus(const char *message) { status_ = message; }

    GLuint compileShader(GLenum type, const char *source) {
        GLuint shader = glCreateShader(type);
        glShaderSource(shader, 1, &source, nullptr);
        glCompileShader(shader);
        GLint compiled = GL_FALSE;
        glGetShaderiv(shader, GL_COMPILE_STATUS, &compiled);
        if (compiled != GL_TRUE) {
            char log[512] = {};
            glGetShaderInfoLog(shader, sizeof(log), nullptr, log);
            __android_log_print(ANDROID_LOG_ERROR, kLogTag,
                                "shader compile failed: %s", log);
            glDeleteShader(shader);
            return 0;
        }
        return shader;
    }

    GLuint createProgram(const char *vertex_source, const char *fragment_source) {
        GLuint vertex = compileShader(GL_VERTEX_SHADER, vertex_source);
        GLuint fragment = compileShader(GL_FRAGMENT_SHADER, fragment_source);
        if (vertex == 0 || fragment == 0) {
            if (vertex != 0) glDeleteShader(vertex);
            if (fragment != 0) glDeleteShader(fragment);
            return 0;
        }
        GLuint program = glCreateProgram();
        glAttachShader(program, vertex);
        glAttachShader(program, fragment);
        glBindAttribLocation(program, 0, "aPosition");
        glLinkProgram(program);
        glDeleteShader(vertex);
        glDeleteShader(fragment);
        GLint linked = GL_FALSE;
        glGetProgramiv(program, GL_LINK_STATUS, &linked);
        if (linked != GL_TRUE) {
            char log[512] = {};
            glGetProgramInfoLog(program, sizeof(log), nullptr, log);
            __android_log_print(ANDROID_LOG_ERROR, kLogTag,
                                "program link failed: %s", log);
            glDeleteProgram(program);
            return 0;
        }
        return program;
    }

    void drawQuad() const {
        glVertexAttribPointer(0, 2, GL_FLOAT, GL_FALSE, 0, kFullscreenQuad);
        glEnableVertexAttribArray(0);
        glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
    }

    bool checkGl(const char *stage) {
        const GLenum error = glGetError();
        if (error == GL_NO_ERROR) return true;
        char message[128];
        std::snprintf(message, sizeof(message), "%s GL error 0x%x", stage, error);
        setStatus(message);
        __android_log_print(ANDROID_LOG_ERROR, kLogTag, "%s", message);
        return false;
    }

    int exportNativeFence() {
        if (egl_create_sync_ == nullptr || egl_dup_native_fence_fd_ == nullptr ||
            egl_destroy_sync_ == nullptr) {
            return -1;
        }
        const EGLint attributes[] = {
                EGL_SYNC_NATIVE_FENCE_FD_ANDROID,
                EGL_NO_NATIVE_FENCE_FD_ANDROID,
                EGL_NONE,
        };
        EGLSyncKHR sync = egl_create_sync_(display_, EGL_SYNC_NATIVE_FENCE_ANDROID,
                                           attributes);
        if (sync == EGL_NO_SYNC_KHR) return -1;
        glFlush();
        const int fence_fd = egl_dup_native_fence_fd_(display_, sync);
        egl_destroy_sync_(display_, sync);
        return fence_fd;
    }

    bool waitNativeFence(int fence_fd) {
        if (fence_fd < 0 || egl_create_sync_ == nullptr || egl_wait_sync_ == nullptr) {
            if (fence_fd >= 0) close(fence_fd);
            return false;
        }
        const EGLint attributes[] = {
                EGL_SYNC_NATIVE_FENCE_FD_ANDROID,
                fence_fd,
                EGL_NONE,
        };
        EGLSyncKHR sync = egl_create_sync_(display_, EGL_SYNC_NATIVE_FENCE_ANDROID,
                                           attributes);
        if (sync == EGL_NO_SYNC_KHR) {
            close(fence_fd);
            return false;
        }
        const bool waited = egl_wait_sync_(display_, sync, 0) == EGL_TRUE;
        egl_destroy_sync_(display_, sync);
        return waited;
    }

    void destroyResource() {
        if (!makeCurrent(pbuffer_)) return;
        if (source_fbo_ != 0) {
            glDeleteFramebuffers(1, &source_fbo_);
            source_fbo_ = 0;
        }
        if (source_texture_ != 0) {
            glDeleteTextures(1, &source_texture_);
            source_texture_ = 0;
        }
        if (source_image_ != EGL_NO_IMAGE_KHR && egl_destroy_image_ != nullptr) {
            egl_destroy_image_(display_, source_image_);
            source_image_ = EGL_NO_IMAGE_KHR;
        }
        if (source_buffer_ != nullptr) {
            AHardwareBuffer_release(source_buffer_);
            source_buffer_ = nullptr;
        }
        source_width_ = 0;
        source_height_ = 0;
        logical_width_ = 0;
        logical_height_ = 0;
        source_stride_ = 0;
        if (release_fence_fd_ >= 0) {
            waitNativeFence(release_fence_fd_);
            release_fence_fd_ = -1;
        }
    }

    void destroyWindowResources() {
        if (display_ != EGL_NO_DISPLAY) {
            if (!makeCurrent(pbuffer_)) {
                eglMakeCurrent(display_, EGL_NO_SURFACE, EGL_NO_SURFACE, context_);
            }
        }
        destroyResource();
        if (display_ != EGL_NO_DISPLAY) {
            eglMakeCurrent(display_, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
            if (window_surface_ != EGL_NO_SURFACE) {
                eglDestroySurface(display_, window_surface_);
                window_surface_ = EGL_NO_SURFACE;
            }
            if (pbuffer_ != EGL_NO_SURFACE && context_ != EGL_NO_CONTEXT) {
                makeCurrent(pbuffer_);
            }
        }
        if (window_ != nullptr) {
            ANativeWindow_release(window_);
            window_ = nullptr;
        }
        surface_width_ = 0;
        surface_height_ = 0;
    }

    bool configureResource() {
        if (surface_width_ <= 0 || surface_height_ <= 0) return false;
        destroyResource();
        const bool transposed = transform_ == 1 || transform_ == 3;
        source_width_ = transposed ? surface_height_ : surface_width_;
        source_height_ = transposed ? surface_width_ : surface_height_;
        logical_width_ = floorDivToInt(source_width_, scale_);
        logical_height_ = floorDivToInt(source_height_, scale_);

        AHardwareBuffer_Desc description = {};
        description.width = static_cast<uint32_t>(source_width_);
        description.height = static_cast<uint32_t>(source_height_);
        description.layers = 1;
        description.format = AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM;
        description.usage = AHARDWAREBUFFER_USAGE_GPU_COLOR_OUTPUT |
                            AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE;
        if (AHardwareBuffer_allocate(&description, &source_buffer_) != 0 ||
            source_buffer_ == nullptr) {
            setStatus("AHardwareBuffer allocation failed");
            return false;
        }
        AHardwareBuffer_Desc actual = {};
        AHardwareBuffer_describe(source_buffer_, &actual);
        source_stride_ = actual.stride;

        EGLClientBuffer client_buffer =
                egl_get_native_client_buffer_(source_buffer_);
        if (client_buffer == nullptr) {
            setStatus("eglGetNativeClientBufferANDROID failed");
            destroyResource();
            return false;
        }
        const EGLint image_attributes[] = {
                EGL_IMAGE_PRESERVED_KHR, EGL_TRUE,
                EGL_NONE,
        };
        source_image_ = egl_create_image_(display_, EGL_NO_CONTEXT,
                                          EGL_NATIVE_BUFFER_ANDROID,
                                          client_buffer, image_attributes);
        if (source_image_ == EGL_NO_IMAGE_KHR) {
            setStatus("AHardwareBuffer EGLImage import failed");
            destroyResource();
            return false;
        }

        if (!makeCurrent(pbuffer_)) {
            setStatus("failed to activate context for resource setup");
            destroyResource();
            return false;
        }
        glGenTextures(1, &source_texture_);
        glBindTexture(GL_TEXTURE_2D, source_texture_);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
        gl_egl_image_target_texture_(GL_TEXTURE_2D, source_image_);
        if (!checkGl("AHB EGLImage texture binding")) {
            destroyResource();
            return false;
        }

        glGenFramebuffers(1, &source_fbo_);
        glBindFramebuffer(GL_FRAMEBUFFER, source_fbo_);
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0,
                               GL_TEXTURE_2D, source_texture_, 0);
        if (glCheckFramebufferStatus(GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE) {
            setStatus("AHardwareBuffer framebuffer is incomplete");
            destroyResource();
            return false;
        }
        glBindFramebuffer(GL_FRAMEBUFFER, 0);

        setStatus("zero-copy AHB texture ready");
        __android_log_print(
                ANDROID_LOG_INFO, kLogTag,
                "configured output=%dx%d source=%dx%d logical=%dx%d "
                "scale=%.3f transform=%d stride=%u usage=0x%llx format=%u",
                surface_width_, surface_height_, source_width_, source_height_,
                logical_width_, logical_height_, static_cast<double>(scale_),
                transform_, source_stride_,
                static_cast<unsigned long long>(actual.usage), actual.format);
        return true;
    }

    EGLDisplay display_ = EGL_NO_DISPLAY;
    EGLConfig config_ = nullptr;
    EGLContext context_ = EGL_NO_CONTEXT;
    EGLSurface pbuffer_ = EGL_NO_SURFACE;
    EGLSurface window_surface_ = EGL_NO_SURFACE;
    ANativeWindow *window_ = nullptr;
    bool initialized_ = false;

    float scale_ = 1.0f;
    int transform_ = 0;
    int surface_width_ = 0;
    int surface_height_ = 0;
    int source_width_ = 0;
    int source_height_ = 0;
    int logical_width_ = 0;
    int logical_height_ = 0;

    AHardwareBuffer *source_buffer_ = nullptr;
    EGLImageKHR source_image_ = EGL_NO_IMAGE_KHR;
    GLuint source_texture_ = 0;
    GLuint source_fbo_ = 0;
    GLuint pattern_program_ = 0;
    GLuint present_program_ = 0;
    unsigned int source_stride_ = 0;
    int release_fence_fd_ = -1;

    bool has_ahb_image_ext_ = false;
    bool has_native_fence_ext_ = false;
    bool has_wait_sync_ext_ = false;
    bool has_egl_image_gl_ext_ = false;
    std::string egl_extensions_;
    std::string egl_vendor_ = "unknown";
    std::string egl_version_ = "unknown";
    std::string renderer_ = "unknown";
    std::string status_ = "starting";

    uint64_t frames_presented_ = 0;
    uint64_t swaps_succeeded_ = 0;
    uint64_t swap_failures_ = 0;
    uint64_t acquire_fences_exported_ = 0;
    uint64_t release_fences_exported_ = 0;
    uint64_t acquire_fence_waits_ = 0;
    uint64_t release_fence_waits_ = 0;
    uint64_t fence_export_failures_ = 0;
    uint64_t fence_wait_failures_ = 0;

    // Never touched by the GPU path; reported explicitly so the probe fails the
    // zero-copy contract if any fallback copy path is introduced later.
    uint64_t cpu_copy_bytes_ = 0;
    uint64_t anative_window_locks_ = 0;
    uint64_t gl_tex_sub_image_calls_ = 0;
    uint64_t dma_buf_sync_calls_ = 0;
    uint64_t ahb_lock_calls_ = 0;
    int64_t first_frame_time_nanos_ = 0;

    PFNEGLCREATEIMAGEKHRPROC egl_create_image_ = nullptr;
    PFNEGLDESTROYIMAGEKHRPROC egl_destroy_image_ = nullptr;
    PFNEGLGETNATIVECLIENTBUFFERANDROIDPROC egl_get_native_client_buffer_ = nullptr;
    PFNGLEGLIMAGETARGETTEXTURE2DOESPROC gl_egl_image_target_texture_ = nullptr;
    PFNEGLCREATESYNCKHRPROC egl_create_sync_ = nullptr;
    PFNEGLDESTROYSYNCKHRPROC egl_destroy_sync_ = nullptr;
    PFNEGLDUPNATIVEFENCEFDANDROIDPROC egl_dup_native_fence_fd_ = nullptr;
    PFNEGLWAITSYNCKHRPROC egl_wait_sync_ = nullptr;
};

ZeroCopyProbe *fromHandle(jlong handle) {
    return reinterpret_cast<ZeroCopyProbe *>(static_cast<intptr_t>(handle));
}

}  // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_org_randomcoder_udroid_zerocopy_ZeroCopyPresenterProbeView_nativeCreate(
        JNIEnv *, jobject, jfloat scale, jint transform) {
    ZeroCopyProbe *probe = new ZeroCopyProbe(scale, transform);
    if (!probe->initialize()) {
        delete probe;
        return 0;
    }
    return static_cast<jlong>(reinterpret_cast<intptr_t>(probe));
}

extern "C" JNIEXPORT void JNICALL
Java_org_randomcoder_udroid_zerocopy_ZeroCopyPresenterProbeView_nativeSetSurface(
        JNIEnv *env, jobject, jlong handle, jobject surface) {
    ZeroCopyProbe *probe = fromHandle(handle);
    if (probe == nullptr) return;
    ANativeWindow *window =
            surface == nullptr ? nullptr : ANativeWindow_fromSurface(env, surface);
    probe->setSurface(window);
}

extern "C" JNIEXPORT void JNICALL
Java_org_randomcoder_udroid_zerocopy_ZeroCopyPresenterProbeView_nativeSurfaceResized(
        JNIEnv *, jobject, jlong handle) {
    ZeroCopyProbe *probe = fromHandle(handle);
    if (probe != nullptr) probe->surfaceResized();
}

extern "C" JNIEXPORT void JNICALL
Java_org_randomcoder_udroid_zerocopy_ZeroCopyPresenterProbeView_nativeConfigure(
        JNIEnv *, jobject, jlong handle, jfloat scale, jint transform) {
    ZeroCopyProbe *probe = fromHandle(handle);
    if (probe != nullptr) probe->configure(scale, transform);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_org_randomcoder_udroid_zerocopy_ZeroCopyPresenterProbeView_nativeDoFrame(
        JNIEnv *, jobject, jlong handle, jlong frame_time_nanos) {
    ZeroCopyProbe *probe = fromHandle(handle);
    if (probe == nullptr) return JNI_FALSE;
    return probe->drawFrame(frame_time_nanos) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_randomcoder_udroid_zerocopy_ZeroCopyPresenterProbeView_nativeGetStats(
        JNIEnv *env, jobject, jlong handle) {
    ZeroCopyProbe *probe = fromHandle(handle);
    const std::string stats = probe == nullptr ? "zero-copy probe unavailable" : probe->stats();
    return env->NewStringUTF(stats.c_str());
}

extern "C" JNIEXPORT void JNICALL
Java_org_randomcoder_udroid_zerocopy_ZeroCopyPresenterProbeView_nativeDestroy(
        JNIEnv *, jobject, jlong handle) {
    delete fromHandle(handle);
}
