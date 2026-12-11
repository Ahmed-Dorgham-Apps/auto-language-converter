package org.planetblindtech.readspeakerport;

import java.nio.ByteBuffer;

/** Thin JNI bridge to librstts.so -- the persistent native voice worker. */
final class NativeTts {
    static {
        // librstts.so is unpacked by the Android loader from the APK's
        // nativeLibraryDir before any JNI method is called.
        System.loadLibrary("rstts");
    }

    // PCM sink invoked from native with a direct ByteBuffer holding `length`
    // bytes of 16-bit mono PCM at 22050 Hz.  Must not allocate.
    interface PcmSink { void onPcm(ByteBuffer pcm, int length); }

    // Starts the persistent worker. Returns an opaque handle (0 on failure).
    static native long nativeStartWorker(String libWine, String workerPath,
            String voiceId, String prefix, String unixDir, String wineDir,
            String nativeDir, String home, String tmpDir);

    // Synthesizes one utterance. `pcm` must be a direct ByteBuffer of capacity
    // pcmCap. `epoch` is the caller's cancellation epoch snapshot.
    //   returns >=0 : total PCM bytes delivered
    //   returns -3  : cancelled (epoch bumped); worker stays alive & reusable
    //   returns -1  : worker died (handle now invalid; caller must restart)
    static native int nativeSynthesize(long handle, byte[] text, int textLen,
            int pitch, int speed, ByteBuffer pcm, int pcmCap,
            PcmSink sink, long epoch);

    // Bump the native cancellation epoch so any in-flight utterance aborts
    // promptly WITHOUT tearing down the persistent worker.
    static native void nativeSetEpoch(long epoch);

    static native void nativeStopWorker(long handle);
    static native boolean nativeIsAlive(long handle);

    // Open the native file trace at $HOME (no logcat needed on-device).
    static native void nativeInitTrace(String home);

    // Bring up the shared wineserver early (idempotent; native no-ops if alive).
    static native void nativeWarmServer();

    // Tear down the shared wineserver at full runtime shutdown.
    static native void nativeStopServer();
}
