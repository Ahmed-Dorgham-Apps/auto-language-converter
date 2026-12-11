import shutil
import json
import os
import re
import subprocess
import sys
import zipfile
from pathlib import Path

addon = Path(sys.argv[1] if len(sys.argv) > 1 else "/storage/emulated/0/Saathi/debug-windows.nvda-addon")
project = Path("/storage/emulated/0/Saathi/ReadSpeakerAndroidPort")
work = Path.home() / "readspeaker_addon_analysis" / "standalone_hosts"
work.mkdir(parents=True, exist_ok=True)
template = (project / "sidecar/standalone_voice_template.c.in").read_text()
oneshot_template = (project / "sidecar/standalone_voice_oneshot_template.c.in").read_text()
assets = project / "app/src/main/assets"
host_dir = work / "hosts"
host_dir.mkdir(exist_ok=True)
worker_dir=work / "workers"
worker_dir.mkdir(exist_ok=True)
with zipfile.ZipFile(addon) as archive:
    catalog = json.loads(archive.read("synthDrivers/ReadSpeaker/readspeaker-catalog.json").decode("utf-8"))
    voice_db = json.loads(archive.read("synthDrivers/ReadSpeaker/voices_db.json").decode("utf-8"))
by_package = {voice["packageId"]: voice for voice in voice_db.values()}
voices = []
jni_dir = project / "app/src/main/jniLibs/arm64-v8a"
for pattern in ("libpe_host_v*.exe.so", "libpe_worker_v*.exe.so"):
    for stale in jni_dir.glob(pattern): stale.unlink()
for index, package in enumerate(catalog["packages"]):
    meta = by_package.get(package["packageId"])
    if not meta:
        raise RuntimeError("No voice database row for " + package["packageId"])
    engine = meta["dllName"][3:-4].lower()
    filename = "v" + str(index).zfill(3) + ".exe"
    c_voice = json.dumps(meta["voiceName"], ensure_ascii=True)[1:-1]
    source = oneshot_template.replace("@@LOWER@@", engine).replace("@@UPPER@@", engine.upper())
    source = source.replace("@@VOICE@@", c_voice)
    worker_source = template.replace("@@LOWER@@", engine).replace("@@UPPER@@", engine.upper()).replace("@@VOICE@@", c_voice)
    if "@@" in source or "@@" in worker_source:
        raise RuntimeError("Unexpanded template token for " + package["packageId"])
    c_path = work / (filename + ".c")
    obj_path = work / (filename + ".obj")
    exe_path = host_dir / filename
    c_path.write_text(source)
    subprocess.run(["clang", "-fno-builtin", "-target", "x86_64-pc-windows-msvc", "-c",
                    str(c_path), "-o", str(obj_path)], check=True)
    subprocess.run(["lld-link", "/entry:mainCRTStartup", "/subsystem:console", "/nodefaultlib",
                    "/out:" + str(exe_path), str(obj_path),
                    str(Path.home() / "readspeaker_addon_analysis/kernel32.lib")], check=True)
    cp_file = next((x for x in package["requiredRuntimeFiles"] if x.startswith("libcp")), "libcp1252.dll")
    code_page = int(cp_file.split("cp", 1)[1].split(".", 1)[0])
    jni_dir = project / "app/src/main/jniLibs/arm64-v8a"
    jni_dir.mkdir(parents=True, exist_ok=True)
    shutil.copy2(exe_path, jni_dir / ("libpe_host_" + filename + ".so"))
    worker_c=work/(filename+".worker.c");worker_obj=work/(filename+".worker.obj");worker_exe=worker_dir/filename
    worker_c.write_text(worker_source)
    subprocess.run(["clang","-fno-builtin","-target","x86_64-pc-windows-msvc","-c",str(worker_c),"-o",str(worker_obj)],check=True)
    subprocess.run(["lld-link","/entry:mainCRTStartup","/subsystem:console","/nodefaultlib","/out:"+str(worker_exe),str(worker_obj),str(Path.home()/"readspeaker_addon_analysis/kernel32.lib")],check=True)
    shutil.copy2(worker_exe,jni_dir/("libpe_worker_"+filename+".so"))
    voices.append({**package, "voiceName": meta["voiceName"],
                   "folderName": meta["folderName"], "engineCode": engine,
                   "speakerId": int(meta["speakerId"]), "codePage": code_page,
                   "encoding": meta.get("encoding", "cp1252"), "hostFile": filename})
(assets / "port_catalog.json").write_text(json.dumps({"voices": voices}, ensure_ascii=False, separators=(",", ":")))
(assets / "host_templates.zip").unlink(missing_ok=True)
print("built", len(voices), "one-shot hosts and persistent voice workers in JNI assets")
