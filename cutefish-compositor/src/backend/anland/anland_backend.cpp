#include "anland_backend.h"
#include <unistd.h>
#include <utility>

namespace cutefish::backend {
AnlandBackend::AnlandBackend(std::string endpoint) : endpoint_(std::move(endpoint)) {}

anland_device *AnlandBackend::device() const
{
    return backend_ ? anland_de_backend_device(backend_.get()) : nullptr;
}

void AnlandBackend::dropSession()
{
    if (backend_) anland_de_backend_drop_session(backend_.get());
}

bool AnlandBackend::connect()
{
    if (!backend_) {
        anland_de_backend_config_t config{};
        config.present.endpoint = endpoint_.c_str();
        config.present.defer_connector = true;
        config.name = "cutefish";
        backend_.reset(anland_de_backend_create(&config));
        if (!backend_) return false;
        anland_layer_desc_t desc{};
        desc.kind = ANLAND_LAYER_NORMAL;
        desc.name = "cutefish-output";
        desc.opacity = 1;
        desc.visible = true;
        if (anland_de_backend_add_window_desc(backend_.get(), 1, &desc, &layer_) != 0) {
            backend_.reset();
            return false;
        }
    }
    if (!anland_device_is_daemon_alive(device())) {
        anland_de_backend_drop_session(backend_.get());
        if (anland_de_backend_reopen(backend_.get(), endpoint_.c_str()) != 0) return false;
    }
    return anland_device_is_connected(device()) || anland_de_backend_reconnect(backend_.get()) == 0;
}

std::optional<AnlandBackend::Events> AnlandBackend::dispatch(int timeoutMs)
{
    if (!backend_) return std::nullopt;
    auto *handle = backend_.get();
    const int result = anland_de_backend_pump(handle, timeoutMs);
    anland_scene_event_t events[ANLAND_SCENE_EVENT_QUEUE];
    size_t count = 0;
    if (anland_de_backend_dispatch(handle, events, ANLAND_SCENE_EVENT_QUEUE, &count))
        return std::nullopt;
    Events out;
    for (size_t i = 0; i < count; ++i) {
        const auto &event = events[i];
        switch (event.type) {
        case ANLAND_SCENE_EVENT_PRESENTED: ++out.presented; break;
        case ANLAND_SCENE_EVENT_COMMIT_DROPPED: ++out.dropped; break;
        case ANLAND_SCENE_EVENT_OUTPUT_CHANGED: out.outputChanged = true; break;
        case ANLAND_SCENE_EVENT_BUFFER_RELEASED:
            if (event.u.released.release_fence_fd >= 0) close(event.u.released.release_fence_fd);
            break;
        case ANLAND_SCENE_EVENT_RENDER_TARGET_READY:
            // Dispatch updates the library cache. Query it after the whole batch
            // so that a newer slot or a disconnect takes precedence.
            break;
        }
    }
    if (!anland_device_is_connected(device())) return std::nullopt;
    anland_de_target_t target{};
    if (result == 0 && !anland_de_backend_get_writable_target(handle, &target))
        out.writable = target;
    return out;
}

bool AnlandBackend::current(const anland_de_target_t &target) const
{
    anland_de_target_t live{};
    return backend_ && !anland_de_backend_get_writable_target(backend_.get(), &live)
        && live.generation == target.generation && live.index == target.index
        && live.width == target.width && live.height == target.height
        && live.format == target.format && live.modifier == target.modifier;
}

bool AnlandBackend::acquire(const anland_de_target_t &target, anland_device_fb_t &fb)
{
    return current(target) && !anland_device_get_drm_fb(device(), target.index, &fb);
}

bool AnlandBackend::submit(const anland_de_target_t &target, int fenceFd)
{
    if (!current(target)) return false;
    anland_layer_state_t state{};
    state.layer_id = layer_;
    state.buffer_id = uint64_t(target.index) + 1;
    state.destination.width = target.width;
    state.destination.height = target.height;
    state.opacity = 1;
    state.visible = true;
    state.acquire_fence_fd = fenceFd;
    return !anland_de_backend_commit(backend_.get(), &state, 1, nullptr)
        && !anland_de_backend_present(backend_.get());
}
}
