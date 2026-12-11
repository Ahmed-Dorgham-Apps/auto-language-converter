import shutil, subprocess
from pathlib import Path
P=Path('/data/data/com.termux/files/usr');R=Path.home()/'rsrt';OUT=Path('/storage/emulated/0/Saathi/ReadSpeakerAndroidPort/app/src/main/jniLibs/arm64-v8a');OUT.mkdir(parents=True,exist_ok=True)
for old_file in OUT.glob('*.so'): old_file.unlink()
STAGED=Path('/storage/emulated/0/Saathi/ReadSpeakerAndroidPort/sidecar/staged-unix')
shutil.rmtree(STAGED,ignore_errors=True);STAGED.mkdir(parents=True,exist_ok=True)
app_root='/data/user/0/com.rs.port/files';old_root='/data/data/com.termux/files/home/rsrt'
REPL={
 '/data/data/com.termux/files/usr/tmp/.wine-%u/server-%llx-%llx':'/data/user/0/com.rs.port/cache/.wine-%u/server-%llx-%llx',
 '/data/data/com.termux/files/usr/opt/hangover-wine/share/wine':app_root+'/share/wine',
 '/data/data/com.termux/files/usr/opt/hangover-wine/lib/wine':app_root+'/lib/wine',
 '/data/data/com.termux/files/usr/opt/hangover-wine/bin':app_root+'/bin',
 '/data/data/com.termux/files/usr/lib':app_root+'/lib',
 '/data/data/com.termux/files/usr/tmp/.wine-%u':'/data/user/0/com.rs.port/cache/.wine-%u',
 '/data/data/com.termux/files/usr/bin/login':'/system/bin/sh',
 '/data/data/com.termux/files/usr/bin/bash':'/system/bin/sh',
 '/data/data/com.termux/files/usr/etc/tls':'/system/etc/security/cacerts',
 '/data/data/com.termux/files/home':'/data/user/0/com.rs.port/files',
 '/data/data/com.termux/files/':'/data/user/0/com.rs.port/',
}
def replace_fixed(b,old,new):
 a=old.encode();n=new.encode()
 if a not in b:return b
 if len(n)>len(a):raise RuntimeError(f'path too long: {new} > {old}')
 return b.replace(a,n+b'\0'*(len(a)-len(n)))
def copy_patch(src,name,rpath,paths=False,patch_rpath=True,out_dir=OUT):
 dst=out_dir/name;shutil.copy2(src,dst);b=dst.read_bytes()
 if paths:
  for suffix in ['/bin','/lib','/share/wine/nls']:b=replace_fixed(b,old_root+suffix,app_root+suffix)
 for old,new in sorted(REPL.items(),key=lambda x:len(x[0]),reverse=True):b=replace_fixed(b,old,new)
 dst.write_bytes(b)
 if patch_rpath:subprocess.run(['patchelf','--set-rpath',rpath,str(dst)],check=True)
copy_patch(R/'bin/wine','libwine.so','$ORIGIN',True)
copy_patch(R/'bin/wineserver','libwineserver.so','$ORIGIN',True)
copy_patch(R/'lib/wine/aarch64-unix/wine','libwine_unix.so','$ORIGIN')
copy_patch(R/'lib/wine/aarch64-unix/wine-preloader','libwine_preloader.so','$ORIGIN',patch_rpath=False)
for f in (R/'lib/wine/aarch64-unix').iterdir():
 if not f.is_file() or f.name in ('wine','wine-preloader') or not f.name.endswith('.so'):continue
 copy_patch(f,'libwine_'+f.name,'$ORIGIN',out_dir=STAGED)
for n in ('libandroid-spawn.so','libc++_shared.so'):copy_patch(P/'lib'/n,n,'$ORIGIN')
# Windows PE images must reside on Android's executable native-library filesystem,
# not in app files (which are mounted noexec).
def copy_pe(src,name):
 shutil.copy2(src,OUT/name)
win_dir=R/'lib/wine/aarch64-windows'
for pattern in ('*.dll','*.exe'):
 for f in win_dir.glob(pattern):
  if f.name.lower()=='libwow64fex.dll': continue
  copy_pe(f,'libpe_dll_'+f.name+'.so')
builtin_names={f.name.lower() for pattern in ('*.dll','*.exe') for f in win_dir.glob(pattern)}
sys32=Path.home()/'.hangover-prefix/drive_c/windows/system32'
needed_system_exes={'rundll32.exe','winedevice.exe','cmd.exe','regsvr32.exe','msiexec.exe','plugplay.exe','rpcss.exe','svchost.exe'}
for f in sys32.glob('*.exe'):
 if f.name.lower() in needed_system_exes and f.name.lower() not in builtin_names and f.read_bytes()[:2]==b'MZ': copy_pe(f,'libpe_sys_'+f.name+'.so')
vc=Path.home()/'.hangover-prefix/drive_c/windows/system32/msvcr120.dll'
if vc.is_file(): copy_pe(vc,'libpe_sys_msvcr120.dll.so')
print('JNI runtime files',len(list(OUT.iterdir())),'bytes',sum(x.stat().st_size for x in OUT.iterdir()))
