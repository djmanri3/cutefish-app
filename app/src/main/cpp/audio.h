#pragma once
#include <atomic>
#include <thread>

// Number of live AudioBridge consumers currently attached (0 or 1 in practice).
// Reported to Kotlin via Java_org_cutefish_android_SessionService_audioChannels.
extern std::atomic<int> g_audio_channels;

class AudioBridge {
public:
    ~AudioBridge();
    void attach(int ownedFd);
    void configure(bool focus, bool mic, int route);
    std::atomic<long long> played{0};
private:
    void run(int fd);
    std::thread worker;
    std::atomic<bool> stop{false};
    std::atomic<unsigned> config{0};
};
