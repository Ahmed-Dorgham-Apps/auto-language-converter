import os
import zipfile
from pathlib import Path

root = Path.home()
runtime = root / "rsrt"
prefix = root / ".hangover-portable2"
out = Path("/storage/emulated/0/Saathi/ReadSpeakerAndroidPort/app/src/main/assets/standalone-runtime.zip")
excluded_dirs = {"syswow64", "winsxs", "payload", "Program Files", "Program Files (x86)"}
count = 0
raw_bytes = 0
with zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED, compresslevel=6) as bundle:
    for base, dirs, files in os.walk(runtime, followlinks=False):
        for name in files:
            path = Path(base) / name
            if path.is_symlink():
                continue
            rt_rel = str(path.relative_to(runtime)).replace("\\", "/")
            if rt_rel in ("bin/wine", "bin/wineserver", "lib/libandroid-spawn.so", "lib/libc++_shared.so"):
                continue
            if rt_rel.startswith("lib/wine/aarch64-unix/") and (rt_rel.endswith(".so") or rt_rel.endswith("/wine") or rt_rel.endswith("/wine-preloader")):
                continue
            if rt_rel.startswith("lib/wine/aarch64-windows/") and rt_rel.lower().endswith((".dll", ".exe")):
                continue
            if rt_rel == "lib/wine/aarch64-windows/libwow64fex.dll":
                continue
            if rt_rel == "share/wine/nls/icudtl.dat":
                continue
            bundle.write(path, rt_rel)
            count += 1
            raw_bytes += path.stat().st_size
    unix_dir = runtime / "lib/wine/aarch64-unix"
    for helper in ("wine", "wine-preloader"):
        bundle.write(unix_dir / helper, "lib/wine/aarch64-unix/" + helper)
        count += 1
        raw_bytes += (unix_dir / helper).stat().st_size
    staged = Path("/storage/emulated/0/Saathi/ReadSpeakerAndroidPort/sidecar/staged-unix")
    for patched in staged.glob("libwine_*.so"):
        bundle.writestr("lib/wine/aarch64-unix/" + patched.name[len("libwine_"):], patched.read_bytes())
        count += 1
        raw_bytes += patched.stat().st_size
    for base, dirs, files in os.walk(prefix, followlinks=False):
        dirs[:] = [name for name in dirs if name not in excluded_dirs]
        for name in files:
            path = Path(base) / name
            rel = path.relative_to(prefix)
            if path.is_symlink() or str(rel).startswith("drive_c/rs/payload/") or str(rel).startswith("drive_c/rs/engines/"):
                continue
            if str(rel).startswith("drive_c/windows/system32/") and name.lower().endswith((".dll", ".nls", ".exe")):
                continue
            if str(rel) in ("drive_c/rs/readspeaker_once.exe", "drive_c/rs/readspeaker_host.exe"):
                continue
            if str(rel) == "drive_c/windows/globalization/sorting/sortdefault.nls":
                continue
            if str(rel).startswith("drive_c/windows/system32/") and name.lower() == "readspeaker_host.exe":
                continue
            bundle.write(path, "prefix/" + str(rel))
            count += 1
            raw_bytes += path.stat().st_size
print("files", count, "raw MiB", round(raw_bytes / 1048576, 1),
      "bundle MiB", round(out.stat().st_size / 1048576, 1), "path", out)
