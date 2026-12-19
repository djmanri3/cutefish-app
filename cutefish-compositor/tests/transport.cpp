#include "anland_backend.h"
extern "C" {
#include "libdisplay_consumer/display_consumer.h"
#include "libdisplay_daemon/display_daemon.h"
}
#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <sys/eventfd.h>
#include <sys/mman.h>
#include <thread>
#include <unistd.h>

#define CHECK(condition) do { if (!(condition)) { \
    fprintf(stderr, "line %d: %s failed\n", __LINE__, #condition); return __LINE__; \
} } while (0)

struct Fd {
    int value;
    ~Fd() { if (value >= 0) close(value); }
};

static int exercise(const std::string &path)
{
    display_ctx *consumer = nullptr;
    CHECK(connect_to_deamon(&consumer, path.c_str()) == 0);
    std::unique_ptr<display_ctx, decltype(&disconnect)> guard(consumer, disconnect);
    CHECK(set_screen_info(consumer, 640, 480, 1, 60000) == 0);
    int buffer = memfd_create("transport", MFD_CLOEXEC);
    Fd bufferOwner{buffer};
    CHECK(buffer >= 0 && ftruncate(buffer, 640 * 480 * 4) == 0);
    buf_info info{.stride = 2560, .width = 640, .height = 480, .format = 1};
    CHECK(push_dmabufs(consumer, &buffer, &info, 1) == 0);
    {
        cutefish::backend::AnlandBackend backend(path);
        auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(5);
        while (!backend.connect()) {
            CHECK(std::chrono::steady_clock::now() < deadline);
            CHECK(select_dmabuf(consumer, 0) == 0);
            std::this_thread::yield();
        }
        CHECK(select_dmabuf(consumer, 0) == 0);
        auto ready = backend.dispatch(100);
        CHECK(ready && ready->writable && !ready->presented);
        auto target = *ready->writable;
        CHECK(target.width == 640 && target.height == 480);
        auto stale = target;
        ++stale.generation;
        anland_device_fb_t fb{};
        CHECK(!backend.acquire(stale, fb) && !backend.submit(stale, -1));
        CHECK(backend.acquire(target, fb));
        Fd fbOwner{fb.fd};
        CHECK(fb.stride == 2560);
        CHECK(pwrite(fb.fd, "test", 4, 0) == 4);

        int fence = eventfd(1, EFD_CLOEXEC);
        Fd fenceOwner{fence};
        CHECK(fence >= 0 && backend.submit(target, fence));

        CHECK(!backend.submit(target, -1));
        int received = -1;
        CHECK(wait_render_done(consumer, -1, &received) == 1 && received >= 0);
        Fd receivedOwner{received};
        eventfd_t value;
        CHECK(eventfd_read(received, &value) == 0 && value == 1);

        char bytes[4];
        CHECK(pread(buffer, bytes, 4, 0) == 4 && std::string(bytes, 4) == "test");
        auto pending = backend.dispatch(0);
        CHECK(pending && !pending->presented);
        CHECK(select_dmabuf(consumer, 0) == 0);
        auto done = backend.dispatch(100);
        CHECK(done && done->presented == 1 && !done->dropped);
    }
    return 0;
}

#ifdef __ANDROID__
#include <jni.h>
extern "C" JNIEXPORT jint JNICALL
Java_org_cutefish_android_SessionService_checkTransport(JNIEnv *env, jobject, jstring socket)
{
    const char *chars = env->GetStringUTFChars(socket, nullptr);
    if (!chars) return -1;
    std::string path(chars);
    env->ReleaseStringUTFChars(socket, chars);
    return exercise(path);
}
#else
int main()
{
    char dir[] = "transport-XXXXXX";
    CHECK(mkdtemp(dir));
    auto path = std::string(dir) + "/display.sock";
    daemon_ctx *daemon = nullptr;
    CHECK(daemon_create(&daemon, path.c_str()) == 0);
    std::thread worker(daemon_run, daemon);
    int result = exercise(path);
    daemon_stop(daemon);
    worker.join();
    daemon_destroy(daemon);
    CHECK(rmdir(dir) == 0);
    return result;
}
#endif
