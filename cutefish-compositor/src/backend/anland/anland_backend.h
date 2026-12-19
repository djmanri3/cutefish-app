#pragma once

#include <anland_de_backend.h>
#include <memory>
#include <optional>
#include <string>

namespace cutefish::backend {

// Single event-loop owner. The renderer borrows the framebuffer during paint.
class AnlandBackend {
public:
    explicit AnlandBackend(std::string endpoint);
    bool connect();
    void dropSession();
    struct Events {
        unsigned presented = 0;
        unsigned dropped = 0;
        bool outputChanged = false;
        std::optional<anland_de_target_t> writable;
    };
    std::optional<Events> dispatch(int timeoutMs);
    // Caller owns fb.fd on success.
    bool acquire(const anland_de_target_t &target, anland_device_fb_t &fb);
    // Fence is borrowed. Success means submitted, not yet displayed.
    bool submit(const anland_de_target_t &target, int fenceFd);
    anland_device *device() const;

private:
    bool current(const anland_de_target_t &target) const;
    std::string endpoint_;
    std::unique_ptr<anland_de_backend, decltype(&anland_de_backend_destroy)>
        backend_{nullptr, anland_de_backend_destroy};
    uint64_t layer_ = 0;
};
}
