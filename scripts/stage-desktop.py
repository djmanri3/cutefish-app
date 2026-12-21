#!/usr/bin/env python3
"""Stage Debian userspace ELFs as APK native payloads, with original SONAME links."""
import shutil, subprocess, re, sys, zipfile
from pathlib import Path
root = Path(__file__).resolve().parents[1]
out = root/'build/desktop'
sysroot = root/'build/arm-sysroot/usr/lib/aarch64-linux-gnu'
build = root/'build/compositor-arm64'
assets = out/'assets'
jni = out/'jniLibs/arm64-v8a'
jni.mkdir(exist_ok=True,parents=True)
assets.mkdir(exist_ok=True,parents=True)
# Android app seccomp rejects set_robust_list (SIGSYS).
# Only adapt the APK copies of Debian arm64 glibc. Match the complete sequence
# from mov x8, syscall_number to svc so a changed sysroot fails closed.
android_syscalls = {
    'ld-linux-aarch64.so.1': [
        (0xd2800c68, 0xb900d287, 0xa90d8a82, 0xf9007686, 0xf9018a85, 0x39104684, 0x39104a83),
    ],
    'libc.so.6': [
        (0xd2800c68, 0xf95f6400, 0x91038000),
        (0xd2800c68, 0xa90d80c0),
    ],
}

def stage_glibc(path, dest, sequences):
    data = path.read_bytes()
    for words in sequences:
        prefix = b''.join(word.to_bytes(4, 'little') for word in words)
        pattern = prefix + (0xd4000001).to_bytes(4, 'little')  # svc #0
        if data.count(pattern) != 1 or data.index(pattern) % 4:
            raise RuntimeError(f'Unsupported Android glibc sequence in {path}: {pattern.hex()}')
        # mov x0, #-ENOSYS. Robust list registration is optional in glibc.
        data = data.replace(pattern, prefix + (0x928004a0).to_bytes(4, 'little'))
    dest.write_bytes(data)
    shutil.copymode(path, dest)

desktop = root/'build/arm-desktop'
subprocess.run([root/'scripts/stage-shell.sh'], check=True)
subprocess.run([root/'scripts/stage-virgl.sh'], check=True)
subprocess.run([root/'scripts/stage-debian.sh'], check=True)
subprocess.run([root/'scripts/stage-dbus.sh'], check=True)
subprocess.run([root/'scripts/stage-services.sh'], check=True)
subprocess.run([sys.executable, root/'scripts/stage-fonts.py'], check=True)
subprocess.run(['clang++', '--target=aarch64-linux-gnu', '--sysroot='+str(root/'build/arm-sysroot'),
                '-I'+str(root/'build/arm-sysroot/usr/include/cutefish-toolkit-base'),
                '-shared', '-fPIC', '-fuse-ld=lld', root/'scripts/android-paths.cpp',
                '-o', out/'android-paths.so'], check=True)

files = {}
def add(name,path=None):
    if name in files: return
    path = path or sysroot/name
    if not path.is_file(): path = sysroot/"pulseaudio"/name
    if not path.is_file(): path = sysroot/"pipewire-0.3"/name
    assert path.is_file(),path
    target = 'libdebian_'+re.sub('[^a-zA-Z0-9_]', '_', name)+'.so'
    files[name] = target
    if name in android_syscalls:
        stage_glibc(path, jni/target, android_syscalls[name])
    elif not (jni/target).exists() or path.stat().st_mtime > (jni/target).stat().st_mtime:
        shutil.copy2(path,jni/target)
    deps = subprocess.check_output(['readelf','-d',path],text=True)
    for dep in re.findall(r'NEEDED.*?\[(.*?)\]',deps):
        add(dep)
add('libdisplay_producer.so',build/'anland-adapter/anland/libdisplay_producer/libdisplay_producer.so')
add('libdbus-1.so.3', root/'build/debian/dbus-package/usr/lib/aarch64-linux-gnu/libdbus-1.so.3')
add('cutefish-compositor',build/'cutefish-compositor')
add('ld-linux-aarch64.so.1')
subprocess.run(['clang', '--target=aarch64-linux-gnu', '--sysroot='+str(root/'build/arm-sysroot'),
                '-fuse-ld=lld', root/'scripts/gpu-probe.c', '-lEGL', '-lGLESv2', '-o', out/'gpu-probe'], check=True)
add('gpu-probe', out/'gpu-probe')
add('android-paths.so', out/'android-paths.so')
for app in sorted((desktop/'bin').glob('cutefish-*')):
    if app.name == 'cutefish-settings':
        # Settings embeds /usr/share/cutefish-settings. Keep an absolute path
        # via /proc/self/cwd; the launcher starts in the extracted payload.
        original = app.read_bytes()
        old, new = b'/usr/share/cutefish-settings', b'/proc/self/cwd/setting-icons'
        assert len(old) == len(new)
        if original.count(old) != 1:
            raise RuntimeError('Unexpected Settings resource path')
        patched = out/'cutefish-settings'
        patched.write_bytes(original.replace(old, new))
        add(app.name, patched)
    else:
        add(app.name, app)
add('dbus-daemon', root/'build/debian/dbus-package/usr/bin/dbus-daemon')
service = root/'build/debian/core-package/usr/bin/cutefish-services'
staged_service = jni/'libdebian_cutefish_services.so'
if not staged_service.exists() or staged_service.read_bytes() != service.read_bytes():
    shutil.copy2(service, staged_service)
add('cutefish-services', service)
for name in ['pipewire', 'wireplumber', 'pipewire-pulse', 'pw-cat', 'pw-dump']:
    add(name, desktop/'bin'/name)
for directory in ['pipewire-0.3', 'wireplumber-0.5', 'spa-0.2/support', 'spa-0.2/audioconvert', 'spa-0.2/audiomixer']:
    for module in (sysroot/directory).glob('*.so'):
        if directory == 'pipewire-0.3' and module.stem.removeprefix('libpipewire-module-') not in {
            'protocol-native','protocol-pulse','metadata','client-node','client-device','adapter','session-manager',
            'link-factory','access','spa-node-factory','spa-device-factory','profiler','fallback-sink'}: continue
        add(directory+'/'+module.name, module)
add('libEGL_mesa.so.0')
add('swrast_dri.so',sysroot/'dri/swrast_dri.so')
for lib in sysroot.glob('libgallium-*.so'): add(lib.name)
if (out/'notes').exists(): add('notes',out/'notes')
for lib in jni.glob('libdebian_*.so'):
    if lib.name not in files.values(): lib.unlink()
(assets/'libraries.txt').write_text(''.join(f'{key} {value}\n' for key,value in files.items()))
shutil.copytree(desktop/'licenses', assets/'licenses', dirs_exist_ok=True)
with zipfile.ZipFile(assets/'desktop.zip','w',zipfile.ZIP_DEFLATED) as z:
    for folder,name in [(Path('/usr/share/X11/xkb'),'xkb'),(root/'build/fork/data/shell','shell'),
                        (desktop/'audio','share/audio'), (desktop/'icons','share/icons'),
                        (desktop/'settings','share/cutefish-settings'),
                        (root/'build/debian/core-package/usr/share/cutefish-services','share/cutefish-services')]:
        for f in sorted(folder.rglob('*')):
            if f.is_file(): z.write(f,name+'/'+str(f.relative_to(folder)))
    z.write(desktop/'default.jpg', 'share/default.jpg')
    z.write(root/'scripts/session-bus.conf', 'session-bus.conf')
    for entry in sorted((desktop/'applications').glob('*.desktop')):
        # Resolve the per-user files directory on the device, including desktop actions.
        command = 'Exec=@LIB@/ld-linux-aarch64.so.1 --library-path @LIB@ --preload @LIB@/android-paths.so @LIB@/'
        text, count = re.subn(r'^Exec=(?:/usr/bin/)?' + re.escape(entry.stem) + r'(?= |$)',
                              command + entry.stem, entry.read_text(), flags=re.MULTILINE)
        if not count or entry.stem not in files:
            raise RuntimeError(f'No packaged command for {entry}')
        if entry.stem == 'cutefish-settings':
            text = text.replace('[Desktop Entry]\n', '[Desktop Entry]\nPath=@DESKTOP@\n', 1)
        z.writestr('share/applications/'+entry.name, text)
    z.writestr('egl.json','{"file_format_version":"1.0.0","ICD":{"library_path":"libEGL_mesa.so.0"}}')
print(len(files),'ELFs')
