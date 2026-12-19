#!/usr/bin/env python3
"""Exercise the real Anland PipeWire engine without using any physical device."""
import ctypes
import os
from pathlib import Path
import select
import socket
import struct
import subprocess as sp
import sys
import tempfile
import time

root = Path(__file__).resolve().parents[1]
if sys.argv[1:] in ([], ['--compositor']):
    with tempfile.TemporaryDirectory() as home:
        env = dict(GIO_USE_VFS='local', PATH=os.environ['PATH'], HOME=home, XDG_RUNTIME_DIR=home,
                   DBUS_SYSTEM_BUS_ADDRESS='unix:path=' + home + '/absent')
        if '--compositor' in sys.argv:
            if 'TEST_GBM_NODE' in os.environ:
                env['TEST_GBM_NODE'] = os.environ['TEST_GBM_NODE']
            command = [sys.executable, root/'scripts/test-compositor.py', '--isolated']
        else:
            command = [sys.executable, __file__, 'private']
        sys.exit(sp.call(['dbus-run-session', '--', root/'audio-bridge/cutefish-audio',
                          *command], env=env, timeout=180))

assert os.environ['ANLAND_AUDIO'] == '1'
engine = ctypes.CDLL(str(root/'build/backend/anland/libdisplay_producer/libdisplay_producer.so'))
assert engine.anland_audio_start() == 0
try:
    deadline = time.monotonic() + 6
    while time.monotonic() < deadline:
        info = sp.check_output(['pactl', 'info'], text=True)
        if 'anland-speaker' in info and 'anland-mic' in info:
            break
        time.sleep(.05)
    else:
        sp.run(["pactl","list","short","sources"])
        sp.run(["wpctl","status"])
        raise RuntimeError(info)
    # Verify the ALSA plugin uses PipeWire, without opening a hardware PCM.
    alsa = ctypes.CDLL('libasound.so.2')
    handle = ctypes.c_void_p()
    assert alsa.snd_pcm_open(ctypes.byref(handle), b'pipewire', 0, 0) == 0
    try:
        # S16_LE, RW_INTERLEAVED, stereo, 48 kHz.
        assert alsa.snd_pcm_set_params(handle, 2, 3, 2, 48000, 1, 40000) == 0
        a, b = socket.socketpair(socket.AF_UNIX, socket.SOCK_SEQPACKET)
        engine.anland_audio_set_fd(a.fileno())
        a.close()
        b.settimeout(3)
        for _ in range(12):
            assert alsa.snd_pcm_writei(handle, struct.pack('<hh', 2100, -1800)*480, 480) == 480
        assert alsa.snd_pcm_drain(handle) == 0
        while True:
            data = b.recv(65536)
            if any(abs(l-2100)<5 and abs(r+1800)<5 for l,r in struct.iter_unpack('<hh',data[8:])):
                break
        print('ALSA pipewire PCM OK', flush=True)
        engine.anland_audio_set_fd(-1)
        b.close()
    finally:
        alsa.snd_pcm_close(handle)
    for cycle in range(2):
        a, b = socket.socketpair(socket.AF_UNIX, socket.SOCK_SEQPACKET)
        engine.anland_audio_set_fd(a.fileno())
        a.close()
        for role in (0, 1):
            b.send(struct.pack('<7I', 1, 20, 48000, 2-role, 0, role, 480))
        with tempfile.TemporaryFile() as f:
            f.write(struct.pack('<hh', 1536, -3072)*96000)
            f.seek(0)
            args = ['--raw', '--rate=48000', '--format=s16le', '--latency-msec=30']
            play = sp.Popen(['pacat', '--playback', '--channels=2', *args], stdin=f)
            rec = sp.Popen(['pacat', '--record', '--channels=1', *args], stdout=sp.PIPE)
            try:
                output = mic = False
                deadline = time.monotonic() + 5
                while time.monotonic() < deadline and not (output and mic):
                    ready, _, _ = select.select([b, rec.stdout], [], [], .01)
                    if b in ready:
                        data = b.recv(65536)
                        assert struct.unpack_from('<II', data) == (2, len(data)-8)
                        output |= any(abs(l-1536)<5 and abs(r+3072)<5
                                      for l,r in struct.iter_unpack('<hh', data[8:]))
                    if rec.stdout in ready:
                        samples = os.read(rec.stdout.fileno(), 8192)
                        mic |= any(abs(x-4200)<5 for x, in struct.iter_unpack('<h', samples))
                    b.send(struct.pack('<II', 2, 960) + struct.pack('<h', 4200)*480)
                assert output and mic, (output, mic)
                print('PipeWire + Pulse S16LE L/R and synthetic mic OK', cycle+1, flush=True)
            finally:
                engine.anland_audio_set_fd(-1)
                b.close()
                for proc in (play, rec):
                    proc.terminate()
                    proc.wait(timeout=2)
finally:
    engine.anland_audio_stop()
