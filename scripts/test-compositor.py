"""Run a private Cutefish session and inspect the consumer output."""
import ctypes as c
from contextlib import ExitStack
import os
from pathlib import Path
import struct
import socket
import subprocess as sp
import sys
import tempfile
import time
from PIL import Image

if __name__ == '__main__' and '--isolated' not in sys.argv:
    os.execvp('dbus-run-session', ['dbus-run-session', '--', sys.executable, __file__, '--isolated', *sys.argv[1:]])

root = Path(__file__).resolve().parents[1]
build = root / 'build/compositor'
lib = build / 'anland-adapter/anland'
consumer = c.CDLL(str(lib / 'libdisplay_consumer.so'))
children = []
arm = os.environ.get("TEST_ARM64") == "1"


def compositor_command():
    if not arm:
        return [build / 'cutefish-compositor']
    target = root / 'build/compositor-arm64'
    sysroot = root / 'build/arm-sysroot'
    producer = target / 'anland-adapter/anland/libdisplay_producer'
    # Softpipe avoids emulating LLVM's runtime code generator.
    return ['qemu-aarch64', '-L', sysroot, '-E', 'GALLIUM_DRIVER=softpipe',
            '-E', 'DBUS_SESSION_BUS_ADDRESS=' + os.environ['DBUS_SYSTEM_BUS_ADDRESS'],
            '-E', f'LD_LIBRARY_PATH={producer}:/usr/lib/aarch64-linux-gnu',
            '-E', 'LIBGL_DRIVERS_PATH=/usr/lib/aarch64-linux-gnu/dri',
            target / 'cutefish-compositor']


def launch(*args):
    child = sp.Popen(args)
    children.append(child)
    return child


def test_input(ctx, width, height):
    runtime = Path(os.environ['XDG_RUNTIME_DIR'])
    client = sp.Popen([sys.executable, root / 'scripts/wayland-probe.py'],
                      env=dict(os.environ, GDK_BACKEND='wayland', GSK_RENDERER='cairo',
                               GTK_IM_MODULE='wayland', GTK_A11Y='none'))
    try:
        def wait(name, expected=None):
            path = runtime / name
            deadline = time.monotonic() + 6
            while not path.exists() or (expected and path.read_text() != expected):
                assert client.poll() is None and time.monotonic() < deadline, (name, path.read_text() if path.exists() else '')
                assert consumer.select_dmabuf(ctx, 0) == 0
                fence = c.c_int(-1)
                assert consumer.wait_render_done(ctx, -1, c.byref(fence)) == 1
                if fence.value >= 0:
                    os.close(fence.value)
            print('Wayland client:', name, path.read_text(), flush=True)

        def send(event):
            assert consumer.push_input_event(ctx, event.ljust(20, b'\0')) == 0

        def content(kind, value):
            payload = value.encode()
            header = struct.pack('=II', kind, len(payload)).ljust(20, b'\0')
            assert consumer.push_input_event_with_length(ctx, header, payload, len(payload)) == 0

        wait('focused')
        send(struct.pack('=Iffff', 3, width / 2, height / 2, 0, 0))
        for pressed in (1, 0):
            send(struct.pack('=IIi', 4, 272, pressed))
        wait('clicked')
        for action in (0, 1):
            send(struct.pack('=Iii', 2, action, 30))
        wait('entry', 'a')
        content(9, 'ñ')
        wait('entry', 'añ')
        content(8, 'Anland ✓')
        wait('clipboard', 'Anland ✓')
        for action in (0, 2, 1):
            send(struct.pack('=Iiffi', 1, action, width / 2 + action, height / 2, 3))
            send(struct.pack('=I', 6))
        wait('touched')
    finally:
        client.terminate()
        client.wait(timeout=5)


def display(width, height, probe=False):
    ctx = c.c_void_p()
    assert consumer.connect_to_deamon(c.byref(ctx), os.fsencode(os.environ['ANLAND_SOCKET'])) == 0
    stack = ExitStack()
    try:
        node = os.getenv('TEST_GBM_NODE')
        if node:
            from gbm_probe import allocate
            number, stride, modifier, read_pixels = stack.enter_context(allocate(node, width, height))
        else:
            number = os.memfd_create('anland-rgba')
            stack.callback(os.close, number)
            stride, modifier = width * 4, 0
            os.ftruncate(number, stride * height)
            def read_pixels():
                return os.pread(number, stride * height, 0)
        fd = c.c_int(number)
        mode = struct.pack('=IIIIQI', stride, width, height, 1, modifier, 0)
        assert consumer.set_screen_info(ctx, width, height, 1, 60000) == 0
        assert consumer.push_dmabufs(ctx, c.byref(fd), mode, 1) == 0
        if len(children) == 1:
            launch(*compositor_command(), '--backend', 'anland',
                   '--socket', 'cutefish-0', '--no-xwayland')
        deadline = time.monotonic() + 90
        frames = 0
        while frames < (3 if arm else 25):
            assert children[1].poll() is None, 'compositor exited'
            assert time.monotonic() < deadline, 'timed out waiting for frames'
            assert consumer.select_dmabuf(ctx, 0) == 0
            fence = c.c_int(-1)
            rc = consumer.wait_render_done_timeout(ctx, -1, c.byref(fence), 60000)
            if fence.value >= 0:
                os.close(fence.value)
            assert rc >= 0, 'lost display'
            if rc == 0:
                time.sleep(0.005)
                continue
            frames += 1
            if frames == 2:
                event = struct.pack('=Iffff', 3, width / 2, height / 2, 0, 0)
                assert consumer.push_input_event(ctx, event) == 0
            time.sleep(1 / 60)
        info = sp.check_output(['wayland-info'], text=True, timeout=5)
        assert 'Anland' in info and str(width) in info and str(height) in info
        pixels = read_pixels()
        image = Image.frombytes('RGBA', (width, height), pixels).convert('RGB')
        prefix = 'arm64' if arm else 'dma' if node else 'frame'
        image.save(build / f'{prefix}-{width}.png')
        assert len(image.resize((64, 48)).getcolors(3072)) > 10, 'empty frame'
        print(f'{width}x{height}: {frames} frames, Wayland output and pixels verified', flush=True)
        if os.getenv("ANLAND_AUDIO") == "1":
            test_audio(ctx)
        if probe:
            test_input(ctx, width, height)
    finally:
        consumer.disconnect(ctx)
        stack.close()


def test_audio(ctx):
    with socket.socket(fileno=consumer.dup_display_audio_fd(ctx)) as channel:
        channel.settimeout(3)
        channel.send(struct.pack('<7I', 1, 20, 48000, 2, 0, 0, 480))
        with tempfile.TemporaryFile() as raw:
            raw.write(struct.pack('<hh', 1536, -3072)*24000)
            raw.seek(0)
            client = sp.Popen(['pacat', '--playback', '--raw', '--rate=48000', '--channels=2',
                               '--format=s16le', '--device=anland-speaker'], stdin=raw)
            try:
                deadline = time.monotonic() + 4
                while time.monotonic() < deadline:
                    data = channel.recv(65536)
                    assert struct.unpack_from('<II', data) == (2, len(data)-8)
                    if any(abs(l-1536)<5 and abs(r+3072)<5
                           for l,r in struct.iter_unpack('<hh', data[8:])):
                        print('Anland compositor PCM OK', flush=True)
                        return
                raise RuntimeError('No stereo signal')
            finally:
                client.terminate()
                client.wait(timeout=2)


def test_reconnect(path, daemon):
    display(1024, 640)
    display(800, 600)
    daemon.terminate()
    assert daemon.wait(timeout=5) == 0
    children[0] = sp.Popen([lib / 'display_daemon', path])
    deadline = time.monotonic() + 3
    while not path.exists():
        assert children[0].poll() is None and time.monotonic() < deadline
        time.sleep(0.005)
    display(960, 640, probe=True)


def main():
    with tempfile.TemporaryDirectory(dir=build) as temp:
        path = Path(temp) / 'anland.sock'
        os.environ.update(DBUS_SYSTEM_BUS_ADDRESS='unix:path=' + temp + '/no-system-bus',
                          GIO_USE_VFS='local', HOME=temp, XDG_RUNTIME_DIR=temp, WAYLAND_DISPLAY='cutefish-0',
                          MESA_SHADER_CACHE_DIR=str(build / 'shader-cache'), ANLAND_SOCKET=str(path), ANLAND_SOFTWARE='1', LIBGL_ALWAYS_SOFTWARE='1',
                          XDG_CONFIG_HOME=temp + '/config', XDG_CACHE_HOME=temp + '/cache',
                          XDG_DATA_HOME=temp + '/data', XDG_STATE_HOME=temp + '/state')
        if os.getenv('TEST_GBM_NODE'):
            os.environ.pop('LIBGL_ALWAYS_SOFTWARE', None)
            os.environ.pop('ANLAND_SOFTWARE', None)
        for name in ['DISPLAY', 'CUTEFISH_WEBTOP', 'WAYLAND_SOCKET']:
            os.environ.pop(name, None)
        try:
            daemon = launch(lib / 'display_daemon', path)
            deadline = time.monotonic() + 3
            while not path.exists():
                assert daemon.poll() is None and time.monotonic() < deadline
                time.sleep(0.005)
            if '--preview' in sys.argv:
                display(1080, 2260)
                display(2260, 1080)
            elif arm:
                display(640, 480)
            else:
                test_reconnect(path, daemon)
        finally:
            for child in reversed(children):
                child.terminate()
                try:
                    child.wait(timeout=5)
                except sp.TimeoutExpired:
                    child.kill()
                    child.wait()
        assert all(child.returncode == 0 for child in children)


if __name__ == '__main__':
    main()
