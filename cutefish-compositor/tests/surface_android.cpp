#include "anland_backend.h"
#include <jni.h>
#include <android/log.h>
#include <EGL/egl.h>
#include <GLES2/gl2.h>
#include <chrono>
#include <sys/mman.h>
#include <unistd.h>
#include <thread>
#include "common/protocol.h"
#include <sys/socket.h>
#include <poll.h>
#include <cmath>
#include <algorithm>

namespace {
bool tone(int fd, bool capture) {
    pollfd watch{fd, POLLIN, 0};
    struct { audio_msg h; audio_format f; } format{};
    if (fd < 0 || poll(&watch, 1, 2000) != 1 ||
        recv(fd, &format, sizeof(format), MSG_TRUNC) != sizeof(format) ||
        format.h.type != AUDIO_MSG_FORMAT || format.h.size != sizeof(audio_format) ||
        format.f.role != AUDIO_ROLE_PLAYBACK || format.f.format != AUDIO_FORMAT_S16LE ||
        format.f.channels != 2 || format.f.rate < 8000 || format.f.rate > 192000) return false;
    struct { audio_msg h; int16_t pcm[480*2]; } packet{{AUDIO_MSG_PCM, 1920}, {}};
    for (int n = 0; n < 24; ++n) {
        for (int i = 0; i < 480; ++i) {
            int t = n*480+i;
            double fade = std::clamp(std::min(t, 9600-t)/480., 0., 1.);
            packet.pcm[i*2] = packet.pcm[i*2+1] =
                int16_t(12000*fade*std::sin(2*M_PI*440*t/format.f.rate));
        }
        if (send(fd, &packet, sizeof(packet), MSG_NOSIGNAL | MSG_DONTWAIT) != sizeof(packet))
            return false;
    }
    if (capture) {
        // Discard the microphone samples immediately. Only check framing.
        if (poll(&watch, 1, 1500) != 1 ||
            recv(fd, &format, sizeof(format), MSG_TRUNC) != sizeof(format) ||
            format.h.type != AUDIO_MSG_FORMAT || format.h.size != sizeof(audio_format) ||
            format.f.role != AUDIO_ROLE_CAPTURE || format.f.channels != 1 ||
            format.f.format != AUDIO_FORMAT_S16LE) return false;
        audio_msg header{};
        if (poll(&watch, 1, 1500) != 1) return false;
        auto bytes = recv(fd, &header, sizeof(header), MSG_TRUNC);
        if (bytes != ssize_t(sizeof(header)+header.size) ||
            header.type != AUDIO_MSG_PCM || !header.size || header.size%2) return false;
        __android_log_print(ANDROID_LOG_INFO, "Cutefish", "AAudio microphone PCM received");
    }
    return true;
}

struct Probe {
    EGLDisplay display = EGL_NO_DISPLAY;
    EGLSurface surface = EGL_NO_SURFACE;
    EGLContext context = EGL_NO_CONTEXT;
    ~Probe() {
        if (display == EGL_NO_DISPLAY) return;
        eglMakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
        if (surface != EGL_NO_SURFACE) eglDestroySurface(display, surface);
        if (context != EGL_NO_CONTEXT) eglDestroyContext(display, context);
        eglTerminate(display);
        eglReleaseThread();
    }

    bool paint(int width, int height, void *pixels) {
        display = eglGetDisplay(EGL_DEFAULT_DISPLAY);
        if (!eglInitialize(display, nullptr, nullptr)) return false;
        const EGLint criteria[] = {EGL_SURFACE_TYPE, EGL_PBUFFER_BIT,
            EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT, EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8,
            EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8, EGL_NONE};
        EGLConfig config;
        EGLint count;
        if (!eglChooseConfig(display, criteria, &config, 1, &count) || !count) return false;
        const EGLint options[] = {EGL_CONTEXT_CLIENT_VERSION, 2, EGL_NONE};
        context = eglCreateContext(display, config, EGL_NO_CONTEXT, options);
        const EGLint size[] = {EGL_WIDTH, width, EGL_HEIGHT, height, EGL_NONE};
        surface = eglCreatePbufferSurface(display, config, size);
        if (!eglMakeCurrent(display, surface, surface, context)) return false;
        __android_log_print(ANDROID_LOG_INFO, "Cutefish", "EGL %s %dx%d",
                            glGetString(GL_RENDERER), width, height);
        glEnable(GL_SCISSOR_TEST);
        constexpr unsigned colors[] = {0x2744be, 0x3798ec, 0x37d4c0, 0xffc15c};
        for (int i = 0; i < 4; ++i) {
            glScissor(i * width / 4, 0, (i + 1) * width / 4 - i * width / 4, height);
            auto rgb = colors[i];
            glClearColor((rgb >> 16) / 255.f, ((rgb >> 8) & 255) / 255.f, (rgb & 255) / 255.f, 1);
            glClear(GL_COLOR_BUFFER_BIT);
        }
        glReadPixels(0, 0, width, height, GL_RGBA, GL_UNSIGNED_BYTE, pixels);
        return glGetError() == GL_NO_ERROR;
    }
};
}

extern "C" JNIEXPORT jboolean JNICALL
Java_org_cutefish_android_AnlandView_testFrame(JNIEnv *env, jobject, jstring socket, jboolean sound, jboolean capture) {
    const char *path = env->GetStringUTFChars(socket, nullptr);
    if (!path) return false;
    cutefish::backend::AnlandBackend backend(path);
    env->ReleaseStringUTFChars(socket, path);
    using namespace std::chrono;
    auto deadline = steady_clock::now() + seconds(5);
    while (steady_clock::now() < deadline) {
        if (!backend.connect()) {
            std::this_thread::sleep_for(milliseconds(5));
            continue;
        }
        auto events = backend.dispatch(100);
        if (!events || !events->writable) continue;
        auto target = *events->writable;
        anland_device_fb_t fb{};
        if (!backend.acquire(target, fb)) return false;
        size_t bytes = size_t(fb.height) * fb.stride;
        void *pixels = mmap(nullptr, bytes, PROT_READ | PROT_WRITE, MAP_SHARED, fb.fd, 0);
        close(fb.fd);
        if (pixels == MAP_FAILED) return false;
        bool ok = fb.stride == fb.width * 4 && Probe().paint(fb.width, fb.height, pixels);
        munmap(pixels, bytes);
        if (sound && !tone(anland_device_audio_fd(backend.device()), capture)) return false;
        if (!ok || !backend.submit(target, -1)) return false;
        auto ack = backend.dispatch(3000);
        if (!ack || ack->presented != 1 || ack->dropped) return false;
        __android_log_print(ANDROID_LOG_INFO, "Cutefish", "Surface PRESENTED");
        return true;
    }
    return false;
}
