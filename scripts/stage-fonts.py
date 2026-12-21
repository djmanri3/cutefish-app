#!/usr/bin/env python3
"""Package the Debian fonts-inter faces used by the Cutefish desktop."""

from pathlib import Path
from zipfile import ZIP_DEFLATED, ZipFile

root = Path(__file__).resolve().parents[1]
assets = root / "build/desktop/assets"
fonts = Path("/usr/share/fonts/opentype/inter")
license_file = Path("/usr/share/doc/fonts-inter/copyright")
faces = [
    fonts / f"Inter-{style}.otf"
    for style in ("Regular", "Medium", "SemiBold", "Bold", "Italic", "BoldItalic")
]
missing = [path for path in [*faces, license_file] if not path.is_file()]
if missing:
    raise SystemExit("Install the Debian fonts-inter package. Missing: " + ", ".join(map(str, missing)))

assets.mkdir(parents=True, exist_ok=True)
with ZipFile(assets / "desktop-fonts.zip", "w", ZIP_DEFLATED) as archive:
    for face in faces:
        archive.write(face, f"share/fonts/inter/{face.name}")
    archive.write(root / "scripts/fonts.conf", "fonts.conf")

licenses = assets / "licenses"
licenses.mkdir(exist_ok=True)
(licenses / "Inter.txt").write_bytes(license_file.read_bytes())
