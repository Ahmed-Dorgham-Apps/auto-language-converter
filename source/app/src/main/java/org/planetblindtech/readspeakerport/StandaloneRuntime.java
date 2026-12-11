package org.planetblindtech.readspeakerport;

import android.content.Context;
import android.system.Os;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.*;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.Charset;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

final class StandaloneRuntime {
    static final class Voice {
        final String id,name,locale,url,sha,folder,engine,host;
        final int codePage;
        final long size;
        Voice(JSONObject j) throws Exception {
            id=j.getString("packageId"); name=j.getString("displayName"); locale=j.getString("locale");
            url=j.getString("downloadUrl"); sha=j.getString("sha256"); folder=j.getString("folderName");
            engine=j.getString("engineCode"); host=j.getString("hostFile"); codePage=j.getInt("codePage"); size=j.getLong("sizeBytes");
        }
        public String toString(){return name+" · "+locale;}
    }

    private static final Object LOCK=new Object();
    private static File base,rt,prefix;
    private static volatile Process active;
    private static volatile Process server;
    private static final java.util.concurrent.atomic.AtomicInteger cancelEpoch=new java.util.concurrent.atomic.AtomicInteger();
    private static final ExecutorService prewarmExecutor=Executors.newSingleThreadExecutor(r->{Thread t=new Thread(r,"ReadSpeaker-prewarm");t.setDaemon(true);return t;});
    interface PcmSink { void onPcm(byte[] bytes,int length)throws Exception; }
    static final class PcmSinkException extends IOException { PcmSinkException(Throwable cause){super("TTS output callback failed",cause);} }
    static final class SynthesisCancelledException extends IOException { SynthesisCancelledException(Throwable cause){super("Synthesis cancelled",cause);} SynthesisCancelledException(){super("Synthesis cancelled");} }
    private static volatile HttpURLConnection activeDownload;
    interface DownloadProgressListener { void onProgress(long downloaded,long total); }
    private static boolean ready;

    static List<Voice> catalog(Context c) throws Exception {
        JSONArray a=new JSONObject(new String(asset(c,"port_catalog.json"),StandardCharsets.UTF_8)).getJSONArray("voices");
        List<Voice> result=new ArrayList<>();
        for(int i=0;i<a.length();i++)result.add(new Voice(a.getJSONObject(i)));
        return result;
    }

    static void prepare(Context c) throws Exception {
        synchronized(LOCK){
            if(ready)return;
            base=c.getFilesDir(); rt=base; prefix=new File(base,"prefix");
            File marker=new File(base,".runtime-ready-36");
            if(!marker.isFile()){
                File savedPayload=new File(base,".readspeaker-voice-payload");
                File oldPayload=new File(base,"r/prefix/drive_c/rs/payload");
                if(!oldPayload.isDirectory())oldPayload=new File(base,"prefix/drive_c/rs/payload");
                if(oldPayload.isDirectory()){erase(savedPayload);if(!oldPayload.renameTo(savedPayload))copyTree(oldPayload,savedPayload);}
                erase(new File(base,"r"));for(String d:new String[]{"bin","lib","share","include","prefix","hosts"})erase(new File(base,d));
                base.mkdirs();extractStandaloneBundle(c,base,new File(base,"prefix"));
                linkNativeRuntime(c);
                File system32=new File(prefix,"drive_c/windows/system32"); system32.mkdirs();
                File modDir=new File(rt,"lib/wine/aarch64-windows"); File[] dlls=modDir.listFiles((d,n)->n.toLowerCase(Locale.ROOT).endsWith(".dll"));
                if(dlls==null)throw new IOException("Missing embedded Wine DLL directory");
                for(File f:dlls)linkOrCopy(f,new File(system32,f.getName()));
                File nls=new File(rt,"share/wine/nls");File[] tables=nls.listFiles((d,name)->name.toLowerCase(Locale.ROOT).endsWith(".nls"));if(tables!=null)for(File f:tables)linkOrCopy(f,new File(system32,f.getName()));
                File sort=new File(prefix,"drive_c/windows/globalization/sorting/sortdefault.nls");linkOrCopy(new File(nls,"sortdefault.nls"),sort);
                File dos=new File(prefix,"dosdevices"); dos.mkdirs(); link("../drive_c",new File(dos,"c:")); link("/",new File(dos,"z:"));
                File payload=new File(prefix,"drive_c/rs/payload");payload.mkdirs();
                if(savedPayload.isDirectory()){erase(payload);if(!savedPayload.renameTo(payload))copyTree(savedPayload,payload);}
                marker.createNewFile();
            } else {
                // Android assigns a new nativeLibraryDir on APK update. Refresh all private-prefix symlinks.
                linkNativeRuntime(c);
            }
            File hostRoot=new File(prefix,"drive_c/rs");for(Voice v:catalog(c)){if(!new File(hostRoot,v.host).isFile())throw new IOException("Voice host link missing: "+v.host);if(!new File(hostRoot,"worker_"+v.host).isFile())throw new IOException("Persistent voice worker link missing: "+v.host);}
            File nativeDir=new File(c.getApplicationInfo().nativeLibraryDir);
            for(File required:new File[]{new File(nativeDir,"libwine.so"),new File(nativeDir,"libwineserver.so"),new File(rt,"lib/wine/aarch64-unix/ntdll.so"),new File(rt,"lib/wine/aarch64-unix/wine"),new File(rt,"lib/wine/aarch64-unix/wine-preloader"),new File(prefix,"system.reg")})
                if(!required.isFile())throw new IOException("Embedded runtime file missing: "+required.getAbsolutePath());
            ready=true;
        }
    }

    // NOTE: the slow one-shot Wine-spawn synthesize() was removed. The
    // persistent native worker (synthesizeStream) is the sole synthesis path:
    // it keeps the Wine process hot, so no utterance ever pays a multi-second
    // process-spawn cost, and only ONE wineserver ever exists (native-owned).

    static void prewarm(Context c,Voice v){
        prewarmExecutor.execute(()->{try{synchronized(LOCK){prepare(c);ensureVoice(v);
            // Bring up file tracing + the shared wineserver first, then the hot
            // worker, so the first real utterance is already fast.
            NativeTts.nativeInitTrace(base.getAbsolutePath());
            warmNativeServer();
            ensureNativeWorker(c,v);
        }}catch(Exception e){android.util.Log.w("ReadSpeakerTTS","Voice prewarm deferred",e);}});
    }

    // One shared direct buffer the native worker writes PCM into, handed to the
    // Android TTS framework with no per-frame copy.  256 KiB covers a long
    // utterance; the native side flushes it whenever it fills.
    // Scratch buffer handed to nativeSynthesize as pcmCap.  It must hold ONE
    // whole engine frame.  The CURRENT prebuilt native driver (librstts.so)
    // flushes only when off+len would exceed pcmCap, so pcmCap MUST be larger
    // than a single frame (FRAME_MAX = 64 KiB).  Setting it to 8 KiB (v0.72)
    // made a single 8268-byte frame overflow -> no speech.  Keep it >= 128 KiB
    // so any one frame fits; the per-frame streaming fix requires rebuilding
    // the native .so, which is NOT done by Gradle (it is a prebuilt binary).
    private static final int PCM_BUFFER_BYTES=128*1024;
    private static ByteBuffer pcmScratch;
    private static long nativeHandle;
    private static String nativeVoiceId;

    static void synthesizeStream(Context c,Voice v,String text,int speechRate,int pitch,PcmSink sink)throws Exception{
        int epoch=cancelEpoch.get();try{NativeTts.nativeSetEpoch(epoch);}catch(Throwable ignored){}byte[] input=text.getBytes(charset(v.codePage));if(input.length>1489)throw new IOException("Text segment too long");
        final int speed=Math.max(25,Math.min(300,speechRate));final int tone=Math.max(10,Math.min(100,(int)Math.round(50.0*pitch/100.0)));
        try{
            synchronized(LOCK){
                prepare(c);ensureVoice(v);
                // Native clears the JNI exception and returns control here, so we
                // park any sink-side failure in a holder and rethrow after return.
                final Exception[] sinkFailure={null};
                NativeTts.PcmSink nsink=(sink==null)?null:(ByteBuffer buf,int len)->{
                    if(epoch!=cancelEpoch.get()){sinkFailure[0]=new SynthesisCancelledException();throw new RuntimeException(sinkFailure[0]);}
                    byte[] chunk=new byte[len];buf.get(chunk,0,len);buf.rewind();
                    try{sink.onPcm(chunk,len);}catch(Exception e){sinkFailure[0]=e;throw new RuntimeException(e);}
                };
                int total=nativeSynthesize(c,v,input,tone,speed,nsink,epoch);
                if(total==-3)throw new SynthesisCancelledException();
                if(sinkFailure[0]!=null)throw sinkFailure[0] instanceof IOException?(IOException)sinkFailure[0]:new PcmSinkException(sinkFailure[0]);
                if(total<2)throw new IOException("Native voice worker returned no PCM");
                return;
            }
        }catch(PcmSinkException e){throw e;}
        catch(SynthesisCancelledException e){throw e;}
        catch(Exception e){
            if(epoch!=cancelEpoch.get())throw new SynthesisCancelledException(e);
            // Fast recovery only: the persistent worker is the sole synthesis
            // path (no multi-second one-shot Wine spawn).  Restart the worker
            // once and retry the utterance on the fresh hot process.
            dropNativeWorker();
            try{
                final Exception[] sinkFailure2={null};
                NativeTts.PcmSink nsink2=(sink==null)?null:(ByteBuffer buf,int len)->{
                    if(epoch!=cancelEpoch.get()){sinkFailure2[0]=new SynthesisCancelledException();throw new RuntimeException(sinkFailure2[0]);}
                    byte[] chunk=new byte[len];buf.get(chunk,0,len);buf.rewind();
                    try{sink.onPcm(chunk,len);}catch(Exception e2){sinkFailure2[0]=e2;throw new RuntimeException(e2);}
                };
                int total2=nativeSynthesize(c,v,input,tone,speed,nsink2,epoch);
                if(total2==-3)throw new SynthesisCancelledException();
                if(sinkFailure2[0]!=null)throw sinkFailure2[0] instanceof IOException?(IOException)sinkFailure2[0]:new PcmSinkException(sinkFailure2[0]);
                if(total2<2)throw new IOException("Native voice worker returned no PCM on retry");
                return;
            }catch(SynthesisCancelledException ce){throw ce;}
            catch(Exception retry){throw retry;}
        }
    }

    // Drives the persistent native worker. Returns total PCM bytes, or -1 if the
    // worker had to be restarted and produced nothing (caller falls back).
    private static int nativeSynthesize(Context c,Voice v,byte[] input,int tone,int speed,NativeTts.PcmSink sink,int epoch)throws Exception{
        long h=ensureNativeWorker(c,v);
        return NativeTts.nativeSynthesize(h,input,input.length,tone,speed,pcmScratch,PCM_BUFFER_BYTES,sink,epoch);
    }

    private static synchronized long ensureNativeWorker(Context c,Voice v)throws Exception{
        if(nativeHandle!=0&&v.id.equals(nativeVoiceId)&&NativeTts.nativeIsAlive(nativeHandle))return nativeHandle;
        dropNativeWorker();
        File nativeDir=new File(c.getApplicationInfo().nativeLibraryDir);
        File workerExe=new File(prefix,"drive_c/rs/worker_"+v.host);
        if(!workerExe.isFile())throw new IOException("Persistent voice worker missing: "+workerExe.getName());
        File unixDir=new File(rt,"lib/wine/aarch64-unix");
        File wineDir=new File(rt,"lib/wine");
        long h=NativeTts.nativeStartWorker(
                new File(nativeDir,"libwine.so").getAbsolutePath(),
                "C:\\rs\\worker_"+v.host,
                v.id,prefix.getAbsolutePath(),unixDir.getAbsolutePath(),wineDir.getAbsolutePath(),
                nativeDir.getAbsolutePath(),base.getAbsolutePath(),new File(c.getCacheDir(),"wine-tmp").getAbsolutePath());
        if(h==0)throw new IOException("Native worker failed to start for "+v.id);
        if(pcmScratch==null)pcmScratch=ByteBuffer.allocateDirect(PCM_BUFFER_BYTES);
        nativeHandle=h;nativeVoiceId=v.id;
        return h;
    }

    // synchronized: rapid focus changes can fire cancel() from onStop AND from an
    // in-flight utterance's generation-check at the same time.  Without the lock
    // both threads pass the nativeHandle!=0 check and call nativeStopWorker twice,
    // double-unref'ing the native worker and freeing it early (crash).  The lock
    // makes the check-and-clear atomic.  Ordering LOCK->class-monitor->g_lock is
    // consistent with ensureNativeWorker, so no deadlock.
    static synchronized void dropNativeWorker(){if(nativeHandle!=0){NativeTts.nativeStopWorker(nativeHandle);nativeHandle=0;nativeVoiceId=null;}}

    // The shared wineserver is owned exclusively by the native layer
    // (nativeStartWorker -> ensure_wineserver).  The Java driver must NOT start
    // its own: two servers binding one WINEPREFIX makes the second exit 2, which
    // was the "wineserver exit 2 / no speech" failure.  Nothing here to do.
    private static void warmNativeServer(){
        // Cheap: ask the native layer to bring up the shared wineserver early so
        // the very first utterance doesn't pay the server-start cost.  Safe to
        // call repeatedly; native no-ops if the server is already alive.
        try{NativeTts.nativeWarmServer();}catch(Throwable ignored){}
    }

    private static String envValue(Map<String,String> env,String key){return String.valueOf(env.get(key));}
    private static String linkTarget(File f){try{return Os.readlink(f.getAbsolutePath());}catch(Exception e){return "<not-symlink: "+e.getClass().getSimpleName()+">";}}
    private static String tail(File f,int max){if(!f.isFile())return "<missing>";try(RandomAccessFile r=new RandomAccessFile(f,"r")){long start=Math.max(0,r.length()-max);r.seek(start);byte[] b=new byte[(int)(r.length()-start)];r.readFully(b);return new String(b,StandardCharsets.UTF_8);}catch(Exception e){return "<read error: "+e+">";}}
    static void cancel(){
        cancelEpoch.incrementAndGet();
        try{NativeTts.nativeSetEpoch(cancelEpoch.get());}catch(Throwable ignored){}
        // Saathi-style in-place stop: do NOT tear the worker down on cancel.  The
        // in-flight synthesis thread observes the epoch change, sends an abort to
        // the warm worker, and DRAINS+discards its remaining audio, leaving the
        // worker idle and warm for immediate reuse.  Discarding the leftover bytes
        // kills the "announces the previously-focused element" bug; skipping the
        // re-fork kills the navigation heaviness.  dropNativeWorker() (real
        // teardown) is still used on voice switch, error recovery, and shutdown.
        Process p=active;if(p!=null)p.destroyForcibly();active=null;
    }
    static void closeRuntime(Context c){cancel();dropNativeWorker();Process p=server;if(p!=null)p.destroyForcibly();server=null;try{NativeTts.nativeStopServer();}catch(Throwable ignored){}}
    static Charset charsetFor(int cp){return charset(cp);}

    static boolean isVoiceDownloaded(Context c,Voice v){synchronized(LOCK){if(prefix==null){base=c.getFilesDir();rt=base;prefix=new File(base,"prefix");}return new File(prefix,"drive_c/rs/payload/"+v.folder+"/G22/w.bin").isFile();}}
    private static void ensureVoice(Voice v)throws Exception{if(!new File(prefix,"drive_c/rs/payload/"+v.folder+"/G22/w.bin").isFile())throw new IOException("Voice pack not downloaded. Open the voice manager and download it first.");}
    static void cancelDownload(){HttpURLConnection c=activeDownload;if(c!=null)c.disconnect();}
    static void deleteVoice(Context c,Voice v)throws Exception{
        synchronized(LOCK){prepare(c);File payload=new File(prefix,"drive_c/rs/payload");File target=new File(payload,v.folder);String root=payload.getCanonicalPath()+File.separator;if(!target.getCanonicalPath().startsWith(root))throw new SecurityException("Unsafe voice folder");erase(target);}
    }
    static void downloadVoice(Context c,Voice v,AtomicBoolean cancelled,DownloadProgressListener listener)throws Exception{
        synchronized(LOCK){
            prepare(c);File payload=new File(prefix,"drive_c/rs/payload");File ready=new File(payload,v.folder+"/G22/w.bin");if(ready.isFile())return;
            if(!v.url.startsWith("https://files.accessmind.io/rsp-voices/Windows/"))throw new SecurityException("Unapproved voice package host");
            File temp=new File(base,v.id.replaceAll("[^A-Za-z0-9_-]","_")+".part");MessageDigest sha=MessageDigest.getInstance("SHA-256");HttpURLConnection connection=(HttpURLConnection)new URL(v.url).openConnection();connection.setConnectTimeout(15000);connection.setReadTimeout(10000);activeDownload=connection;
            try(InputStream in=connection.getInputStream();FileOutputStream out=new FileOutputStream(temp)){
                if(!connection.getURL().getProtocol().equalsIgnoreCase("https")||!connection.getURL().getHost().equalsIgnoreCase("files.accessmind.io"))throw new SecurityException("Voice download redirected to an unapproved host");
                byte[] buf=new byte[65536];int n;long total=0;while((n=in.read(buf))!=-1){if(cancelled!=null&&cancelled.get())throw new InterruptedIOException("Voice download cancelled");total+=n;if(total>v.size+1024)throw new IOException("Voice archive exceeds catalog size");sha.update(buf,0,n);out.write(buf,0,n);if(listener!=null)listener.onProgress(total,v.size);}
            }catch(Exception e){temp.delete();if(cancelled!=null&&cancelled.get())throw new CancellationException("Voice download cancelled");throw e;}
            finally{connection.disconnect();activeDownload=null;}
            if(cancelled!=null&&cancelled.get()){temp.delete();throw new CancellationException("Voice download cancelled");}
            if(!hex(sha.digest()).equalsIgnoreCase(v.sha)){temp.delete();throw new SecurityException("Voice archive SHA-256 mismatch");}
            try(ZipFile zip=new ZipFile(temp)){
                ZipEntry me=zip.getEntry("manifest.json");if(me==null)throw new IOException("Voice manifest missing");JSONObject manifest=new JSONObject(new String(readAll(zip.getInputStream(me)),StandardCharsets.UTF_8));
                if(!v.id.equals(manifest.getString("packageId")))throw new SecurityException("Voice ID mismatch");if(!("data-"+manifest.getJSONObject("vtpath").getString("folder")).equals(v.folder))throw new SecurityException("Voice folder mismatch");
                String allowed=payload.getCanonicalPath()+File.separator;Enumeration<? extends ZipEntry> en=zip.entries();byte[] buf=new byte[32768];while(en.hasMoreElements()){ZipEntry z=en.nextElement();String name=z.getName().replace('\\','/');if(!name.startsWith("payload/")||z.isDirectory())continue;String rel=name.substring(8);if(rel.startsWith("/")||rel.contains("../"))throw new SecurityException("Unsafe voice path");File out=new File(payload,rel);if(!out.getCanonicalPath().startsWith(allowed))throw new SecurityException("Voice path escape");File parent=out.getParentFile();if(parent!=null)parent.mkdirs();try(InputStream src=zip.getInputStream(z);FileOutputStream dest=new FileOutputStream(out)){int k;while((k=src.read(buf))!=-1)dest.write(buf,0,k);}}
            }finally{temp.delete();}
            if(!ready.isFile())throw new IOException("Voice payload incomplete after verified extraction");
        }
    }

    private static Charset charset(int cp){
        switch(cp){
            // ISCII code pages (Devanagari 57002, Bengali 57003) are not part of
            // the standard "windows-NNNN" set; resolve them by name where the
            // runtime provides an ISCII converter.
            case 57002:case 57003:return iscii();
            // 28604 is the engine's id for its Latin-based Welsh/Irish encoding.
            case 28604:return Charset.forName("windows-1252");
            case 932:return Charset.forName("Shift_JIS");case 936:return Charset.forName("GBK");case 949:return Charset.forName("x-windows-949");case 950:return Charset.forName("Big5");case 65001:return StandardCharsets.UTF_8;default:return Charset.forName("windows-"+cp);}
    }
    private static Charset iscii(){
        for(String name:new String[]{"x-ISCII91","ISCII91","windows-57002","windows-57003"}){
            try{return Charset.forName(name);}catch(Exception ignored){}
        }
        throw new java.nio.charset.UnsupportedCharsetException("ISCII");
    }

    private static void extractStandaloneBundle(Context c,File files,File prefix)throws Exception{
        String filesRoot=files.getCanonicalPath()+File.separator,prefixRoot=prefix.getCanonicalPath()+File.separator;
        try(ZipInputStream zip=new ZipInputStream(c.getAssets().open("standalone-runtime.zip"))){ZipEntry e;byte[] b=new byte[32768];while((e=zip.getNextEntry())!=null){String n=e.getName().replace('\\','/');File root;String rel;if(n.startsWith("rt/")){root=files;rel=n.substring(3);}else if(n.startsWith("prefix/")){root=prefix;rel=n.substring(7);}else{root=files;rel=n;}if(rel.isEmpty()){zip.closeEntry();continue;}if(rel.startsWith("/")||rel.contains("../"))throw new SecurityException("Unsafe runtime member");File out=new File(root,rel);String path=out.getCanonicalPath();String allowed=root==files?filesRoot:prefixRoot;if(!path.startsWith(allowed))throw new SecurityException("Runtime path escaped");if(e.isDirectory()){out.mkdirs();zip.closeEntry();continue;}File parent=out.getParentFile();if(parent!=null)parent.mkdirs();try(FileOutputStream dest=new FileOutputStream(out)){int k;while((k=zip.read(b))!=-1)dest.write(b,0,k);}zip.closeEntry();}}
    }


    private static void linkNativeRuntime(Context c)throws Exception {
        File nativeDir=new File(c.getApplicationInfo().nativeLibraryDir);File runtimeLib=new File(rt,"lib");runtimeLib.mkdirs();
        linkNative(new File(nativeDir,"libandroid-spawn.so"),new File(runtimeLib,"libandroid-spawn.so"));
        linkNative(new File(nativeDir,"libc++_shared.so"),new File(runtimeLib,"libc++_shared.so"));
        File unix=new File(rt,"lib/wine/aarch64-unix");unix.mkdirs();File builtin=new File(rt,"lib/wine/aarch64-windows");builtin.mkdirs();
        File sys=new File(prefix,"drive_c/windows/system32");sys.mkdirs();File rs=new File(prefix,"drive_c/rs"),engines=new File(rs,"engines");rs.mkdirs();engines.mkdirs();
        File[] libs=nativeDir.listFiles((d,n)->n.endsWith(".so"));if(libs==null)throw new IOException("Native library directory empty");
        for(File lib:libs){String n=lib.getName();
            if(n.startsWith("libpe_dll_")&&n.endsWith(".so")){String win=n.substring(10,n.length()-3);linkNative(lib,new File(builtin,win));linkNative(lib,new File(sys,win));if(win.startsWith("vt_"))linkNative(lib,new File(engines,win));continue;}
            if(n.startsWith("libpe_sys_")&&n.endsWith(".so")){String win=n.substring(10,n.length()-3);linkNative(lib,new File(sys,win));continue;}
            if(n.startsWith("libpe_host_")&&n.endsWith(".so")){String win=n.substring(11,n.length()-3);linkNative(lib,new File(rs,win));continue;}
            if(n.startsWith("libpe_worker_")&&n.endsWith(".so")){String win=n.substring(13,n.length()-3);linkNative(lib,new File(rs,"worker_"+win));continue;}
        }
        if(!new File(nativeDir,"libwine.so").isFile()||!new File(nativeDir,"libwineserver.so").isFile()
                ||!new File(unix,"ntdll.so").isFile()||!new File(builtin,"ntdll.dll").isFile()
                ||!new File(engines,"vt_bre.dll").isFile()||!new File(rs,"v000.exe").isFile())
            throw new IOException("Native PE/runtime link staging incomplete");
    }
    private static void linkNative(File source,File target)throws Exception {
        if(!source.isFile())throw new IOException("Missing packaged Wine binary: "+source.getName());
        File parent=target.getParentFile();if(parent!=null)parent.mkdirs();
        if(target.exists()||isSymlink(target))target.delete();
        Os.symlink(source.getAbsolutePath(),target.getAbsolutePath());
    }

    private static void copyTree(File from,File to)throws Exception{if(from.isDirectory()){to.mkdirs();File[] kids=from.listFiles();if(kids!=null)for(File kid:kids)copyTree(kid,new File(to,kid.getName()));}else{File parent=to.getParentFile();if(parent!=null)parent.mkdirs();try(InputStream in=new FileInputStream(from);FileOutputStream out=new FileOutputStream(to)){byte[] b=new byte[32768];int n;while((n=in.read(b))!=-1)out.write(b,0,n);}}}
    private static void erase(File f){if(!f.exists()&&!isSymlink(f))return;if(f.isDirectory()&&!isSymlink(f)){File[] c=f.listFiles();if(c!=null)for(File x:c)erase(x);}f.delete();}
    private static boolean isSymlink(File f){try{Os.readlink(f.getAbsolutePath());return true;}catch(Exception e){return false;}}
    private static void link(String target,File link)throws Exception{if(!link.exists()&&!isSymlink(link))Os.symlink(target,link.getAbsolutePath());}
    private static void linkOrCopy(File source,File target)throws Exception{if(target.exists())return;File parent=target.getParentFile();if(parent!=null)parent.mkdirs();try{Os.symlink(source.getAbsolutePath(),target.getAbsolutePath());}catch(Exception e){try(InputStream in=new FileInputStream(source);FileOutputStream out=new FileOutputStream(target)){byte[] b=new byte[32768];int n;while((n=in.read(b))!=-1)out.write(b,0,n);}}}

    private static byte[] readFile(File f)throws Exception{try(InputStream in=new FileInputStream(f)){return readAll(in);}}
    private static byte[] asset(Context c,String name)throws Exception{try(InputStream in=c.getAssets().open(name)){return readAll(in);}}
    private static byte[] readAll(InputStream in)throws Exception{try(InputStream source=in;ByteArrayOutputStream out=new ByteArrayOutputStream()){byte[] b=new byte[32768];int n;while((n=source.read(b))!=-1)out.write(b,0,n);return out.toByteArray();}}
    private static void writeFile(File f,byte[] b)throws Exception{File parent=f.getParentFile();if(parent!=null)parent.mkdirs();try(FileOutputStream out=new FileOutputStream(f)){out.write(b);}}
    private static String hex(byte[] b){StringBuilder s=new StringBuilder(b.length*2);for(byte x:b){int n=x&255;s.append("0123456789abcdef".charAt(n>>>4)).append("0123456789abcdef".charAt(n&15));}return s.toString();}
}
