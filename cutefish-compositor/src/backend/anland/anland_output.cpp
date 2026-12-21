#include "anland_output.h"
#include <anland_audio.h>
#include "base/event_loop.h"
#include "input/seat.h"
#include "compositor/compositor.h"
#include "compositor/output.h"
#include "core/main_loop.h"
#include "input/input_manager.h"
#include "render/dmabuf.h"
#include "scene/scene.h"
#include "wayland/server_util.h"
#include <GLES3/gl3.h>
#include <drm_fourcc.h>
#include <sys/epoll.h>
#include <sys/stat.h>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <utility>

namespace cutefish::backend {
using namespace std::chrono;
AnlandOutput::AnlandOutput(const char *path, compositor::Compositor &c, scene::Scene &s,
                           input::InputManager &i, compositor::Output &o)
    : compositor(c), scene(s), input(i), output(o), backend(path), retry(core::mainLoop())
{
    auto mode = std::getenv("ANLAND_SOFTWARE");
    software = mode && std::string_view(mode) == "1";
    retry.setSingleShot(true);
    retry.onTimeout = [this] { tick(); };
}

AnlandOutput::~AnlandOutput()
{
    stop();
    if (surface) renderer->releaseTarget(surface.get());
}

bool AnlandOutput::start()
{
    renderer = render::EglRenderer::createSurfaceless();
    if (!renderer) return false;
    backend.connect();
    if (!backend.device()) return false;
    auto deadline = steady_clock::now() + seconds(5);
    int status;
    do {
        auto remaining = duration_cast<milliseconds>(deadline - steady_clock::now()).count();
        if (remaining <= 0) return false;
        status = anland_device_wait_screen_info(backend.device(), int(remaining));
    } while (!status);
    if (status < 0) return false;
    anland_device_set_pre_release_cb(backend.device(), [](void *p) {
        static_cast<AnlandOutput *>(p)->detach();
    }, this);
    input.seat()->setHasTouch(true);
    output.model = "Anland";
    // No physical dimensions in screen_info. Negative values invalidate the display snapshot.
    output.physicalSizeMm = base::Size(0, 0);
    output.preferred = true;
    if (!resize()) return false;
    auto enabled = std::getenv("ANLAND_AUDIO");
    if (enabled && std::string_view(enabled) == "1") {
        audio = anland_audio_start() == 0;
        if (!audio) std::fputs("Anland: PipeWire unavailable, continuing without audio\n", stderr);
    }
    retry.start();
    return true;
}

void AnlandOutput::detach()
{
    if (audio) anland_audio_set_fd(-1);
    if (dataWatch) core::mainLoop()->unwatch(std::exchange(dataWatch, 0));
    if (readyWatch) core::mainLoop()->unwatch(std::exchange(readyWatch, 0));
    if (pending) compositor.frameDiscarded(std::exchange(pending, 0));
    auto now = steady_clock::now();
    for (auto key : keys) input.onKey(now, key, false);
    for (auto button : buttons) input.onPointerButton(now, button, false);
    input.onTouchCancel(now);
    keys.clear();
    buttons.clear();
    payload.clear();
}

void AnlandOutput::stop()
{
    retry.stop();
    if (backend.device()) anland_device_set_pre_release_cb(backend.device(), nullptr, nullptr);
    if (dataWatch || readyWatch || pending) detach();
    if (std::exchange(audio, false)) anland_audio_stop();
}

bool AnlandOutput::resize()
{
    anland_device_output_t mode{};
    if (anland_device_get_outputs(backend.device(), &mode, 1) != 1 ||
        !mode.width || !mode.height || mode.width > 8192 || mode.height > 8192) return false;
    base::Size size(int(mode.width), int(mode.height));
    int refresh = mode.refresh_mhz >= 1000 && mode.refresh_mhz <= 500000 ? mode.refresh_mhz : 60000;
    if (surface && size == output.pixelSize && refresh == output.refreshMilliHz) return true;
    auto next = render::EglRenderTarget::createPbuffer(renderer->eglDisplay(), renderer->eglConfig(), size);
    if (!next) return false;
    if (surface) renderer->releaseTarget(surface.get());
    surface = std::move(next);
    output.pixelSize = size;
    output.refreshMilliHz = refresh;
    resized();
    return true;
}

void AnlandOutput::tick()
{
    auto recover = [this] {
        backend.dropSession();
        if (readyWatch || dataWatch || pending) detach();
        retry.start(milliseconds(150));
    };
    if (!backend.connect()) {
        backend.dispatch(0); // Drain retirement events before the next handshake.
        retry.start(milliseconds(150));
        return;
    }
    if (!readyWatch) {
        if (!resize()) return recover();
        auto watch = [this](int fd) {
            return core::mainLoop()->watch(fd, EPOLLIN, [this](uint32_t) { tick(); });
        };
        if (audio) anland_audio_set_fd(anland_device_audio_fd(backend.device()));
        readyWatch = watch(anland_device_buffer_ready_fd(backend.device()));
        dataWatch = watch(anland_device_data_fd(backend.device()));
    }
    auto batch = backend.dispatch(0);
    if (!batch || !drainInput()) return recover();
    if (batch->outputChanged && !resize()) return recover();
    if (pending && batch->dropped) compositor.frameDiscarded(std::exchange(pending, 0));
    if (pending && batch->presented) {
        compositor.frameDrawn(wayland::nowInMilliseconds(), std::exchange(pending, 0));
        presented();
    }
    if (!pending && batch->writable && !draw(*batch->writable)) return recover();
    // Recover a lost control channel or retry a release even without an fd edge.
    retry.start(milliseconds(250));
}

bool AnlandOutput::draw(const anland_de_target_t &target)
{
    anland_device_fb_t fb{};
    if (!backend.acquire(target, fb)) return false;
    render::DmaBufAttributes attributes;
    attributes.planes.push_back({ScopedFd(fb.fd), fb.offset, fb.stride});
    attributes.format = fb.format;
    attributes.modifier = fb.modifier;
    attributes.size = output.pixelSize;
    if (fb.width != unsigned(output.pixelSize.width()) || fb.height != unsigned(output.pixelSize.height()))
        return false;
    auto &r = *renderer;
    r.frameTime = duration<double, std::milli>(steady_clock::now().time_since_epoch()).count();
    r.framePeriod = 1000000.0 / output.refreshMilliHz;
    compositor.frameStarted(r.frameTime);
    render::OutputRenderContext context;
    context.outputId = output.name;
    context.logicalViewport = base::Rect(output.logicalSize());
    context.nativeTargetSize = output.pixelSize;
    context.scale = output.scale.value();
    context.frame = ++frame;
    r.setRasterScale(context.scale);
    r.setOutputContext(context);
    if (!r.beginFrame(surface.get())) return false;
    compositor.updateTextures(r);
    bool ok = false;
    if (software) {
        // Explicit linear RGBA transport. Never write into a tiled GPU allocation.
        struct stat st{};
        const uint64_t end = uint64_t(fb.offset) + uint64_t(fb.stride) * fb.height;
        if (fb.format == DRM_FORMAT_ABGR8888 && !fb.modifier && fb.stride >= fb.width * 4 &&
            !fstat(fb.fd, &st) && S_ISREG(st.st_mode) && st.st_size >= 0 && uint64_t(st.st_size) >= end) {
            scene.render(r);
            std::vector<uint32_t> pixels(size_t(fb.width) * fb.height);
            glReadPixels(0, 0, fb.width, fb.height, GL_RGBA, GL_UNSIGNED_BYTE, pixels.data());
            ok = glGetError() == GL_NO_ERROR;
            for (unsigned y = 0; ok && y < fb.height; ++y) {
                auto *line = pixels.data() + size_t(fb.height - y - 1) * fb.width;
                ok = pwrite(fb.fd, line, fb.width * 4, fb.offset + off_t(y) * fb.stride) == fb.width * 4;
            }
        }
    } else {
        ok = r.renderToExternalDmaBuf(context, output.pixelSize, attributes, [&] { scene.render(r); });
        if (ok) glFinish(); // Synchronous completion before handing off without an acquire fence.
    }
    if (!r.endFrame() || !ok || !backend.submit(target, -1)) return false;
    pending = frame;
    compositor.frameSubmitted(frame);
    return true;
}

bool AnlandOutput::drainInput()
{
    auto *device = backend.device();
    for (int i = 0; i < 128; ++i) {
        if (!payload.empty()) {
            int rc = anland_device_read_input(device, payload.data(), payload.size(), 0);
            if (rc <= 0) return rc == 0;
            text(payload, clipboard);
            payload.clear();
        }
        anland_device_input_t e{};
        int rc = anland_device_poll_input(device, &e, 0);
        if (rc <= 0) return rc == 0;
        auto now = steady_clock::now();
        auto scale = output.scale.value();
        switch (e.type) {
        case ANLAND_DEVICE_IN_PTR_MOTION:
            if (std::isfinite(e.pointer_motion.x) && std::isfinite(e.pointer_motion.y))
                input.onPointerMotionLogical(now, {e.pointer_motion.x / scale, e.pointer_motion.y / scale});
            break;
        case ANLAND_DEVICE_IN_POINTER_RELATIVE:
            if (std::isfinite(e.pointer_motion.dx) && std::isfinite(e.pointer_motion.dy))
                input.onPointerMotion(now, {e.pointer_motion.dx, e.pointer_motion.dy});
            break;
        case ANLAND_DEVICE_IN_PTR_BUTTON:
            if (e.pointer_button.pressed) buttons.insert(e.pointer_button.button);
            else buttons.erase(e.pointer_button.button);
            input.onPointerButton(now, e.pointer_button.button, e.pointer_button.pressed);
            break;
        case ANLAND_DEVICE_IN_PTR_AXIS: {
            auto v = e.pointer_axis.value;
            if (std::isfinite(v)) input.onPointerAxis(now, {e.pointer_axis.axis ? v : 0,
                e.pointer_axis.axis ? 0 : v}, e.pointer_axis.discrete != 0);
            break;
        }
        case ANLAND_DEVICE_IN_KEY: {
            if (e.key.keycode < 0 || e.key.keycode > 0x2ff) break;
            bool down = e.key.action == ANLAND_DEVICE_ACTION_DOWN;
            if (down) keys.insert(e.key.keycode);
            else keys.erase(e.key.keycode);
            input.onKey(now, e.key.keycode, down);
            break;
        }
        case ANLAND_DEVICE_IN_TOUCH: {
            if (!std::isfinite(e.touch.x) || !std::isfinite(e.touch.y)) break;
            base::PointF pos(e.touch.x / output.pixelSize.width(), e.touch.y / output.pixelSize.height());
            auto id = e.touch.pointer_id;
            if (e.touch.action == ANLAND_DEVICE_ACTION_DOWN) input.onTouchDown(now, id, pos);
            if (e.touch.action == ANLAND_DEVICE_ACTION_MOVE) input.onTouchMotion(now, id, pos);
            if (e.touch.action == ANLAND_DEVICE_ACTION_UP) input.onTouchUp(now, id);
            break;
        }
        case ANLAND_DEVICE_IN_TOUCH_FRAME: input.onTouchFrame(now); break;
        case ANLAND_DEVICE_IN_DISPLAY_REFRESH:
            if (e.display.refresh_mhz >= 1000 && e.display.refresh_mhz <= 500000) {
                output.refreshMilliHz = e.display.refresh_mhz;
                resized();
            }
            break;
        case ANLAND_DEVICE_IN_TEXT_INPUT:
        case ANLAND_DEVICE_IN_CLIPBOARD: {
            clipboard = e.type == ANLAND_DEVICE_IN_CLIPBOARD;
            auto size = clipboard ? e.clipboard.size : e.text_input.size;
            if (size > ANLAND_DEVICE_MAX_PAYLOAD_SIZE) return false;
            payload.resize(size);
            break;
        }
        case ANLAND_DEVICE_IN_RESOURCE:
            // No resource requests have been made. Reject unsolicited fd payloads.
            return false;
        }
    }
    return true;
}
}
