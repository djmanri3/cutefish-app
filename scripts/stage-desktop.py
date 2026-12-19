#!/usr/bin/env python3
"""Stage Debian userspace ELFs as APK native payloads, with original SONAME links."""
import shutil, subprocess, re, zipfile
from pathlib import Path
root = Path(__file__).resolve().parents[1]
out = root/'build/desktop'
sysroot = root/'build/arm-sysroot/usr/lib/aarch64-linux-gnu'
build = root/'build/compositor-arm64'
assets = out/'assets'
jni = out/'jniLibs/arm64-v8a'
jni.mkdir(exist_ok=True,parents=True)
assets.mkdir(exist_ok=True,parents=True)
files = {}
def add(name,path=None):
    if name in files: return
    path = path or sysroot/name
    assert path.is_file(),path
    target = 'libdebian_'+re.sub('[^a-zA-Z0-9_]', '_', name)+'.so'
    files[name] = target
    if not (jni/target).exists() or path.stat().st_mtime > (jni/target).stat().st_mtime:
        shutil.copy2(path,jni/target)
    deps = subprocess.check_output(['readelf','-d',path],text=True)
    for dep in re.findall(r'NEEDED.*?\[(.*?)\]',deps):
        add(dep)
add('libdisplay_producer.so',build/'anland-adapter/anland/libdisplay_producer/libdisplay_producer.so')
add('cutefish-compositor',build/'cutefish-compositor')
add('ld-linux-aarch64.so.1')
add('libEGL_mesa.so.0')
add('swrast_dri.so',sysroot/'dri/swrast_dri.so')
for lib in sysroot.glob('libgallium-*.so'): add(lib.name)
if (out/'notes').exists(): add('notes',out/'notes')
for lib in jni.glob('libdebian_*.so'):
    if lib.name not in files.values(): lib.unlink()
(assets/'libraries.txt').write_text(''.join(f'{key} {value}\n' for key,value in files.items()))
with zipfile.ZipFile(assets/'desktop.zip','w',zipfile.ZIP_DEFLATED) as z:
    for folder,name in [(Path('/usr/share/X11/xkb'),'xkb'),(root/'build/fork/data/shell','shell')]:
        for f in sorted(folder.rglob('*')):
            if f.is_file(): z.write(f,name+'/'+str(f.relative_to(folder)))
    z.writestr('egl.json','{"file_format_version":"1.0.0","ICD":{"library_path":"libEGL_mesa.so.0"}}')
    z.writestr('fonts.conf','<fontconfig><dir>/system/fonts</dir><cachedir prefix="xdg">fontconfig</cachedir></fontconfig>')
print(len(files),'ELFs')
