#pragma once

#include "anland_backend.h"
#include "base/timer.h"
#include "render/egl_renderer.h"
#include "render/egl_render_target.h"
#include <functional>
#include <set>

namespace cutefish {
namespace compositor { class Compositor; struct Output; }
namespace input { class InputManager; }
namespace scene { class Scene; }

namespace backend {
class AnlandOutput {
public:
    AnlandOutput(const char *path, compositor::Compositor &, scene::Scene &,
                 input::InputManager &, compositor::Output &);
    ~AnlandOutput();
    bool start();
    void stop();
    std::function<void()> resized, presented;
    std::function<void(const std::string &, bool)> text;
private:
    void tick();
    void detach();
    bool resize();
    bool drainInput();
    bool draw(const anland_de_target_t &);
    compositor::Compositor &compositor;
    scene::Scene &scene;
    input::InputManager &input;
    compositor::Output &output;
    AnlandBackend backend;
    std::unique_ptr<render::EglRenderer> renderer;
    std::unique_ptr<render::EglRenderTarget> surface;
    base::Timer retry;
    int dataWatch = 0, readyWatch = 0;
    uint64_t frame = 0, pending = 0;
    std::set<uint32_t> keys, buttons;
    std::string payload;
    bool audio = false;
    bool clipboard = false, software = false;
};
}
}
