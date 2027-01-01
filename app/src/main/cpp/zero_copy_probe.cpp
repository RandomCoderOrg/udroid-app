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
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <poll.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <csignal>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <string>
#include <thread>

#include "ahb_transport_protocol.h"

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

UdroidAhbTransportPacket makePacket(uint32_t kind, uint64_t resource_id,
                                    uint64_t generation, uint64_t frame_id) {
    UdroidAhbTransportPacket packet = {};
    packet.magic = UDROID_AHB_TRANSPORT_MAGIC;
    packet.version = UDROID_AHB_TRANSPORT_VERSION;
    packet.kind = kind;
    packet.resource_id = resource_id;
    packet.generation = generation;
    packet.frame_id = frame_id;
    return packet;
}

bool sendPacket(int socket_fd, const UdroidAhbTransportPacket &packet) {
    ssize_t sent;
    do {
        sent = send(socket_fd, &packet, sizeof(packet), MSG_NOSIGNAL);
    } while (sent < 0 && errno == EINTR);
    return sent == static_cast<ssize_t>(sizeof(packet));
}

bool sendPacketWithFd(int socket_fd, const UdroidAhbTransportPacket &packet,
                      int fd) {
    if (fd < 0) return false;
    iovec io = {const_cast<UdroidAhbTransportPacket *>(&packet), sizeof(packet)};
    char control[CMSG_SPACE(sizeof(int))] = {};
    msghdr message = {};
    message.msg_iov = &io;
    message.msg_iovlen = 1;
    message.msg_control = control;
    message.msg_controllen = sizeof(control);
    cmsghdr *header = CMSG_FIRSTHDR(&message);
    header->cmsg_level = SOL_SOCKET;
    header->cmsg_type = SCM_RIGHTS;
    header->cmsg_len = CMSG_LEN(sizeof(int));
    memcpy(CMSG_DATA(header), &fd, sizeof(fd));
    ssize_t sent;
    do {
        sent = sendmsg(socket_fd, &message, MSG_NOSIGNAL);
    } while (sent < 0 && errno == EINTR);
    return sent == static_cast<ssize_t>(sizeof(packet));
}

enum class PacketRead {
    kPacket,
    kEmpty,
    kClosed,
    kMalformed,
};

PacketRead receivePacketWithOptionalFd(int socket_fd,
                                       UdroidAhbTransportPacket *packet,
                                       int *out_fd) {
    *packet = {};
    *out_fd = -1;
    iovec io = {packet, sizeof(*packet)};
    char control[CMSG_SPACE(sizeof(int) * 4)] = {};
    msghdr message = {};
    message.msg_iov = &io;
    message.msg_iovlen = 1;
    message.msg_control = control;
    message.msg_controllen = sizeof(control);
    ssize_t received;
    do {
        received = recvmsg(socket_fd, &message, MSG_CMSG_CLOEXEC | MSG_DONTWAIT);
    } while (received < 0 && errno == EINTR);
    size_t received_fd_count = 0;
    if (received >= 0) {
        for (cmsghdr *header = CMSG_FIRSTHDR(&message); header != nullptr;
             header = CMSG_NXTHDR(&message, header)) {
            if (header->cmsg_level != SOL_SOCKET ||
                header->cmsg_type != SCM_RIGHTS ||
                header->cmsg_len < CMSG_LEN(0)) {
                continue;
            }
            const size_t payload_size = header->cmsg_len - CMSG_LEN(0);
            if (payload_size % sizeof(int) != 0) continue;
            const size_t count = payload_size / sizeof(int);
            const int *fds = reinterpret_cast<const int *>(CMSG_DATA(header));
            for (size_t index = 0; index < count; ++index) {
                if (received_fd_count == 0) {
                    *out_fd = fds[index];
                } else {
                    close(fds[index]);
                }
                ++received_fd_count;
            }
        }
    }
    if (received < 0) {
        if (errno == EAGAIN || errno == EWOULDBLOCK) return PacketRead::kEmpty;
        return PacketRead::kClosed;
    }
    if (received == 0) {
        if (*out_fd >= 0) {
            close(*out_fd);
            *out_fd = -1;
        }
        return PacketRead::kClosed;
    }
    const bool valid =
            received == static_cast<ssize_t>(sizeof(*packet)) &&
            (message.msg_flags & (MSG_TRUNC | MSG_CTRUNC)) == 0 &&
            received_fd_count <= 1 &&
            packet->magic == UDROID_AHB_TRANSPORT_MAGIC &&
            packet->version >= UDROID_AHB_TRANSPORT_MIN_VERSION &&
            packet->version <= UDROID_AHB_TRANSPORT_VERSION &&
            packet->reserved == 0;
    if (!valid) {
        if (*out_fd >= 0) {
            close(*out_fd);
            *out_fd = -1;
        }
        return PacketRead::kMalformed;
    }
    return PacketRead::kPacket;
}

int peerUidForSocket(int socket_fd) {
    ucred credentials = {};
    socklen_t credentials_size = sizeof(credentials);
    if (getsockopt(socket_fd, SOL_SOCKET, SO_PEERCRED, &credentials,
                   &credentials_size) != 0 ||
        credentials_size != sizeof(credentials)) {
        return -1;
    }
    return static_cast<int>(credentials.uid);
}

int createListenerSocket(const std::string &path) {
    if (path.empty() || path.size() >= sizeof(sockaddr_un::sun_path)) {
        return -1;
    }
    unlink(path.c_str());
    int fd = socket(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC | SOCK_NONBLOCK, 0);
    if (fd < 0) return -1;
    sockaddr_un address = {};
    address.sun_family = AF_UNIX;
    std::strncpy(address.sun_path, path.c_str(), sizeof(address.sun_path) - 1);
    if (bind(fd, reinterpret_cast<sockaddr *>(&address), sizeof(address)) != 0 ||
        chmod(path.c_str(), 0600) != 0 || listen(fd, 1) != 0) {
        close(fd);
        unlink(path.c_str());
        return -1;
    }
    return fd;
}

int connectToListener(const std::string &path, const std::atomic<bool> &stopping) {
    if (path.empty() || path.size() >= sizeof(sockaddr_un::sun_path)) return -1;
    sockaddr_un address = {};
    address.sun_family = AF_UNIX;
    std::strncpy(address.sun_path, path.c_str(), sizeof(address.sun_path) - 1);
    const auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(5);
    while (!stopping.load()) {
        int fd = socket(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0);
        if (fd < 0) return -1;
        if (connect(fd, reinterpret_cast<sockaddr *>(&address), sizeof(address)) == 0) {
            const int uid = peerUidForSocket(fd);
            if (uid != static_cast<int>(getuid())) {
                close(fd);
                return -1;
            }
            return fd;
        }
        close(fd);
        if (std::chrono::steady_clock::now() >= deadline) return -1;
        std::this_thread::sleep_for(std::chrono::milliseconds(20));
    }
    return -1;
}

bool hardwareBufferDescriptionSupported(const AHardwareBuffer_Desc &description,
                                         const char *log_tag) {
    using IsSupportedFn = int (*)(const AHardwareBuffer_Desc *);
    static const auto is_supported = reinterpret_cast<IsSupportedFn>(
            dlsym(RTLD_DEFAULT, "AHardwareBuffer_isSupported"));
    if (is_supported == nullptr) return true;
    if (is_supported(&description) != 0) return true;
    __android_log_print(ANDROID_LOG_ERROR, log_tag,
                        "AHardwareBuffer_isSupported rejected format=%u "
                        "usage=0x%llx size=%ux%u layers=%u",
                        description.format,
                        static_cast<unsigned long long>(description.usage),
                        description.width, description.height,
                        description.layers);
    return false;
}

class ZeroCopyProbe {
public:
    ZeroCopyProbe(float scale, int transform, std::string socket_path,
                  bool external_producer)
        : scale_(normalizeScale(scale)),
          transform_(normalizeTransform(transform)),
          external_producer_(external_producer),
          socket_path_(std::move(socket_path)) {}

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

        const std::string gl_ext_string =
                gl_extensions == nullptr ? "" : gl_extensions;
        has_ahb_image_ext_ =
                egl_extensions_.find("EGL_ANDROID_image_native_buffer") != std::string::npos;
        has_native_fence_ext_ =
                egl_extensions_.find("EGL_ANDROID_native_fence_sync") != std::string::npos;
        has_wait_sync_ext_ =
                egl_extensions_.find("EGL_KHR_wait_sync") != std::string::npos;
        has_image_base_ext_ =
                egl_extensions_.find("EGL_KHR_image_base") != std::string::npos;
        has_native_client_buffer_ext_ =
                egl_extensions_.find("EGL_ANDROID_get_native_client_buffer") !=
                std::string::npos;
        has_egl_image_gl_ext_ =
                gl_ext_string.find("GL_OES_EGL_image") != std::string::npos;
        has_egl_sync_gl_ext_ =
                gl_ext_string.find("GL_OES_EGL_sync") != std::string::npos;

        const bool functions_ready =
                egl_create_image_ != nullptr && egl_destroy_image_ != nullptr &&
                egl_get_native_client_buffer_ != nullptr &&
                gl_egl_image_target_texture_ != nullptr &&
                egl_create_sync_ != nullptr && egl_destroy_sync_ != nullptr &&
                egl_dup_native_fence_fd_ != nullptr && egl_wait_sync_ != nullptr;
        if (!functions_ready || !has_ahb_image_ext_ || !has_native_fence_ext_ ||
            !has_wait_sync_ext_ || !has_image_base_ext_ ||
            !has_native_client_buffer_ext_ || !has_egl_image_gl_ext_ ||
            !has_egl_sync_gl_ext_) {
            setStatus("required AHardwareBuffer/native-fence EGL extension missing");
            __android_log_print(ANDROID_LOG_ERROR, kLogTag,
                                "capability failure: ahbImage=%d nativeFence=%d "
                                "waitSync=%d imageBase=%d getNativeBuffer=%d "
                                "glOesEglImage=%d glOesEglSync=%d functions=%d",
                                has_ahb_image_ext_, has_native_fence_ext_,
                                has_wait_sync_ext_, has_image_base_ext_,
                                has_native_client_buffer_ext_,
                                has_egl_image_gl_ext_, has_egl_sync_gl_ext_,
                                functions_ready);
            return false;
        }

        pattern_program_ = createProgram(kVertexShader, kPatternShader);
        present_program_ = createProgram(kVertexShader, kPresentShader);
        if (pattern_program_ == 0 || present_program_ == 0) {
            setStatus("probe shader compilation failed");
            return false;
        }
        if (external_producer_) {
            listener_fd_ = createListenerSocket(socket_path_);
            if (listener_fd_ < 0) {
                setStatus("failed to create external AHB transport listener");
                __android_log_print(ANDROID_LOG_ERROR, kLogTag,
                                    "failed to create listener %s",
                                    socket_path_.c_str());
                return false;
            }
        }
        initialized_ = true;
        setStatus("EGL ready; waiting for Android Surface");
        __android_log_print(ANDROID_LOG_INFO, kLogTag,
                            "capabilities: ahbImage=%d nativeFence=%d waitSync=%d "
                            "imageBase=%d getNativeBuffer=%d glOesEglImage=%d "
                            "glOesEglSync=%d renderer=%s egl=%s/%s transport=%s",
                            has_ahb_image_ext_, has_native_fence_ext_,
                            has_wait_sync_ext_, has_image_base_ext_,
                            has_native_client_buffer_ext_,
                            has_egl_image_gl_ext_, has_egl_sync_gl_ext_,
                            renderer_.c_str(), egl_vendor_.c_str(),
                            egl_version_.c_str(),
                            external_producer_ ? "external" : "internal");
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
        if (!initialized_ || window_ == nullptr ||
            window_surface_ == EGL_NO_SURFACE) {
            return false;
        }
        if (external_producer_) {
            pumpExternalTransport();
            if (pending_acquire_fd_ < 0 || source_buffer_ == nullptr ||
                source_texture_ == 0) {
                return true;
            }
            return presentExternalFrame(frame_time_nanos);
        }
        if (source_buffer_ == nullptr || source_fbo_ == 0) return false;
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
        if (!drawPresentTexture()) return false;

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
        logFrameLine();
        return true;
    }

    std::string stats() const {
        char text[1800];
        std::snprintf(
                text, sizeof(text),
                "uDroid zero-copy presenter probe\n"
                "route: AHardwareBuffer -> EGLImage -> GLES -> EGLSurface\n"
                "transport: %s  peerUid: %d  resource: %llu/%llu\n"
                "zeroCopy: %s  cpuCopyBytes: %llu\n"
                "nativeWindowLocks: %llu  texSubImage2D: %llu\n"
                "dmaBufSync: %llu  ahbLock: %llu\n"
                "extensions: ahbImage=%d nativeFence=%d waitSync=%d "
                "imageBase=%d getNativeBuffer=%d glEglImage=%d glEglSync=%d\n"
                "surface: %dx%d  source: %dx%d  logical: %dx%d\n"
                "scale: %.3f  transform: %d  stride: %u\n"
                "GPU: %s\n"
                "EGL: %s / %s\n"
                "frames: %llu  swaps: %llu  swap failures: %llu\n"
                "fences: acquire=%llu release=%llu waits=%llu failures=%llu\n"
                "transport events: reuse=%llu failures=%llu\n"
                "status: %s",
                external_producer_ ? "external" : "internal",
                peer_uid_,
                static_cast<unsigned long long>(transport_resource_id_),
                static_cast<unsigned long long>(transport_generation_),
                zeroCopyPath() ? "true" : "false",
                static_cast<unsigned long long>(cpu_copy_bytes_),
                static_cast<unsigned long long>(anative_window_locks_),
                static_cast<unsigned long long>(gl_tex_sub_image_calls_),
                static_cast<unsigned long long>(dma_buf_sync_calls_),
                static_cast<unsigned long long>(ahb_lock_calls_),
                has_ahb_image_ext_ ? 1 : 0, has_native_fence_ext_ ? 1 : 0,
                has_wait_sync_ext_ ? 1 : 0, has_image_base_ext_ ? 1 : 0,
                has_native_client_buffer_ext_ ? 1 : 0,
                has_egl_image_gl_ext_ ? 1 : 0, has_egl_sync_gl_ext_ ? 1 : 0,
                surface_width_, surface_height_, source_width_, source_height_,
                logical_width_, logical_height_, static_cast<double>(scale_),
                transform_, source_stride_, renderer_.c_str(), egl_vendor_.c_str(),
                egl_version_.c_str(),
                static_cast<unsigned long long>(frames_presented_),
                static_cast<unsigned long long>(swaps_succeeded_),
                static_cast<unsigned long long>(swap_failures_),
                static_cast<unsigned long long>(acquireCount()),
                static_cast<unsigned long long>(releaseCount()),
                static_cast<unsigned long long>(acquire_fence_waits_ +
                                                release_fence_waits_),
                static_cast<unsigned long long>(fence_wait_failures_ +
                                                fence_export_failures_),
                static_cast<unsigned long long>(reuse_ready_received_),
                static_cast<unsigned long long>(transport_failures_),
                status_.c_str());
        return text;
    }

    void shutdown() {
        if (display_ == EGL_NO_DISPLAY) return;
        destroyWindowResources();
        if (listener_fd_ >= 0) {
            close(listener_fd_);
            listener_fd_ = -1;
        }
        if (!socket_path_.empty()) {
            unlink(socket_path_.c_str());
        }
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

    uint64_t acquireCount() const {
        return external_producer_ ? acquire_fences_received_
                                  : acquire_fences_exported_;
    }

    uint64_t releaseCount() const {
        return external_producer_ ? release_fences_sent_
                                  : release_fences_exported_;
    }

    bool drawPresentTexture() {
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
        return checkGl("presenter draw");
    }

    void logFrameLine() const {
        if (frames_presented_ != 1 && frames_presented_ % 60 != 0) return;
        __android_log_print(
                ANDROID_LOG_INFO, kLogTag,
                "frame=%llu output=%dx%d source=%dx%d logical=%dx%d "
                "scale=%.3f transform=%d stride=%u transport=%s peerUid=%d "
                "resource=%llu generation=%llu zeroCopy=true "
                "cpuCopyBytes=%llu anativeWindowLocks=%llu "
                "glTexSubImage2DCalls=%llu dmaBufSyncCalls=%llu "
                "ahbLockCalls=%llu acquireFences=%llu releaseFences=%llu "
                "reuseReady=%llu transportFailures=%llu",
                static_cast<unsigned long long>(frames_presented_),
                surface_width_, surface_height_, source_width_, source_height_,
                logical_width_, logical_height_, static_cast<double>(scale_),
                transform_, source_stride_,
                external_producer_ ? "external" : "internal", peer_uid_,
                static_cast<unsigned long long>(transport_resource_id_),
                static_cast<unsigned long long>(transport_generation_),
                static_cast<unsigned long long>(cpu_copy_bytes_),
                static_cast<unsigned long long>(anative_window_locks_),
                static_cast<unsigned long long>(gl_tex_sub_image_calls_),
                static_cast<unsigned long long>(dma_buf_sync_calls_),
                static_cast<unsigned long long>(ahb_lock_calls_),
                static_cast<unsigned long long>(acquireCount()),
                static_cast<unsigned long long>(releaseCount()),
                static_cast<unsigned long long>(reuse_ready_received_),
                static_cast<unsigned long long>(transport_failures_));
    }

    enum class ExternalState {
        kRegisterPacket,
        kRegisterHandle,
        kWaitAcquire,
        kFramePending,
        kWaitReuseReady,
    };

    void resetTransportConnection() {
        if (pending_acquire_fd_ >= 0) {
            close(pending_acquire_fd_);
            pending_acquire_fd_ = -1;
        }
        pending_acquire_frame_ = 0;
        if (transport_fd_ >= 0) {
            close(transport_fd_);
            transport_fd_ = -1;
        }
        peer_uid_ = -1;
        external_state_ = ExternalState::kRegisterPacket;
        transport_resource_id_ = 0;
        transport_generation_ = 0;
        transport_last_frame_ = 0;
    }

    void failExternal(const char *message) {
        ++transport_failures_;
        setStatus(message);
        __android_log_print(ANDROID_LOG_ERROR, kLogTag, "transport failure: %s",
                            message);
        resetTransportConnection();
        destroyResource();
    }

    bool importExternalBuffer(AHardwareBuffer *buffer) {
        if (buffer == nullptr || source_buffer_ != nullptr) return false;
        AHardwareBuffer_Desc description = {};
        AHardwareBuffer_describe(buffer, &description);
        const bool valid =
                description.width == static_cast<uint32_t>(source_width_) &&
                description.height == static_cast<uint32_t>(source_height_) &&
                description.layers == 1 &&
                description.format == AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM &&
                (description.usage & AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE) != 0;
        if (!valid) {
            __android_log_print(
                    ANDROID_LOG_ERROR, kLogTag,
                    "rejected external AHB %ux%u layers=%u format=%u usage=0x%llx "
                    "expected=%dx%d",
                    description.width, description.height, description.layers,
                    description.format,
                    static_cast<unsigned long long>(description.usage),
                    source_width_, source_height_);
            AHardwareBuffer_release(buffer);
            return false;
        }
        source_buffer_ = buffer;
        source_stride_ = description.stride;
        if (!makeCurrent(pbuffer_)) {
            destroyResource();
            return false;
        }
        EGLClientBuffer client_buffer =
                egl_get_native_client_buffer_(source_buffer_);
        if (client_buffer == nullptr) {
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
        if (!checkGl("external AHB EGLImage texture binding")) {
            destroyResource();
            return false;
        }
        __android_log_print(
                ANDROID_LOG_INFO, kLogTag,
                "external AHB registered size=%ux%u stride=%u usage=0x%llx "
                "format=%u peerUid=%d resource=%llu generation=%llu",
                description.width, description.height, source_stride_,
                static_cast<unsigned long long>(description.usage),
                description.format, peer_uid_,
                static_cast<unsigned long long>(transport_resource_id_),
                static_cast<unsigned long long>(transport_generation_));
        return true;
    }

    void pumpExternalTransport() {
        if (listener_fd_ < 0) return;
        if (transport_fd_ < 0) {
            pollfd listener = {listener_fd_, POLLIN, 0};
            int ready;
            do {
                ready = poll(&listener, 1, 0);
            } while (ready < 0 && errno == EINTR);
            if (ready <= 0 || (listener.revents & POLLIN) == 0) return;
            const int fd = accept4(listener_fd_, nullptr, nullptr, SOCK_CLOEXEC);
            if (fd < 0) return;
            const int uid = peerUidForSocket(fd);
            if (uid < 0 || uid != static_cast<int>(getuid())) {
                close(fd);
                ++transport_failures_;
                __android_log_print(ANDROID_LOG_ERROR, kLogTag,
                                    "rejected transport peer uid=%d expected=%u",
                                    uid, static_cast<unsigned int>(getuid()));
                return;
            }
            transport_fd_ = fd;
            peer_uid_ = uid;
            external_state_ = ExternalState::kRegisterPacket;
            setStatus("external producer connected; waiting for AHB registration");
            __android_log_print(ANDROID_LOG_INFO, kLogTag,
                                "transport connected peerUid=%d listener=%s",
                                peer_uid_, socket_path_.c_str());
        }

        for (int iteration = 0; iteration < 8; ++iteration) {
            if (external_state_ == ExternalState::kRegisterHandle) {
                pollfd descriptor = {transport_fd_, POLLIN, 0};
                int ready;
                do {
                    ready = poll(&descriptor, 1, 0);
                } while (ready < 0 && errno == EINTR);
                if (ready <= 0) return;
                if ((descriptor.revents & (POLLERR | POLLHUP | POLLNVAL)) != 0) {
                    failExternal("producer disconnected before AHB handle");
                    return;
                }
                if ((descriptor.revents & POLLIN) == 0) return;
                AHardwareBuffer *buffer = nullptr;
                if (AHardwareBuffer_recvHandleFromUnixSocket(transport_fd_,
                                                             &buffer) != 0 ||
                    buffer == nullptr) {
                    failExternal("failed to receive AHardwareBuffer handle");
                    return;
                }
                if (!importExternalBuffer(buffer)) {
                    failExternal("failed to import received AHardwareBuffer");
                    return;
                }
                external_state_ = ExternalState::kWaitAcquire;
                continue;
            }
            if (external_state_ == ExternalState::kFramePending) return;

            UdroidAhbTransportPacket packet = {};
            int fd = -1;
            const PacketRead result =
                    receivePacketWithOptionalFd(transport_fd_, &packet, &fd);
            if (result == PacketRead::kEmpty) return;
            if (result == PacketRead::kClosed) {
                failExternal("producer disconnected");
                return;
            }
            if (result == PacketRead::kMalformed) {
                if (fd >= 0) close(fd);
                failExternal("malformed transport packet");
                return;
            }

            bool accepted = false;
            if (external_state_ == ExternalState::kRegisterPacket) {
                accepted =
                        packet.kind == UDROID_AHB_REGISTER_BUFFER && fd < 0 &&
                        packet.resource_id > 0 && packet.generation > 0 &&
                        packet.frame_id == 0;
                if (accepted) {
                    transport_resource_id_ = packet.resource_id;
                    transport_generation_ = packet.generation;
                    transport_last_frame_ = 0;
                    external_state_ = ExternalState::kRegisterHandle;
                }
            } else if (external_state_ == ExternalState::kWaitAcquire) {
                accepted =
                        packet.kind == UDROID_AHB_ACQUIRE_FENCE && fd >= 0 &&
                        packet.resource_id == transport_resource_id_ &&
                        packet.generation == transport_generation_ &&
                        packet.frame_id == transport_last_frame_ + 1;
                if (accepted) {
                    pending_acquire_fd_ = fd;
                    pending_acquire_frame_ = packet.frame_id;
                    fd = -1;
                    ++acquire_fences_received_;
                    external_state_ = ExternalState::kFramePending;
                }
            } else if (external_state_ == ExternalState::kWaitReuseReady) {
                accepted =
                        packet.kind == UDROID_AHB_REUSE_READY && fd < 0 &&
                        packet.resource_id == transport_resource_id_ &&
                        packet.generation == transport_generation_ &&
                        packet.frame_id == transport_last_frame_;
                if (accepted) {
                    ++reuse_ready_received_;
                    if (reuse_ready_received_ == 1) {
                        __android_log_print(
                                ANDROID_LOG_INFO, kLogTag,
                                "transport reuseReady frame=%llu "
                                "resource=%llu generation=%llu",
                                static_cast<unsigned long long>(packet.frame_id),
                                static_cast<unsigned long long>(transport_resource_id_),
                                static_cast<unsigned long long>(transport_generation_));
                    }
                    external_state_ = ExternalState::kWaitAcquire;
                }
            }
            if (!accepted) {
                if (fd >= 0) close(fd);
                failExternal("unexpected transport packet for current state");
                return;
            }
            if (external_state_ == ExternalState::kFramePending) return;
        }
    }

    bool presentExternalFrame(int64_t frame_time_nanos) {
        const int acquire_fence = pending_acquire_fd_;
        const uint64_t frame = pending_acquire_frame_;
        pending_acquire_fd_ = -1;
        pending_acquire_frame_ = 0;
        if (!makeCurrent(window_surface_)) {
            close(acquire_fence);
            failExternal("presenter context switch failed");
            return false;
        }
        if (!waitNativeFence(acquire_fence)) {
            ++fence_wait_failures_;
            failExternal("consumer failed to wait for producer acquire fence");
            return false;
        }
        ++acquire_fence_waits_;
        if (!drawPresentTexture()) return false;

        const int release_fence = exportNativeFence();
        if (release_fence < 0) {
            ++fence_export_failures_;
            failExternal("presenter failed to export release fence");
            return false;
        }
        const UdroidAhbTransportPacket release_packet = makePacket(
                UDROID_AHB_RELEASE_FENCE, transport_resource_id_,
                transport_generation_, frame);
        const bool sent = sendPacketWithFd(transport_fd_, release_packet,
                                           release_fence);
        close(release_fence);
        if (!sent) {
            ++transport_failures_;
            failExternal("failed to send release fence");
            return false;
        }
        ++release_fences_sent_;
        transport_last_frame_ = frame;
        external_state_ = ExternalState::kWaitReuseReady;

        if (eglSwapBuffers(display_, window_surface_) != EGL_TRUE) {
            ++swap_failures_;
            setStatus("eglSwapBuffers failed");
            return false;
        }
        ++swaps_succeeded_;
        ++frames_presented_;
        (void) frame_time_nanos;
        logFrameLine();
        return true;
    }

    void destroyResource() {
        const bool current =
                display_ != EGL_NO_DISPLAY && makeCurrent(pbuffer_);
        if (current) {
            if (source_fbo_ != 0) {
                glDeleteFramebuffers(1, &source_fbo_);
                source_fbo_ = 0;
            }
            if (source_texture_ != 0) {
                glDeleteTextures(1, &source_texture_);
                source_texture_ = 0;
            }
        } else {
            source_fbo_ = 0;
            source_texture_ = 0;
        }
        if (source_image_ != EGL_NO_IMAGE_KHR && egl_destroy_image_ != nullptr &&
            display_ != EGL_NO_DISPLAY) {
            egl_destroy_image_(display_, source_image_);
            source_image_ = EGL_NO_IMAGE_KHR;
        }
        if (source_buffer_ != nullptr) {
            AHardwareBuffer_release(source_buffer_);
            source_buffer_ = nullptr;
        }
        source_stride_ = 0;
        if (release_fence_fd_ >= 0) {
            if (current) {
                waitNativeFence(release_fence_fd_);
            } else {
                close(release_fence_fd_);
            }
            release_fence_fd_ = -1;
        }
    }

    void destroyWindowResources() {
        resetTransportConnection();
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
        if (external_producer_) resetTransportConnection();
        destroyResource();
        const bool transposed = transform_ == 1 || transform_ == 3;
        source_width_ = transposed ? surface_height_ : surface_width_;
        source_height_ = transposed ? surface_width_ : surface_height_;
        logical_width_ = floorDivToInt(source_width_, scale_);
        logical_height_ = floorDivToInt(source_height_, scale_);

        if (external_producer_) {
            source_stride_ = 0;
            setStatus("external AHB transport waiting for producer");
            __android_log_print(
                    ANDROID_LOG_INFO, kLogTag,
                    "configured output=%dx%d source=%dx%d logical=%dx%d "
                    "scale=%.3f transform=%d stride=0 mode=external "
                    "socket=%s",
                    surface_width_, surface_height_, source_width_, source_height_,
                    logical_width_, logical_height_, static_cast<double>(scale_),
                    transform_, socket_path_.c_str());
            return true;
        }

        AHardwareBuffer_Desc description = {};
        description.width = static_cast<uint32_t>(source_width_);
        description.height = static_cast<uint32_t>(source_height_);
        description.layers = 1;
        description.format = AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM;
        description.usage = AHARDWAREBUFFER_USAGE_GPU_COLOR_OUTPUT |
                            AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE;
        if (!hardwareBufferDescriptionSupported(description, kLogTag)) {
            setStatus("AHardwareBuffer format/usage unsupported");
            return false;
        }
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
                "scale=%.3f transform=%d stride=%u mode=internal "
                "usage=0x%llx format=%u",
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
    bool has_image_base_ext_ = false;
    bool has_native_client_buffer_ext_ = false;
    bool has_egl_image_gl_ext_ = false;
    bool has_egl_sync_gl_ext_ = false;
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

    const bool external_producer_ = false;
    const std::string socket_path_;
    int listener_fd_ = -1;
    int transport_fd_ = -1;
    int peer_uid_ = -1;
    ExternalState external_state_ = ExternalState::kRegisterPacket;
    int pending_acquire_fd_ = -1;
    uint64_t pending_acquire_frame_ = 0;
    uint64_t transport_resource_id_ = 0;
    uint64_t transport_generation_ = 0;
    uint64_t transport_last_frame_ = 0;
    uint64_t acquire_fences_received_ = 0;
    uint64_t release_fences_sent_ = 0;
    uint64_t reuse_ready_received_ = 0;
    uint64_t transport_failures_ = 0;

    PFNEGLCREATEIMAGEKHRPROC egl_create_image_ = nullptr;
    PFNEGLDESTROYIMAGEKHRPROC egl_destroy_image_ = nullptr;
    PFNEGLGETNATIVECLIENTBUFFERANDROIDPROC egl_get_native_client_buffer_ = nullptr;
    PFNGLEGLIMAGETARGETTEXTURE2DOESPROC gl_egl_image_target_texture_ = nullptr;
    PFNEGLCREATESYNCKHRPROC egl_create_sync_ = nullptr;
    PFNEGLDESTROYSYNCKHRPROC egl_destroy_sync_ = nullptr;
    PFNEGLDUPNATIVEFENCEFDANDROIDPROC egl_dup_native_fence_fd_ = nullptr;
    PFNEGLWAITSYNCKHRPROC egl_wait_sync_ = nullptr;
};

constexpr char kProducerLogTag[] = "uDroid-ZeroCopyProducer";
constexpr uint64_t kTransportResourceId = 1;
constexpr uint64_t kTransportGeneration = 1;

class ZeroCopyProducer {
public:
    ZeroCopyProducer(std::string socket_path, int output_width,
                     int output_height, float scale, int transform)
        : socket_path_(std::move(socket_path)),
          output_width_(output_width),
          output_height_(output_height),
          scale_(normalizeScale(scale)),
          transform_(normalizeTransform(transform)) {
        const bool transposed = transform_ == 1 || transform_ == 3;
        source_width_ = transposed ? output_height_ : output_width_;
        source_height_ = transposed ? output_width_ : output_height_;
        logical_width_ = floorDivToInt(source_width_, scale_);
        logical_height_ = floorDivToInt(source_height_, scale_);
    }

    ~ZeroCopyProducer() { stop(); }

    void start() {
        if (stopping_.exchange(false)) return;
        if (thread_.joinable()) thread_.join();
        thread_ = std::thread(&ZeroCopyProducer::run, this);
    }

    void stop() {
        stopping_.store(true);
        if (thread_.joinable()) thread_.join();
    }

private:
    bool makeCurrent(EGLSurface surface) {
        return eglMakeCurrent(display_, surface, surface, context_) == EGL_TRUE;
    }

    bool compileShaders() {
        GLuint vertex = compileShader(GL_VERTEX_SHADER, kVertexShader);
        GLuint fragment = compileShader(GL_FRAGMENT_SHADER, kPatternShader);
        if (vertex == 0 || fragment == 0) {
            if (vertex != 0) glDeleteShader(vertex);
            if (fragment != 0) glDeleteShader(fragment);
            return false;
        }
        pattern_program_ = glCreateProgram();
        glAttachShader(pattern_program_, vertex);
        glAttachShader(pattern_program_, fragment);
        glBindAttribLocation(pattern_program_, 0, "aPosition");
        glLinkProgram(pattern_program_);
        glDeleteShader(vertex);
        glDeleteShader(fragment);
        GLint linked = GL_FALSE;
        glGetProgramiv(pattern_program_, GL_LINK_STATUS, &linked);
        if (linked != GL_TRUE) {
            char log[512] = {};
            glGetProgramInfoLog(pattern_program_, sizeof(log), nullptr, log);
            __android_log_print(ANDROID_LOG_ERROR, kProducerLogTag,
                                "program link failed: %s", log);
            glDeleteProgram(pattern_program_);
            pattern_program_ = 0;
            return false;
        }
        return true;
    }

    GLuint compileShader(GLenum type, const char *source) {
        GLuint shader = glCreateShader(type);
        glShaderSource(shader, 1, &source, nullptr);
        glCompileShader(shader);
        GLint compiled = GL_FALSE;
        glGetShaderiv(shader, GL_COMPILE_STATUS, &compiled);
        if (compiled != GL_TRUE) {
            char log[512] = {};
            glGetShaderInfoLog(shader, sizeof(log), nullptr, log);
            __android_log_print(ANDROID_LOG_ERROR, kProducerLogTag,
                                "shader compile failed: %s", log);
            glDeleteShader(shader);
            return 0;
        }
        return shader;
    }

    bool checkGl(const char *stage) {
        const GLenum error = glGetError();
        if (error == GL_NO_ERROR) return true;
        __android_log_print(ANDROID_LOG_ERROR, kProducerLogTag,
                            "%s GL error 0x%x", stage, error);
        return false;
    }

    void drawQuad() const {
        glVertexAttribPointer(0, 2, GL_FLOAT, GL_FALSE, 0, kFullscreenQuad);
        glEnableVertexAttribArray(0);
        glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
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

    bool initialize() {
        if (output_width_ <= 0 || output_height_ <= 0 || socket_path_.empty()) {
            __android_log_print(ANDROID_LOG_ERROR, kProducerLogTag,
                                "invalid producer geometry/socket");
            return false;
        }
        display_ = eglGetDisplay(EGL_DEFAULT_DISPLAY);
        if (display_ == EGL_NO_DISPLAY || !eglInitialize(display_, nullptr, nullptr)) {
            __android_log_print(ANDROID_LOG_ERROR, kProducerLogTag,
                                "EGL display init failed");
            return false;
        }
        const EGLint config_attributes[] = {
                EGL_SURFACE_TYPE, EGL_PBUFFER_BIT,
                EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT,
                EGL_RED_SIZE, 8,
                EGL_GREEN_SIZE, 8,
                EGL_BLUE_SIZE, 8,
                EGL_ALPHA_SIZE, 8,
                EGL_NONE,
        };
        EGLint config_count = 0;
        if (!eglChooseConfig(display_, config_attributes, &config_, 1,
                             &config_count) || config_count != 1) {
            __android_log_print(ANDROID_LOG_ERROR, kProducerLogTag,
                                "no EGL config");
            return false;
        }
        const EGLint context_attributes[] = {
                EGL_CONTEXT_CLIENT_VERSION, 2,
                EGL_NONE,
        };
        context_ = eglCreateContext(display_, config_, EGL_NO_CONTEXT,
                                    context_attributes);
        const EGLint pbuffer_attributes[] = {
                EGL_WIDTH, 1,
                EGL_HEIGHT, 1,
                EGL_NONE,
        };
        pbuffer_ = eglCreatePbufferSurface(display_, config_, pbuffer_attributes);
        if (context_ == EGL_NO_CONTEXT || pbuffer_ == EGL_NO_SURFACE ||
            !makeCurrent(pbuffer_)) {
            __android_log_print(ANDROID_LOG_ERROR, kProducerLogTag,
                                "EGL context init failed");
            return false;
        }
        const char *renderer = reinterpret_cast<const char *>(glGetString(GL_RENDERER));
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
        const char *egl_extensions = eglQueryString(display_, EGL_EXTENSIONS);
        const char *gl_extensions_value =
                reinterpret_cast<const char *>(glGetString(GL_EXTENSIONS));
        const std::string egl_ext = egl_extensions == nullptr ? "" : egl_extensions;
        const std::string gl_ext =
                gl_extensions_value == nullptr ? "" : gl_extensions_value;
        const bool capabilities_ready =
                egl_create_image_ != nullptr && egl_destroy_image_ != nullptr &&
                egl_get_native_client_buffer_ != nullptr &&
                gl_egl_image_target_texture_ != nullptr &&
                egl_create_sync_ != nullptr && egl_destroy_sync_ != nullptr &&
                egl_dup_native_fence_fd_ != nullptr && egl_wait_sync_ != nullptr &&
                egl_ext.find("EGL_ANDROID_image_native_buffer") != std::string::npos &&
                egl_ext.find("EGL_ANDROID_get_native_client_buffer") !=
                        std::string::npos &&
                egl_ext.find("EGL_KHR_image_base") != std::string::npos &&
                egl_ext.find("EGL_ANDROID_native_fence_sync") != std::string::npos &&
                egl_ext.find("EGL_KHR_wait_sync") != std::string::npos &&
                gl_ext.find("GL_OES_EGL_image") != std::string::npos &&
                gl_ext.find("GL_OES_EGL_sync") != std::string::npos;
        if (!capabilities_ready) {
            __android_log_print(ANDROID_LOG_ERROR, kProducerLogTag,
                                "missing EGL/GLES AHardwareBuffer/fence extensions");
            return false;
        }
        if (!compileShaders()) return false;

        AHardwareBuffer_Desc description = {};
        description.width = static_cast<uint32_t>(source_width_);
        description.height = static_cast<uint32_t>(source_height_);
        description.layers = 1;
        description.format = AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM;
        description.usage = AHARDWAREBUFFER_USAGE_GPU_COLOR_OUTPUT |
                            AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE;
        if (!hardwareBufferDescriptionSupported(description, kProducerLogTag)) {
            return false;
        }
        if (AHardwareBuffer_allocate(&description, &source_buffer_) != 0 ||
            source_buffer_ == nullptr) {
            __android_log_print(ANDROID_LOG_ERROR, kProducerLogTag,
                                "AHardwareBuffer allocation failed");
            return false;
        }
        AHardwareBuffer_Desc actual = {};
        AHardwareBuffer_describe(source_buffer_, &actual);
        source_stride_ = actual.stride;
        EGLClientBuffer client_buffer =
                egl_get_native_client_buffer_(source_buffer_);
        if (client_buffer == nullptr) return false;
        const EGLint image_attributes[] = {
                EGL_IMAGE_PRESERVED_KHR, EGL_TRUE,
                EGL_NONE,
        };
        source_image_ = egl_create_image_(display_, EGL_NO_CONTEXT,
                                          EGL_NATIVE_BUFFER_ANDROID,
                                          client_buffer, image_attributes);
        if (source_image_ == EGL_NO_IMAGE_KHR) return false;
        glGenTextures(1, &source_texture_);
        glBindTexture(GL_TEXTURE_2D, source_texture_);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
        gl_egl_image_target_texture_(GL_TEXTURE_2D, source_image_);
        if (!checkGl("producer texture binding")) return false;
        glGenFramebuffers(1, &source_fbo_);
        glBindFramebuffer(GL_FRAMEBUFFER, source_fbo_);
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0,
                               GL_TEXTURE_2D, source_texture_, 0);
        if (glCheckFramebufferStatus(GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE) {
            __android_log_print(ANDROID_LOG_ERROR, kProducerLogTag,
                                "producer framebuffer incomplete");
            return false;
        }
        glBindFramebuffer(GL_FRAMEBUFFER, 0);
        __android_log_print(
                ANDROID_LOG_INFO, kProducerLogTag,
                "capabilities: renderer=%s uid=%u output=%dx%d source=%dx%d "
                "logical=%dx%d scale=%.3f transform=%d stride=%u transport=external",
                renderer_.c_str(), static_cast<unsigned int>(getuid()),
                output_width_, output_height_, source_width_, source_height_,
                logical_width_, logical_height_, static_cast<double>(scale_),
                transform_, source_stride_);
        return true;
    }

    bool renderPatternFrame(uint64_t frame) {
        if (!makeCurrent(pbuffer_)) return false;
        glBindFramebuffer(GL_FRAMEBUFFER, source_fbo_);
        glViewport(0, 0, source_width_, source_height_);
        glDisable(GL_BLEND);
        glDisable(GL_DEPTH_TEST);
        glUseProgram(pattern_program_);
        glUniform1f(glGetUniformLocation(pattern_program_, "uTime"),
                    static_cast<float>(frame) * 0.016f);
        drawQuad();
        return checkGl("producer pattern draw");
    }

    bool sendRegistration(int socket_fd) {
        const UdroidAhbTransportPacket packet = makePacket(
                UDROID_AHB_REGISTER_BUFFER, kTransportResourceId,
                kTransportGeneration, 0);
        return sendPacket(socket_fd, packet) &&
               AHardwareBuffer_sendHandleToUnixSocket(source_buffer_,
                                                      socket_fd) == 0;
    }

    bool sendFrame(uint64_t frame) {
        if (!renderPatternFrame(frame)) return false;
        const int acquire_fd = exportNativeFence();
        if (acquire_fd < 0) return false;
        const UdroidAhbTransportPacket packet = makePacket(
                UDROID_AHB_ACQUIRE_FENCE, kTransportResourceId,
                kTransportGeneration, frame);
        const bool sent = sendPacketWithFd(socket_fd_, packet, acquire_fd);
        close(acquire_fd);
        if (!sent) return false;
        ++acquire_fences_sent_;
        return true;
    }

    void logFrame(uint64_t frame) const {
        if (frame > 3 && frame % 60 != 0) return;
        __android_log_print(
                ANDROID_LOG_INFO, kProducerLogTag,
                "frame=%llu uid=%u output=%dx%d source=%dx%d logical=%dx%d "
                "scale=%.3f transform=%d stride=%u zeroCopy=true "
                "cpuCopyBytes=0 anativeWindowLocks=0 glTexSubImage2DCalls=0 "
                "dmaBufSyncCalls=0 ahbLockCalls=0 acquireFencesSent=%llu "
                "releaseFencesWaited=%llu reuseReadySent=%llu",
                static_cast<unsigned long long>(frame),
                static_cast<unsigned int>(getuid()), output_width_,
                output_height_, source_width_, source_height_, logical_width_,
                logical_height_, static_cast<double>(scale_), transform_,
                source_stride_,
                static_cast<unsigned long long>(acquire_fences_sent_),
                static_cast<unsigned long long>(release_fences_waited_),
                static_cast<unsigned long long>(reuse_ready_sent_));
    }

    bool runFrames() {
        if (!sendRegistration(socket_fd_)) {
            __android_log_print(ANDROID_LOG_ERROR, kProducerLogTag,
                                "failed to send AHB registration");
            return false;
        }
        uint64_t frame = 1;
        if (!sendFrame(frame)) return false;
        logFrame(frame);

        while (!stopping_.load()) {
            UdroidAhbTransportPacket packet = {};
            int release_fence_fd = -1;
            bool received = false;
            while (!stopping_.load() && !received) {
                pollfd descriptor = {socket_fd_, POLLIN, 0};
                int ready = poll(&descriptor, 1, 100);
                if (ready < 0 && errno == EINTR) continue;
                if (ready < 0) return false;
                if (ready == 0) continue;
                if ((descriptor.revents & (POLLERR | POLLHUP | POLLNVAL)) != 0 &&
                    (descriptor.revents & POLLIN) == 0) {
                    return false;
                }
                if ((descriptor.revents & POLLIN) == 0) continue;
                const PacketRead result = receivePacketWithOptionalFd(
                        socket_fd_, &packet, &release_fence_fd);
                if (result == PacketRead::kEmpty) continue;
                if (result == PacketRead::kClosed ||
                    result == PacketRead::kMalformed) {
                    if (release_fence_fd >= 0) close(release_fence_fd);
                    return false;
                }
                received = true;
            }
            if (!received) break;
            const bool valid =
                    packet.kind == UDROID_AHB_RELEASE_FENCE &&
                    release_fence_fd >= 0 &&
                    packet.resource_id == kTransportResourceId &&
                    packet.generation == kTransportGeneration &&
                    packet.frame_id == frame;
            if (!valid) {
                if (release_fence_fd >= 0) close(release_fence_fd);
                __android_log_print(ANDROID_LOG_ERROR, kProducerLogTag,
                                    "unexpected presenter packet frame=%llu kind=%u",
                                    static_cast<unsigned long long>(frame),
                                    packet.kind);
                return false;
            }
            if (!makeCurrent(pbuffer_)) {
                close(release_fence_fd);
                return false;
            }
            if (!waitNativeFence(release_fence_fd)) {
                ++fence_wait_failures_;
                return false;
            }
            ++release_fences_waited_;
            if (!sendPacket(socket_fd_,
                            makePacket(UDROID_AHB_REUSE_READY,
                                       kTransportResourceId,
                                       kTransportGeneration, frame))) {
                return false;
            }
            ++reuse_ready_sent_;
            ++frame;
            if (!sendFrame(frame)) return false;
            logFrame(frame);
        }
        return true;
    }

    void run() {
        // AOSP's AHardwareBuffer_sendHandleToUnixSocket() calls sendmsg()
        // without MSG_NOSIGNAL; ignore SIGPIPE in this producer process so a
        // disconnected presenter becomes a normal transport error.
        std::signal(SIGPIPE, SIG_IGN);
        bool ok = initialize();
        if (ok) {
            socket_fd_ = connectToListener(socket_path_, stopping_);
            if (socket_fd_ < 0) {
                __android_log_print(ANDROID_LOG_ERROR, kProducerLogTag,
                                    "failed to connect to listener %s",
                                    socket_path_.c_str());
                ok = false;
            } else {
                __android_log_print(ANDROID_LOG_INFO, kProducerLogTag,
                                    "connected socket=%s peerUid=%d", socket_path_.c_str(),
                                    peerUidForSocket(socket_fd_));
            }
        }
        if (ok) ok = runFrames();
        if (socket_fd_ >= 0) {
            close(socket_fd_);
            socket_fd_ = -1;
        }
        teardown();
        if (!ok && !stopping_.load()) {
            __android_log_print(ANDROID_LOG_ERROR, kProducerLogTag,
                                "producer stopped after transport error");
        }
    }

    void teardown() {
        if (display_ == EGL_NO_DISPLAY) return;
        if (makeCurrent(pbuffer_)) {
            if (source_fbo_ != 0) {
                glDeleteFramebuffers(1, &source_fbo_);
                source_fbo_ = 0;
            }
            if (source_texture_ != 0) {
                glDeleteTextures(1, &source_texture_);
                source_texture_ = 0;
            }
            if (pattern_program_ != 0) {
                glDeleteProgram(pattern_program_);
                pattern_program_ = 0;
            }
        }
        if (source_image_ != EGL_NO_IMAGE_KHR && egl_destroy_image_ != nullptr) {
            egl_destroy_image_(display_, source_image_);
            source_image_ = EGL_NO_IMAGE_KHR;
        }
        if (source_buffer_ != nullptr) {
            AHardwareBuffer_release(source_buffer_);
            source_buffer_ = nullptr;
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
    }

    const std::string socket_path_;
    const int output_width_;
    const int output_height_;
    const float scale_;
    const int transform_;
    int source_width_ = 0;
    int source_height_ = 0;
    int logical_width_ = 0;
    int logical_height_ = 0;
    unsigned int source_stride_ = 0;
    std::string renderer_ = "unknown";

    EGLDisplay display_ = EGL_NO_DISPLAY;
    EGLConfig config_ = nullptr;
    EGLContext context_ = EGL_NO_CONTEXT;
    EGLSurface pbuffer_ = EGL_NO_SURFACE;
    AHardwareBuffer *source_buffer_ = nullptr;
    EGLImageKHR source_image_ = EGL_NO_IMAGE_KHR;
    GLuint source_texture_ = 0;
    GLuint source_fbo_ = 0;
    GLuint pattern_program_ = 0;
    int socket_fd_ = -1;

    uint64_t acquire_fences_sent_ = 0;
    uint64_t release_fences_waited_ = 0;
    uint64_t reuse_ready_sent_ = 0;
    uint64_t fence_wait_failures_ = 0;

    PFNEGLCREATEIMAGEKHRPROC egl_create_image_ = nullptr;
    PFNEGLDESTROYIMAGEKHRPROC egl_destroy_image_ = nullptr;
    PFNEGLGETNATIVECLIENTBUFFERANDROIDPROC egl_get_native_client_buffer_ = nullptr;
    PFNGLEGLIMAGETARGETTEXTURE2DOESPROC gl_egl_image_target_texture_ = nullptr;
    PFNEGLCREATESYNCKHRPROC egl_create_sync_ = nullptr;
    PFNEGLDESTROYSYNCKHRPROC egl_destroy_sync_ = nullptr;
    PFNEGLDUPNATIVEFENCEFDANDROIDPROC egl_dup_native_fence_fd_ = nullptr;
    PFNEGLWAITSYNCKHRPROC egl_wait_sync_ = nullptr;

    std::atomic<bool> stopping_{false};
    std::thread thread_;
};

ZeroCopyProbe *fromHandle(jlong handle) {
    return reinterpret_cast<ZeroCopyProbe *>(static_cast<intptr_t>(handle));
}

ZeroCopyProducer *producerFromHandle(jlong handle) {
    return reinterpret_cast<ZeroCopyProducer *>(static_cast<intptr_t>(handle));
}

}  // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_org_randomcoder_udroid_zerocopy_ZeroCopyPresenterProbeView_nativeCreate(
        JNIEnv *env, jobject, jfloat scale, jint transform, jstring socket_path,
        jboolean external_producer) {
    std::string path;
    if (socket_path != nullptr) {
        const char *chars = env->GetStringUTFChars(socket_path, nullptr);
        if (chars != nullptr) {
            path = chars;
            env->ReleaseStringUTFChars(socket_path, chars);
        }
    }
    ZeroCopyProbe *probe = new ZeroCopyProbe(
            scale, transform, std::move(path), external_producer == JNI_TRUE);
    if (!probe->initialize()) {
        delete probe;
        return 0;
    }
    return static_cast<jlong>(reinterpret_cast<intptr_t>(probe));
}

extern "C" JNIEXPORT jlong JNICALL
Java_org_randomcoder_udroid_zerocopy_ZeroCopyProducer_nativeStart(
        JNIEnv *env, jobject, jstring socket_path, jint width, jint height,
        jfloat scale, jint transform) {
    if (socket_path == nullptr) return 0;
    const char *chars = env->GetStringUTFChars(socket_path, nullptr);
    if (chars == nullptr) return 0;
    std::string path(chars);
    env->ReleaseStringUTFChars(socket_path, chars);
    ZeroCopyProducer *producer =
            new ZeroCopyProducer(std::move(path), width, height, scale, transform);
    producer->start();
    return static_cast<jlong>(reinterpret_cast<intptr_t>(producer));
}

extern "C" JNIEXPORT void JNICALL
Java_org_randomcoder_udroid_zerocopy_ZeroCopyProducer_nativeStop(
        JNIEnv *, jobject, jlong handle) {
    delete producerFromHandle(handle);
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
