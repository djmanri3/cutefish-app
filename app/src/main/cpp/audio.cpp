#include "audio.h"
#include "common/protocol.h"
#include <aaudio/AAudio.h>
#include <android/log.h>
#include <jni.h>
#include <sys/socket.h>
#include <poll.h>
#include <unistd.h>
#include <chrono>
#include <cstring>
#include <cerrno>

std::atomic<int> g_audio_channels{0};

namespace {
using namespace std::chrono;
struct Stream {
    AAudioStream *p = nullptr;
    void close() {
        if (p) AAudioStream_close(p);
        p = nullptr;
    }
    ~Stream() { close(); }
    bool open(int fd, bool input) {
        AAudioStreamBuilder *builder = nullptr;
        if (AAudio_createStreamBuilder(&builder) != AAUDIO_OK) return false;
        AAudioStreamBuilder_setDirection(builder, input ? AAUDIO_DIRECTION_INPUT : AAUDIO_DIRECTION_OUTPUT);
        AAudioStreamBuilder_setFormat(builder, AAUDIO_FORMAT_PCM_I16);
        AAudioStreamBuilder_setChannelCount(builder, input ? 1 : 2);
        // The bridge writes PCM in blocking batches. A regular shared stream uses
        // Android's mixer and avoids device-specific MMAP playback failures.
        AAudioStreamBuilder_setSharingMode(builder, AAUDIO_SHARING_MODE_SHARED);
        AAudioStreamBuilder_setPerformanceMode(builder, input ? AAUDIO_PERFORMANCE_MODE_LOW_LATENCY
                                                       : AAUDIO_PERFORMANCE_MODE_NONE);
        auto result = AAudioStreamBuilder_openStream(builder, &p);
        AAudioStreamBuilder_delete(builder);
        if (result != AAUDIO_OK) return false;
        struct { audio_msg h; audio_format f; } packet{
            {AUDIO_MSG_FORMAT, sizeof(audio_format)},
            {unsigned(AAudioStream_getSampleRate(p)), unsigned(AAudioStream_getChannelCount(p)),
             AUDIO_FORMAT_S16LE, unsigned(input ? AUDIO_ROLE_CAPTURE : AUDIO_ROLE_PLAYBACK),
             unsigned(AAudioStream_getFramesPerBurst(p))}};
        if (AAudioStream_getFormat(p) != AAUDIO_FORMAT_PCM_I16 ||
            packet.f.channels != (input ? 1u : 2u) ||
            send(fd, &packet, sizeof(packet), MSG_NOSIGNAL | MSG_DONTWAIT) != sizeof(packet) ||
            AAudioStream_requestStart(p) != AAUDIO_OK) {
            close();
            return false;
        }
        __android_log_print(ANDROID_LOG_INFO, "Cutefish", "AAudio %s S16LE %u Hz x%u burst=%u device=%d",
            input ? "input" : "output", packet.f.rate, packet.f.channels, packet.f.quantum,
            AAudioStream_getDeviceId(p));
        return true;
    }
};
}

void AudioBridge::attach(int ownedFd) {
    if (ownedFd < 0) return;
    if (worker.joinable()) { close(ownedFd); return; }
    g_audio_channels++;
    worker = std::thread(&AudioBridge::run, this, ownedFd);
}

AudioBridge::~AudioBridge() {
    stop = true;
    if (worker.joinable()) worker.join();
}

void AudioBridge::configure(bool focus, bool mic, int route) {
    config = (unsigned(route) << 2) | (mic ? 2 : 0) | (focus ? 1 : 0);
}

void AudioBridge::run(int fd) {
    Stream out, in;
    unsigned previous = 0;
#ifndef NDEBUG
    bool reportedSignal = false;
#endif
    steady_clock::time_point retry{};
    struct { audio_msg header; int16_t pcm[960]; } capture{};
    alignas(4) unsigned char packet[65536];
    while (!stop) {
        unsigned mode = config;
        if (previous != mode) {
            in.close();
            out.close();
            previous = mode;
            retry = {};
        }
        if (out.p && AAudioStream_getState(out.p) == AAUDIO_STREAM_STATE_DISCONNECTED) out.close();
        if (in.p && AAudioStream_getState(in.p) == AAUDIO_STREAM_STATE_DISCONNECTED) in.close();
        if ((mode & 1) && steady_clock::now() >= retry) {
            if (!out.p) out.open(fd, false);
            if ((mode & 2) && !in.p) in.open(fd, true);
            retry = steady_clock::now() + milliseconds(300);
        }
        pollfd watch{fd, POLLIN, 0};
        int ready = poll(&watch, 1, in.p ? 4 : 15);
        if (ready < 0 && errno == EINTR) continue;
        if (ready < 0 || (watch.revents & (POLLERR | POLLHUP | POLLNVAL))) break;
        if (in.p && mode == config) {
            auto frames = AAudioStream_read(in.p, capture.pcm, 960, 0);
            if (frames < 0) in.close();
            if (frames > 0 && mode == config && !stop) {
                capture.header = {AUDIO_MSG_PCM, unsigned(frames)*2};
                send(fd, &capture, sizeof(audio_msg)+capture.header.size, MSG_DONTWAIT | MSG_NOSIGNAL);
            }
        }
        if (ready) {
            ssize_t n = recv(fd, packet, sizeof(packet), MSG_DONTWAIT | MSG_TRUNC);
            if (!n) break;
            if (!out.p || n < ssize_t(sizeof(audio_msg)) || n > ssize_t(sizeof(packet))) continue;
            audio_msg h;
            memcpy(&h, packet, sizeof(h));
            if (h.type != AUDIO_MSG_PCM || h.size != n-sizeof(h) || h.size%4) continue;
            unsigned offset = 0;
            while (offset < h.size && !stop && mode == config) {
                int frames = AAudioStream_write(out.p, packet+sizeof(h)+offset,
                    (h.size-offset)/4, 10000000);
                if (frames < 0) out.close();
                if (frames <= 0) break;
#ifndef NDEBUG
                if (!reportedSignal) {
                    auto *pcm = reinterpret_cast<const int16_t *>(packet + sizeof(h) + offset);
                    for (int i = 0; i < frames * 2; ++i) {
                        if (pcm[i] == 0) continue;
                        __android_log_print(ANDROID_LOG_INFO, "Cutefish", "AAudio accepted non-silent desktop PCM");
                        reportedSignal = true;
                        break;
                    }
                }
#endif
                offset += frames*4;
            }
        }
        if (out.p) played = AAudioStream_getFramesRead(out.p);
    }
    g_audio_channels--;
    close(fd);
}

extern "C" JNIEXPORT jint JNICALL
Java_org_cutefish_android_SessionService_audioChannels(JNIEnv *, jclass) {
    return g_audio_channels.load();
}

extern "C" JNIEXPORT jboolean JNICALL
Java_org_cutefish_android_SessionService_audioProbe(JNIEnv *, jclass) {
    // Silent AAudio capability probe. Does not touch the anland daemon, does not
    // request audio focus and is inaudible: it opens the same shared output
    // stream, waits for the STARTED state (polling, no fixed sleep), writes
    // one silent burst so the device actually consumes audio, then closes.
    AAudioStreamBuilder *builder = nullptr;
    if (AAudio_createStreamBuilder(&builder) != AAUDIO_OK) return JNI_FALSE;
    AAudioStreamBuilder_setDirection(builder, AAUDIO_DIRECTION_OUTPUT);
    AAudioStreamBuilder_setFormat(builder, AAUDIO_FORMAT_PCM_I16);
    AAudioStreamBuilder_setChannelCount(builder, 2);
    AAudioStreamBuilder_setSharingMode(builder, AAUDIO_SHARING_MODE_SHARED);
    AAudioStreamBuilder_setPerformanceMode(builder, AAUDIO_PERFORMANCE_MODE_NONE);
    AAudioStream *stream = nullptr;
    auto openResult = AAudioStreamBuilder_openStream(builder, &stream);
    AAudioStreamBuilder_delete(builder);
    if (openResult != AAUDIO_OK || !stream) {
        __android_log_print(ANDROID_LOG_WARN, "Cutefish", "audio probe: open failed (%d)", (int)openResult);
        return JNI_FALSE;
    }
    bool ok = false;
    if (AAudioStream_requestStart(stream) == AAUDIO_OK) {
        // A blocking output stream can remain STARTING until its first write.
        int16_t silence[960 * 2] = {};
        ok = AAudioStream_write(stream, silence, 960, 2000000000LL) > 0;
    }
    AAudioStream_close(stream);
    __android_log_print(ANDROID_LOG_INFO, "Cutefish", "audio probe: %s", ok ? "OK" : "FAILED");
    return ok ? JNI_TRUE : JNI_FALSE;
}
