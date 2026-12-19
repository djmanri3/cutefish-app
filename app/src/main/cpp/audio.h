#pragma once
#include <atomic>
#include <thread>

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
