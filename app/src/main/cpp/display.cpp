#include "audio.h"
#include <android/native_window_jni.h>
#include <jni.h>
#include <sys/eventfd.h>
#include <sys/mman.h>
#include <poll.h>
#include <unistd.h>
#include <memory>
#include <cstring>
extern "C" {
#include "libdisplay_consumer/display_consumer.h"
}

namespace {
// Linear transport for the compositor's ANLAND_SOFTWARE=1 path.
struct Display {
    AudioBridge audio;
    bool attached = false;
    ANativeWindow *window = nullptr;
    display_ctx *consumer = nullptr;
    int cancel = eventfd(0, EFD_NONBLOCK | EFD_CLOEXEC);
    int fd = -1;
    void *pixels = MAP_FAILED;
    size_t bytes = 0;
    int width = 0, height = 0;

    ~Display() {
        disconnect(consumer);
        if (pixels != MAP_FAILED) munmap(pixels, bytes);
        if (fd >= 0) close(fd);
        if (cancel >= 0) close(cancel);
        if (window) ANativeWindow_release(window);
    }

    bool init(const char *path, int refresh) {
        if (!window || cancel < 0) return false;
        width = ANativeWindow_getWidth(window);
        height = ANativeWindow_getHeight(window);
        if (width <= 0 || height <= 0 || width > 8192 || height > 8192) return false;
        if (ANativeWindow_setBuffersGeometry(window, width, height, WINDOW_FORMAT_RGBA_8888))
            return false;
        bytes = size_t(width) * height * 4;
        fd = memfd_create("cutefish-rgba", MFD_CLOEXEC);
        if (fd < 0 || ftruncate(fd, bytes)) return false;
        pixels = mmap(nullptr, bytes, PROT_READ, MAP_SHARED, fd, 0);
        if (pixels == MAP_FAILED || connect_to_deamon(&consumer, path)) return false;
        buf_info info{};
        info.width = width;
        info.height = height;
        info.stride = width * 4;
        info.format = WINDOW_FORMAT_RGBA_8888;
        return !set_screen_info(consumer, width, height, info.format, refresh) &&
               !push_dmabufs(consumer, &fd, &info, 1);
    }

    int next() {
        if (select_dmabuf(consumer, 0) < 0) return -1;
        if (!attached) {
            int channel = dup_display_audio_fd(consumer);
            if (channel >= 0) { audio.attach(channel); attached = true; }
        }
        int fence = -1;
        int rc = wait_render_done_timeout(consumer, cancel, &fence, 60000);
        if (rc <= 0) {
            // Waiting for the producer to collect its descriptors.
            pollfd stop{cancel, POLLIN, 0};
            return rc == 0 && poll(&stop, 1, 16) == 0 ? 0 : -1;
        }
        if (fence >= 0) {
            pollfd watch[] = {{fence, POLLIN, 0}, {cancel, POLLIN, 0}};
            int result = poll(watch, 2, 3000);
            close(fence);
            if (result != 1 || !(watch[0].revents & POLLIN)) return -1;
        }
        ANativeWindow_Buffer out{};
        if (ANativeWindow_lock(window, &out, nullptr)) return -1;
        bool valid = out.width == width && out.height == height && out.stride >= width &&
                     out.format == WINDOW_FORMAT_RGBA_8888;
        if (valid) {
            for (int y = 0; y < height; ++y)
                memcpy(static_cast<uint32_t *>(out.bits) + y * out.stride,
                       static_cast<uint32_t *>(pixels) + y * width, width * 4);
        }
        return !ANativeWindow_unlockAndPost(window) && valid ? 1 : -1;
    }
};
}

extern "C" JNIEXPORT jlong JNICALL
Java_org_cutefish_android_AnlandView_create(JNIEnv *env, jobject, jobject surface,
                                           jstring path, jint refresh) {
    auto display = std::make_unique<Display>();
    display->window = ANativeWindow_fromSurface(env, surface);
    const char *name = env->GetStringUTFChars(path, nullptr);
    if (!name) return 0;
    bool ok = display->init(name, refresh);
    env->ReleaseStringUTFChars(path, name);
    return ok ? reinterpret_cast<jlong>(display.release()) : 0;
}

extern "C" JNIEXPORT jint JNICALL
Java_org_cutefish_android_AnlandView_next(JNIEnv *, jobject, jlong handle) {
    return reinterpret_cast<Display *>(handle)->next();
}

extern "C" JNIEXPORT jboolean JNICALL
Java_org_cutefish_android_AnlandView_acknowledge(JNIEnv *, jobject, jlong handle) {
    return select_dmabuf(reinterpret_cast<Display *>(handle)->consumer, 0) == 0;
}

extern "C" JNIEXPORT void JNICALL
Java_org_cutefish_android_AnlandView_cancel(JNIEnv *, jobject, jlong handle) {
    eventfd_write(reinterpret_cast<Display *>(handle)->cancel, 1);
}

extern "C" JNIEXPORT void JNICALL
Java_org_cutefish_android_AnlandView_destroy(JNIEnv *, jobject, jlong handle) {
    delete reinterpret_cast<Display *>(handle);
}

extern "C" JNIEXPORT void JNICALL
Java_org_cutefish_android_AnlandView_audioMode(JNIEnv *, jobject, jlong handle,
                                               jboolean focus, jboolean mic, jint route) {
    reinterpret_cast<Display *>(handle)->audio.configure(focus, mic, route);
}

extern "C" JNIEXPORT jlong JNICALL
Java_org_cutefish_android_AnlandView_played(JNIEnv *, jobject, jlong handle) {
    return reinterpret_cast<Display *>(handle)->audio.played.load();
}

extern "C" JNIEXPORT void JNICALL
Java_org_cutefish_android_AnlandView_pointer(JNIEnv *, jobject, jlong handle, jfloat x, jfloat y, jint action) {
    auto *ctx = reinterpret_cast<Display *>(handle)->consumer;
    InputEvent event{};
    event.type = INPUT_TYPE_POINTER_MOTION;
    event.pointer_motion = {x, y, 0, 0};
    push_input_event(ctx, &event);
    if (action == 0 || action == 1 || action == 3) {
        event.type = INPUT_TYPE_POINTER_BUTTON;
        event.pointer_button = {272, action == 0};
        push_input_event(ctx, &event);
    }
}

// Touchpad-style relative motion: the compositor forwards dx/dy verbatim.
extern "C" JNIEXPORT void JNICALL
Java_org_cutefish_android_AnlandView_pointerRelative(JNIEnv *, jobject, jlong handle,
                                                     jfloat dx, jfloat dy) {
    auto *ctx = reinterpret_cast<Display *>(handle)->consumer;
    InputEvent event{};
    event.type = INPUT_TYPE_POINTER_RELATIVE;
    event.pointer_motion = {0, 0, dx, dy};
    push_input_event(ctx, &event);
}

extern "C" JNIEXPORT void JNICALL
Java_org_cutefish_android_AnlandView_scroll(JNIEnv *, jobject, jlong handle,
                                           jfloat dx, jfloat dy, jboolean wheel) {
    auto *ctx = reinterpret_cast<Display *>(handle)->consumer;
    InputEvent event{};
    event.type = INPUT_TYPE_POINTER_AXIS;
    event.pointer_axis = {0, dy, wheel ? 1 : 0};
    if (dy != 0) push_input_event(ctx, &event);
    event.pointer_axis = {1, dx, wheel ? 1 : 0};
    if (dx != 0) push_input_event(ctx, &event);
}

extern "C" JNIEXPORT void JNICALL
Java_org_cutefish_android_AnlandView_button(JNIEnv *, jobject, jlong handle,
                                            jint button, jboolean pressed) {
    auto *ctx = reinterpret_cast<Display *>(handle)->consumer;
    InputEvent event{};
    event.type = INPUT_TYPE_POINTER_BUTTON;
    event.pointer_button = {static_cast<uint32_t>(button), pressed};
    push_input_event(ctx, &event);
}

extern "C" JNIEXPORT void JNICALL
Java_org_cutefish_android_AnlandView_key(JNIEnv *, jobject, jlong handle, jint code, jint count) {
    auto *ctx = reinterpret_cast<Display *>(handle)->consumer;
    InputEvent event{};
    event.type = INPUT_TYPE_KEY;
    event.key.keycode = code;
    for (jint i = 0; i < count; ++i) {
        event.key.action = INPUT_ACTION_DOWN;
        push_input_event(ctx, &event);
        event.key.action = INPUT_ACTION_UP;
        push_input_event(ctx, &event);
    }
}

extern "C" JNIEXPORT void JNICALL
Java_org_cutefish_android_AnlandView_keyState(JNIEnv *, jobject, jlong handle,
                                              jint code, jboolean pressed) {
    auto *ctx = reinterpret_cast<Display *>(handle)->consumer;
    InputEvent event{};
    event.type = INPUT_TYPE_KEY;
    event.key.keycode = code;
    event.key.action = pressed ? INPUT_ACTION_DOWN : INPUT_ACTION_UP;
    push_input_event(ctx, &event);
}

// UTF-8 text for the focused window: INPUT_TYPE_TEXT_INPUT carries the raw
// bytes as a payload (the compositor commits them via inputMethod()). The
// daemon/compositor cap payloads at 1 MiB; reject anything larger.
extern "C" JNIEXPORT void JNICALL
Java_org_cutefish_android_AnlandView_text(JNIEnv *env, jobject, jlong handle,
                                          jbyteArray value) {
    auto *ctx = reinterpret_cast<Display *>(handle)->consumer;
    const jsize length = env->GetArrayLength(value);
    if (length <= 0 || size_t(length) > 1024 * 1024) return;
    void *bytes = env->GetPrimitiveArrayCritical(value, nullptr);
    if (!bytes) return;
    InputEvent event{};
    event.type = INPUT_TYPE_TEXT_INPUT;
    event.text_input.size = static_cast<uint32_t>(length);
    push_input_event_with_length(ctx, &event, bytes, size_t(length));
    env->ReleasePrimitiveArrayCritical(value, bytes, JNI_ABORT);
}
