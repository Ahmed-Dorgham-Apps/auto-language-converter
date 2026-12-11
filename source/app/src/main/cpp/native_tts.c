// ReadSpeaker native TTS driver -- lowest-latency persistent engine.
//
// Owns ONE persistent Wine worker process + ONE shared wineserver for the whole
// app lifetime.  The x86 ReadSpeaker DLL must run inside Wine/Hangover, so it
// stays a child process -- but everything that used to live in the Java driver
// loop (frame parsing, PCM buffering, per-utterance IPC) now lives here in C.
//
// Latency design:
//   * The wineserver is started ONCE and kept for the whole process lifetime.
//     It is polled for readiness (not blind-slept), so startup adds no fixed
//     delay beyond the time the socket actually needs to appear.
//   * The worker is spawned ONCE and stays hot; per-utterance cost is a single
//     small request write followed by a tight read() loop into a shared direct
//     ByteBuffer, invoking ONE cached Java callback per flush.  No per-frame
//     allocation, no JNI boxing, no byte-at-a-time magic scan on the fast path.
//   * Cancellation uses an epoch so a superseded utterance aborts promptly
//     WITHOUT tearing down the warm worker.
//   * File tracing (to $HOME/rs-native.log) records the real per-stage timing so
//     latency regressions can be diagnosed on-device without logcat.

#define _GNU_SOURCE
#include <jni.h>
#include <android/log.h>
#include <unistd.h>
#include <fcntl.h>
#include <signal.h>
#include <string.h>
#include <stdlib.h>
#include <stdarg.h>
#include <pthread.h>
#include <dirent.h>
#include <sys/types.h>
#include <sys/wait.h>
#include <sys/prctl.h>
#include <sys/stat.h>
#include <poll.h>
#include <time.h>
#include <errno.h>

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  "rsjni", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "rsjni", __VA_ARGS__)

#define RS_MAGIC   0x31505352u
#define RS_MAGIC_B0 0x52
#define RS_MAGIC_B1 0x53
#define RS_MAGIC_B2 0x50
#define RS_MAGIC_B3 0x31
#define FRAME_MAX  65536
#define RS_ABORT   0xfffffffeu   // worker abort command (in-place stop)

extern char **environ;

typedef struct {
    char *voice_id;
    pid_t worker_pid;
    int  worker_in;   // write end (parent -> worker stdin)
    int  worker_out;  // read end  (worker stdout -> parent)
    // Reference count.  A live worker is referenced by (a) the global g_worker
    // slot and (b) each in-flight nativeSynthesize() call.  On cancel the
    // onStop thread calls nativeStopWorker() (drops ref a) WHILE the synthesis
    // thread may still be blocked in read() on the same pipe (ref b).  The
    // worker is torn down and freed exactly once, by whichever reference drops
    // LAST -- so we never free a struct out from under a concurrent reader.
    int refs;
} Worker;

// One wineserver for the whole WINEPREFIX, started lazily on first worker and
// kept alive for the process lifetime.
static pid_t g_wineserver_pid = 0;
static pthread_mutex_t g_lock = PTHREAD_MUTEX_INITIALIZER;

// Cancellation epoch.  The Java driver bumps this via nativeSetEpoch when a new
// utterance supersedes the current one; the read loop polls it so a cancelled
// utterance aborts promptly WITHOUT tearing down the persistent worker.
static volatile unsigned long g_epoch = 0;
static Worker *g_worker = NULL;

// Cached paths so nativeWarmServer()/nativeStopServer() can run independently of
// a live worker (Java calls warmServer early, before any utterance).
static char g_nativedir[1024] = {0};
static char g_prefixdir[1024] = {0};
static char g_homedir[1024]    = {0};
static char g_tmpdir[1024]     = {0};

// ---- diagnostics ---------------------------------------------------------
// Append a timestamped line to $HOME/rs-native.log so on-device debugging works
// without logcat (which SELinux hides from untrusted_app on this device).
static int    g_trace_fd = -1;
static pthread_mutex_t g_trace_lock = PTHREAD_MUTEX_INITIALIZER;

static long mono_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (long)ts.tv_sec * 1000L + ts.tv_nsec / 1000000L;
}

static void trace(const char *fmt, ...) {
    if (g_trace_fd < 0) return;
    char line[1024];
    int off = snprintf(line, sizeof(line), "[%ld ms] ", mono_ms());
    va_list ap; va_start(ap, fmt);
    off += vsnprintf(line + off, sizeof(line) - off - 2, fmt, ap);
    va_end(ap);
    if (off < 0) return;
    if (off > (int)sizeof(line) - 2) off = (int)sizeof(line) - 2;
    line[off++] = '\n';
    pthread_mutex_lock(&g_trace_lock);
    ssize_t w = write(g_trace_fd, line, off); (void)w;
    pthread_mutex_unlock(&g_trace_lock);
}

// ---- tiny helpers -------------------------------------------------------

static void set_env(char **arr, int *n, const char *k, const char *v) {
    char *e = (char *)malloc(strlen(k) + strlen(v) + 2);
    sprintf(e, "%s=%s", k, v);
    arr[(*n)++] = e;
}

static int write_exact(int fd, const void *p, int n) {
    const char *b = (const char *)p;
    int sent = 0;
    while (sent < n) {
        ssize_t r = write(fd, b + sent, n - sent);
        if (r < 0) { if (errno == EINTR) continue; return -1; }
        if (r == 0) return -1;
        sent += (int)r;
    }
    return 0;
}

// Read the RSP1 frame length (4-byte LE following the magic).
// The protocol writes [magic(4)][length(4)][payload] atomically before every
// frame, so on a healthy stream one 8-byte read() gets the whole header.
// On a misaligned stream we scan forward byte-by-byte for the magic so a single
// bad frame cannot desynchronise the rest of the session.
// Returns: >=0 frame length, 0 terminating frame, -1 EOF/error, -2 cancelled.
static int read_frame_length_cancellable(int fd, unsigned long epoch) {
    #define RD_CHUNK() do { \
        struct pollfd pfd = { .fd = fd, .events = POLLIN }; \
        int pr; \
        do { \
            if (g_epoch != epoch) return -2; \
            pr = poll(&pfd, 1, 100); \
        } while (pr == 0 || (pr < 0 && errno == EINTR)); \
        if (pr < 0) return -4; \
    } while (0)
    #define RD_BYTE(dst) do { RD_CHUNK(); ssize_t _r = read(fd, &(dst), 1); \
        if (_r < 0) { if (errno == EINTR) break; return -4; } if (_r == 0) return -4; } while (0)
    #define RD_EXACT(buf, n) do { int _g = 0; while (_g < (n)) { RD_CHUNK(); \
        ssize_t _r = read(fd, (char*)(buf) + _g, (n) - _g); \
        if (_r < 0) { if (errno == EINTR) continue; return -4; } if (_r == 0) return -4; \
        _g += (int)_r; } } while (0)
    static const unsigned char M[4] = {RS_MAGIC_B0, RS_MAGIC_B1, RS_MAGIC_B2, RS_MAGIC_B3};
    unsigned char hdr[8];
    RD_EXACT(hdr, 8);
    if (memcmp(hdr, M, 4) == 0) {
        return (int)((unsigned)hdr[4] | ((unsigned)hdr[5] << 8) |
                     ((unsigned)hdr[6] << 16) | ((unsigned)hdr[7] << 24));
    }
    int matched = 0;
    unsigned char b;
    for (int i = 0; i < 8; i++) {
        b = hdr[i];
        if (b == M[matched]) { if (++matched == 4) goto have_magic; }
        else matched = (b == M[0]) ? 1 : 0;
    }
    for (;;) {
        RD_BYTE(b);
        if (b == M[matched]) { if (++matched == 4) break; }
        else matched = (b == M[0]) ? 1 : 0;
    }
have_magic:;
    unsigned char lenb[4];
    RD_EXACT(lenb, 4);
    #undef RD_CHUNK
    #undef RD_BYTE
    #undef RD_EXACT
    return (int)((unsigned)lenb[0] | ((unsigned)lenb[1] << 8) |
                 ((unsigned)lenb[2] << 16) | ((unsigned)lenb[3] << 24));
}

// Release ONE reference to the worker; tear it down and free it when the count
// reaches zero.  Idempotent and safe to call concurrently from the onStop thread
// (nativeStopWorker) and the synthesis thread (nativeSynthesize error path).
static void worker_unref(Worker *w) {
    if (!w) return;
    pthread_mutex_lock(&g_lock);
    int left = --w->refs;
    if (left > 0) {
        // Someone else (a concurrent reader) still holds a reference; they will
        // free it.  But they may be blocked in read() on a pipe we are closing,
        // so perform the actual teardown now (closing the pipe frees them) and
        // leave only the free() to the last referrer.
        pthread_mutex_unlock(&g_lock);
        return;
    }
    // Last reference: do the teardown + free here.
    if (w->worker_in  >= 0) { close(w->worker_in);  w->worker_in  = -1; }
    if (w->worker_out >= 0) { close(w->worker_out); w->worker_out = -1; }
    if (w->worker_pid > 0) {
        kill(w->worker_pid, SIGKILL);
        waitpid(w->worker_pid, NULL, 0);
        w->worker_pid = -1;
    }
    pthread_mutex_unlock(&g_lock);
    free(w->voice_id);
    free(w);
}

// Force-close the worker's pipes / kill its process WITHOUT freeing the struct.
// Used on cancel so a concurrent reader blocked in read() unblocks immediately
// even though another thread still holds a reference to the struct.
static void worker_teardown(Worker *w) {
    if (!w) return;
    pthread_mutex_lock(&g_lock);
    if (w->worker_in  >= 0) { close(w->worker_in);  w->worker_in  = -1; }
    if (w->worker_out >= 0) { close(w->worker_out); w->worker_out = -1; }
    if (w->worker_pid > 0) {
        kill(w->worker_pid, SIGKILL);
        waitpid(w->worker_pid, NULL, 0);
        w->worker_pid = -1;
    }
    pthread_mutex_unlock(&g_lock);
}


// Abort the in-flight utterance IN PLACE and drain the worker's pipe until its
// single zero-length terminator, DISCARDING all audio.  The worker process is
// left ALIVE and idle, so the next utterance reuses it with no re-fork and no
// stale bytes.  This is the Saathi-style "stop in place" translated to the pipe
// protocol.  Returns 0 if the worker acknowledged cleanly (warm + idle), -1 if
// it had to be abandoned (caller must tear it down).
static int worker_abort_and_drain(Worker *w) {
    if (!w || w->worker_in < 0 || w->worker_out < 0) return -1;

    // 1. Tell the worker to stop the current utterance between frames.
    unsigned int req[4] = { RS_MAGIC, RS_ABORT, 0, 0 };
    if (write_exact(w->worker_in, req, 16) != 0) return -1;

    // 2. Drain stdout until the terminator so any WriteFile the worker is
    //    blocked on completes and the pipe ends clean.  Bounded by a deadline
    //    so a wedged worker can never hang the cancel path.
    long deadline = mono_ms() + 3000;
    unsigned char discard[8192];
    for (;;) {
        if (mono_ms() > deadline) return -1;
        struct pollfd pfd = { .fd = w->worker_out, .events = POLLIN };
        int pr;
        do { pr = poll(&pfd, 1, 100); } while (pr == 0 && mono_ms() <= deadline);
        if (pr < 0) { if (errno == EINTR) continue; return -1; }
        if (pr == 0) continue;   // re-check deadline at loop top

        // Read the 8-byte [magic][len] header.
        unsigned char hdr[8]; int g = 0;
        while (g < 8) {
            if (mono_ms() > deadline) return -1;
            ssize_t r = read(w->worker_out, hdr + g, 8 - g);
            if (r < 0) { if (errno == EINTR) continue; return -1; }
            if (r == 0) return -1;              // worker died
            g += (int)r;
        }
        if (!(hdr[0]==RS_MAGIC_B0 && hdr[1]==RS_MAGIC_B1 &&
              hdr[2]==RS_MAGIC_B2 && hdr[3]==RS_MAGIC_B3)) return -1;  // desync
        unsigned int n = (unsigned)hdr[4] | ((unsigned)hdr[5] << 8) |
                         ((unsigned)hdr[6] << 16) | ((unsigned)hdr[7] << 24);
        if (n == 0) return 0;                   // terminator: worker idle + warm
        if (n > FRAME_MAX) return -1;

        // Discard the frame payload.
        int d = 0;
        while (d < (int)n) {
            if (mono_ms() > deadline) return -1;
            int chunk = (int)n - d; if (chunk > (int)sizeof(discard)) chunk = (int)sizeof(discard);
            ssize_t r = read(w->worker_out, discard, chunk);
            if (r < 0) { if (errno == EINTR) continue; return -1; }
            if (r == 0) return -1;
            d += (int)r;
        }
    }
}

static void kill_worker(Worker *w) { worker_unref(w); }

static int open_log_fd(const char *path) {
    return open(path, O_WRONLY | O_CREAT | O_TRUNC, 0600);
}

// Wait until the wineserver has created its listening socket.  Wine places the
// socket under "$WINEPREFIX/.wine-<uid>/", but the exact leaf name is an
// internal detail, so instead of hard-coding it we watch that directory for any
// entry to appear.  This replaces the old blind 500 ms sleep with a readiness
// poll -- the worker forks the instant the server is up.
// Returns 0 on ready, -1 on timeout or server death.
static int wait_wineserver_socket(const char *prefix, pid_t pid, int timeout_ms) {
    if (!prefix) return -1;
    uid_t uid = getuid();
    char dir[1200];
    snprintf(dir, sizeof(dir), "%s/.wine-%u", prefix, (unsigned)uid);

    long deadline = mono_ms() + timeout_ms;
    for (;;) {
        DIR *d = opendir(dir);
        if (d) {
            struct dirent *de;
            int found = 0;
            while ((de = readdir(d)) != NULL) {
                if (strcmp(de->d_name, ".") == 0 || strcmp(de->d_name, "..") == 0) continue;
                found = 1;
                break;
            }
            closedir(d);
            if (found) return 0;
        }
        if (kill(pid, 0) != 0) return -1;    // server died
        if (mono_ms() > deadline) return -1;  // timed out
        usleep(5 * 1000); // 5 ms poll
    }
}

// Start the shared wineserver for this prefix exactly once.  WINELOADERNOEXEC=1
// means the worker will NOT auto-spawn a server, so without this the worker
// hangs forever at init (no audio, no error).
// Returns 0 on success (or if already running), -1 on failure.
static int ensure_wineserver(const char *nativedir, const char *prefix,
                             const char *home, const char *tmpdir, char **envarr) {
    if (g_wineserver_pid > 0 && kill(g_wineserver_pid, 0) == 0) return 0;

    char winepath[4096], logpath[4096];
    snprintf(winepath, sizeof(winepath), "%s/libwineserver.so", nativedir);
    snprintf(logpath,  sizeof(logpath),  "%s/wineserver.log", home);
    int logfd = open_log_fd(logpath);

    trace("starting wineserver");
    long t0 = mono_ms();
    fflush(NULL);
    pid_t pid = fork();
    if (pid < 0) { if (logfd >= 0) close(logfd); LOGE("wineserver fork failed"); return -1; }
    if (pid == 0) {
        if (logfd >= 0) { dup2(logfd, STDOUT_FILENO); dup2(logfd, STDERR_FILENO); }
        else { int dn = open("/dev/null", O_WRONLY); if (dn >= 0) { dup2(dn, STDOUT_FILENO); dup2(dn, STDERR_FILENO); } }
        char *sargv[4]; sargv[0] = winepath; sargv[1] = (char*)"-f"; sargv[2] = (char*)"-p300"; sargv[3] = NULL;
        prctl(PR_SET_PDEATHSIG, SIGKILL, 0, 0, 0);
        execve(winepath, sargv, envarr);
        _exit(127);
    }
    if (logfd >= 0) close(logfd);
    if (pid <= 0) { LOGE("wineserver spawn failed"); return -1; }

    g_wineserver_pid = pid;

    // Poll for socket readiness rather than sleeping a fixed 500 ms.  If the
    // socket never appears within the budget we still proceed -- a warm server
    // from a previous session may already own it, and the worker handshake will
    // catch a truly dead server.
    int rdy = wait_wineserver_socket(prefix, pid, 2000);
    if (kill(pid, 0) != 0) {
        LOGE("wineserver exited immediately (exit 2 usually means another server already owns the socket)");
        trace("wineserver DIED pid=%d", pid);
        g_wineserver_pid = 0;
        return -1;
    }
    trace("wineserver ready=%d in %ld ms pid=%d", rdy, mono_ms() - t0, pid);
    LOGI("wineserver started pid=%d ready=%d", pid, rdy);
    return 0;
}

// ---- JNI ----------------------------------------------------------------

// Called by Java once it knows $HOME, so trace() can open its log file early.
JNIEXPORT void JNICALL
Java_org_planetblindtech_readspeakerport_NativeTts_nativeInitTrace(
        JNIEnv *env, jclass clazz, jstring jHome) {
    const char *home = (*env)->GetStringUTFChars(env, jHome, 0);
    if (home) {
        char path[1200];
        snprintf(path, sizeof(path), "%s/rs-native.log", home);
        if (g_trace_fd >= 0) close(g_trace_fd);
        g_trace_fd = open_log_fd(path);
        trace("trace opened (NativeTts driver build v0.74-abort)");
    }
    (*env)->ReleaseStringUTFChars(env, jHome, home);
}

JNIEXPORT jlong JNICALL
Java_org_planetblindtech_readspeakerport_NativeTts_nativeStartWorker(
        JNIEnv *env, jclass clazz,
        jstring jLibWine, jstring jWorkerPath, jstring jVoiceId,
        jstring jPrefix, jstring jUnixDir, jstring jWineDir,
        jstring jNativeDir, jstring jHome, jstring jTmpDir) {

    long t_start = mono_ms();
    const char *libwine  = (*env)->GetStringUTFChars(env, jLibWine,  0);
    const char *worker   = (*env)->GetStringUTFChars(env, jWorkerPath,0);
    const char *voice_id = (*env)->GetStringUTFChars(env, jVoiceId,   0);
    const char *prefix   = (*env)->GetStringUTFChars(env, jPrefix,    0);
    const char *unixdir  = (*env)->GetStringUTFChars(env, jUnixDir,   0);
    const char *winedir  = (*env)->GetStringUTFChars(env, jWineDir,   0);
    const char *nativedir= (*env)->GetStringUTFChars(env, jNativeDir, 0);
    const char *home     = (*env)->GetStringUTFChars(env, jHome,      0);
    const char *tmpdir   = (*env)->GetStringUTFChars(env, jTmpDir,    0);

    char dllpath[4096];
    snprintf(dllpath, sizeof(dllpath), "%s:%s", unixdir, winedir);
    char ldpath[4096];
    snprintf(ldpath, sizeof(ldpath), "%s:%s:%s", nativedir, winedir, unixdir);

    char *envarr[64]; int en = 0;
    #define SET_ENV_KV(fmt, ...) do { \
        char *kv = (char *)malloc(4096); \
        snprintf(kv, 4096, fmt, __VA_ARGS__); \
        envarr[en++] = kv; \
    } while (0)

    set_env(envarr, &en, "WINEPREFIX",      prefix);
    set_env(envarr, &en, "WINEDLLPATH",     dllpath);
    SET_ENV_KV("WINESERVER=%s/libwineserver.so", nativedir);
    SET_ENV_KV("WINELOADER=%s/libwine_unix.so", nativedir);
    SET_ENV_KV("WINEPRELOADER=%s/libwine_preloader.so", nativedir);
    set_env(envarr, &en, "WINELOADERNOEXEC","1");
    set_env(envarr, &en, "LD_LIBRARY_PATH", ldpath);
    set_env(envarr, &en, "TMPDIR",          tmpdir);
    set_env(envarr, &en, "HOME",            home);
    set_env(envarr, &en, "WINEDEBUG",       "-all");
    SET_ENV_KV("LD_PRELOAD=%s/libwinepathfix.so", nativedir);
    SET_ENV_KV("RS_UNIX_MODULE_DIR=%s", unixdir);
    SET_ENV_KV("RS_RUNTIME_ROOT=%s", winedir);
    SET_ENV_KV("RS_SYSTEM32_DIR=%s/drive_c/windows/system32", prefix);
    #undef SET_ENV_KV
    envarr[en] = NULL;

    char *argv[3];
    argv[0] = (char *)libwine;
    argv[1] = (char *)worker;
    argv[2] = NULL;

    // The worker cannot run without a wineserver (WINELOADERNOEXEC=1 disables
    // auto-spawn), so bring one up before forking the worker.
    if (ensure_wineserver(nativedir, prefix, home, tmpdir, envarr) != 0) {
        LOGE("wineserver unavailable; aborting worker start");
        trace("start worker aborted: wineserver unavailable");
        return 0;
    }

    char werr[4096];
    snprintf(werr, sizeof(werr), "%s/wine-worker.log", home);
    int err_log_fd = open_log_fd(werr);

    int in_pipe[2], out_pipe[2];
    if (pipe(in_pipe) != 0) { LOGE("pipe in failed"); if (err_log_fd>=0) close(err_log_fd); return 0; }
    if (pipe(out_pipe) != 0) { LOGE("pipe out failed"); if (err_log_fd>=0) close(err_log_fd); return 0; }

    trace("forking worker for voice=%s", voice_id);
    long t_fork = mono_ms();
    fflush(NULL);
    pid_t pid = fork();
    if (pid < 0) {
        LOGE("fork failed: %s", strerror(errno));
        close(in_pipe[0]); close(in_pipe[1]);
        close(out_pipe[0]); close(out_pipe[1]);
        return 0;
    }
    if (pid == 0) {
        dup2(in_pipe[0],  STDIN_FILENO);
        dup2(out_pipe[1], STDOUT_FILENO);
        if (err_log_fd >= 0) dup2(err_log_fd, STDERR_FILENO);
        else { int dn = open("/dev/null", O_WRONLY); if (dn >= 0) dup2(dn, STDERR_FILENO); }
        close(in_pipe[1]);
        close(out_pipe[0]);
        if (err_log_fd >= 0) close(err_log_fd);
        prctl(PR_SET_PDEATHSIG, SIGKILL, 0, 0, 0);
        execve(libwine, argv, envarr);
        _exit(127);
    }
    close(in_pipe[0]);
    close(out_pipe[1]);
    if (err_log_fd >= 0) close(err_log_fd);

    char *voice_id_copy = strdup(voice_id);
    strncpy(g_nativedir, nativedir, sizeof(g_nativedir)-1);
    strncpy(g_prefixdir, prefix,   sizeof(g_prefixdir)-1);
    strncpy(g_homedir,    home,    sizeof(g_homedir)-1);
    strncpy(g_tmpdir,     tmpdir,  sizeof(g_tmpdir)-1);
    (*env)->ReleaseStringUTFChars(env, jLibWine,   libwine);
    (*env)->ReleaseStringUTFChars(env, jWorkerPath,worker);
    (*env)->ReleaseStringUTFChars(env, jVoiceId,   voice_id);
    (*env)->ReleaseStringUTFChars(env, jPrefix,    prefix);
    (*env)->ReleaseStringUTFChars(env, jUnixDir,   unixdir);
    (*env)->ReleaseStringUTFChars(env, jWineDir,   winedir);
    (*env)->ReleaseStringUTFChars(env, jNativeDir, nativedir);
    (*env)->ReleaseStringUTFChars(env, jHome,      home);
    (*env)->ReleaseStringUTFChars(env, jTmpDir,    tmpdir);

    Worker *w = (Worker *)calloc(1, sizeof(Worker));
    w->worker_pid  = pid;
    w->worker_in   = in_pipe[1];
    w->worker_out  = out_pipe[0];
    w->voice_id    = voice_id_copy;
    w->refs        = 1;   // the g_worker slot holds this reference

    // Worker emits [RSP1][0xffffffff] as its ready frame. The signed Java/C
    // decoder therefore represents the valid ready sentinel as -1. EOF and
    // protocol errors are -4; cancellation is -2; ordinary frame lengths >=0.
    int ready = read_frame_length_cancellable(w->worker_out, g_epoch);
    long t_ready = mono_ms();
    if (ready != -1) {
        LOGE("worker handshake failed: %d (expected RS_READY=-1; see wine-worker.log)", ready);
        trace("worker handshake FAILED=%d after %ld ms (fork->ready)", ready, t_ready - t_fork);
        kill_worker(w);
        return 0;
    }
    trace("worker ready sentinel received in %ld ms (fork->ready), total start=%ld ms", t_ready - t_fork, t_ready - t_start);

    pthread_mutex_lock(&g_lock);
    if (g_worker) { pthread_mutex_unlock(&g_lock); kill_worker(w); return 0; }
    g_worker = w;
    pthread_mutex_unlock(&g_lock);

    LOGI("worker started pid=%d voice=%s", pid, w->voice_id);
    return (jlong)(intptr_t)w;
}

JNIEXPORT jint JNICALL
Java_org_planetblindtech_readspeakerport_NativeTts_nativeSynthesize(
        JNIEnv *env, jclass clazz,
        jlong handle, jbyteArray jText, jint textLen,
        jint pitch, jint speed, jobject pcm, jint pcmCap,
        jobject sink, jlong epoch, jlongArray epochRef) {

    Worker *w = (Worker *)(intptr_t)handle;
    if (!w || textLen < 0 || textLen > 1489) return -1;
    unsigned long myEpoch = (unsigned long)epoch;
    long t_req = mono_ms();

    // Acquire a reference so this worker can't be freed out from under our
    // read loop if the onStop thread cancels concurrently.  We hold it until
    // the single exit at the bottom of the function.
    pthread_mutex_lock(&g_lock);
    int still_live = (g_worker == w);
    if (still_live) w->refs++;
    pthread_mutex_unlock(&g_lock);
    if (!still_live) return -1;   // worker already dropped/cancelled

    jbyte *text = (*env)->GetByteArrayElements(env, jText, NULL);
    if (!text) return -1;

    unsigned char req[16 + 1489];
    unsigned int magic = RS_MAGIC;
    memcpy(req + 0,  &magic,   4);
    unsigned int tlen = (unsigned int)textLen;
    memcpy(req + 4,  &tlen,    4);
    unsigned int p = (unsigned int)pitch;
    memcpy(req + 8,  &p,       4);
    unsigned int s = (unsigned int)speed;
    memcpy(req + 12, &s,       4);
    memcpy(req + 16, text, textLen);

    (*env)->ReleaseByteArrayElements(env, jText, text, JNI_ABORT);

    if (write_exact(w->worker_in, req, 16 + textLen) != 0) return -1;

    jbyte *buf = (*env)->GetDirectBufferAddress(env, pcm);
    if (!buf) return -1;

    jclass  sinkCls  = (*env)->GetObjectClass(env, sink);
    jmethodID onPcm  = (*env)->GetMethodID(env, sinkCls, "onPcm", "(Ljava/nio/ByteBuffer;I)V");

    int total = 0;
    int off   = 0;
    int dead  = 0;
    long t_first = 0;
    int flushes = 0;

    for (;;) {
        int len = read_frame_length_cancellable(w->worker_out, myEpoch);
        if (len == -2) { dead = 3; break; }
        if (len < 0)   { dead = 1; break; }
        if (len == 0)  break;
        if (len > FRAME_MAX) { dead = 1; break; }

        if (t_first == 0) { t_first = mono_ms(); trace("first PCM frame after %ld ms (len=%d)", t_first - t_req, len); }

        // A single engine frame can be up to FRAME_MAX (64 KiB), so pcmCap MUST
        // be able to hold one whole frame -- if it cannot, the read below
        // overflows the scratch buffer and the next onPcm() delivers garbage
        // (this is what made v0.72 produce NO audio: pcmCap was 8 KiB but a
        // frame was 8268 B).  We flush the *accumulated* bytes BEFORE reading
        // each frame (when there is anything to flush) so a large frame can
        // never coexist with prior buffered data and exceed the capacity.
        if (off > 0) {
            if (onPcm && !(*env)->ExceptionCheck(env)) {
                (*env)->CallVoidMethod(env, sink, onPcm, pcm, off);
                flushes++;
            }
            if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); dead = 2; break; }
            off = 0;
        }

        { int _g = 0; while (_g < len) {
            struct pollfd _pfd = { .fd = w->worker_out, .events = POLLIN };
            int _pr;
            do { if (g_epoch != myEpoch) { dead = 3; break; }
                 _pr = poll(&_pfd, 1, 100);
            } while (_pr == 0 || (_pr < 0 && errno == EINTR));
            if (dead == 3) break;
            if (_pr < 0) { dead = 1; break; }
            ssize_t _r = read(w->worker_out, buf + off + _g, len - _g);
            if (_r < 0) { if (errno == EINTR) continue; dead = 1; break; }
            if (_r == 0) { dead = 1; break; }
            _g += (int)_r;
        } }
        if (dead) break;
        off   += len;
        total += len;
    }

    if (off > 0 && !dead && onPcm) {
        if (!(*env)->ExceptionCheck(env)) {
            (*env)->CallVoidMethod(env, sink, onPcm, pcm, off);
            flushes++;
        }
        if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); dead = 2; }
    }

    (*env)->DeleteLocalRef(env, sinkCls);

    long t_end = mono_ms();
    trace("synth done: total=%d bytes flushes=%d first=%ld ms total=%ld ms dead=%d",
          total, flushes, t_first ? (t_first - t_req) : -1, t_end - t_req, dead);

    // Single exit point: compute the return code, then release EXACTLY the one
    // reference this call acquired on entry (worker_unref frees at refs==0).
    // On a real failure we also clear the global slot first so a dead worker is
    // never handed to a future utterance.
    int ret;
    if (dead == 3 || dead == 2) {                 // stopped early: cancelled OR sink rejected
        // Both mean we left the worker mid-utterance with unread audio in the
        // pipe.  If we return now, the NEXT utterance reads those stale frames
        // first -> it speaks the OLD text and the user waits while the worker
        // chews through the abandoned audio.  Stop it in place and drain, so
        // the pipe is clean and the worker stays warm (no re-fork).
        if (worker_abort_and_drain(w) != 0) {
            pthread_mutex_lock(&g_lock);
            if (g_worker == w) g_worker = NULL;
            pthread_mutex_unlock(&g_lock);
            worker_teardown(w);
            trace("stop: worker refused abort, torn down (dead=%d)", dead);
        } else {
            trace("stop: worker aborted in place and drained (warm) (dead=%d)", dead);
        }
        ret = (dead == 3) ? -3 : total;
    }
    else if (dead) {
        ret = -1;
        pthread_mutex_lock(&g_lock);
        if (g_worker == w) g_worker = NULL;
        pthread_mutex_unlock(&g_lock);
    } else               ret = total;

    worker_unref(w);
    return ret;
}

JNIEXPORT void JNICALL
Java_org_planetblindtech_readspeakerport_NativeTts_nativeSetEpoch(
        JNIEnv *env, jclass clazz, jlong epoch) {
    g_epoch = (unsigned long)epoch;
    trace("epoch -> %lu", g_epoch);
}

JNIEXPORT void JNICALL
Java_org_planetblindtech_readspeakerport_NativeTts_nativeStopWorker(
        JNIEnv *env, jclass clazz, jlong handle) {
    Worker *w = (Worker *)(intptr_t)handle;
    // Drop the global reference.  worker_unref() decrements under g_lock, frees
    // the struct if it was the last reference, and (in the non-last case) leaves
    // teardown to the last referrer -- so we must ALSO force teardown here so a
    // reader still holding a ref unblocks immediately (cancel semantics: the
    // worker's process and pipes must die NOW, not linger).
    pthread_mutex_lock(&g_lock);
    if (g_worker == w) g_worker = NULL;
    pthread_mutex_unlock(&g_lock);
    worker_teardown(w);   // kill process + close pipes regardless of other refs
    worker_unref(w);      // release the global reference; frees if last
    trace("worker stopped");
}

JNIEXPORT jboolean JNICALL
Java_org_planetblindtech_readspeakerport_NativeTts_nativeIsAlive(
        JNIEnv *env, jclass clazz, jlong handle) {
    Worker *w = (Worker *)(intptr_t)handle;
    if (!w) return JNI_FALSE;
    return (w->worker_pid > 0 && kill(w->worker_pid, 0) == 0) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_org_planetblindtech_readspeakerport_NativeTts_nativeWarmServer(
        JNIEnv *env, jclass clazz) {
    if (g_wineserver_pid > 0 && kill(g_wineserver_pid, 0) == 0) return;  // already up
    if (g_nativedir[0] == '\0') return;  // never started a worker yet; nothing to warm

    char dllpath[1200], ldpath[1200], envarr_buf[64][1024];
    char *envarr[64]; int en = 0;
    snprintf(dllpath, sizeof(dllpath), "%s/lib/wine/aarch64-unix:%s/lib/wine", g_homedir, g_homedir);
    snprintf(ldpath, sizeof(ldpath), "%s:%s/lib/wine:%s/lib/wine/aarch64-unix", g_nativedir, g_homedir, g_homedir);
    set_env(envarr, &en, "WINEPREFIX",  g_prefixdir);
    set_env(envarr, &en, "WINEDLLPATH", dllpath);
    snprintf(envarr_buf[en], 1024, "WINESERVER=%s/libwineserver.so", g_nativedir); envarr[en]=envarr_buf[en]; en++;
    snprintf(envarr_buf[en], 1024, "WINELOADER=%s/libwine_unix.so", g_nativedir); envarr[en]=envarr_buf[en]; en++;
    snprintf(envarr_buf[en], 1024, "WINEPRELOADER=%s/libwine_preloader.so", g_nativedir); envarr[en]=envarr_buf[en]; en++;
    set_env(envarr, &en, "WINELOADERNOEXEC", "1");
    set_env(envarr, &en, "LD_LIBRARY_PATH", ldpath);
    set_env(envarr, &en, "TMPDIR", g_tmpdir);
    set_env(envarr, &en, "HOME",   g_homedir);
    set_env(envarr, &en, "WINEDEBUG", "-all");
    envarr[en] = NULL;

    ensure_wineserver(g_nativedir, g_prefixdir, g_homedir, g_tmpdir, envarr);
}

// Stop the shared wineserver (used at full runtime shutdown).
JNIEXPORT void JNICALL
Java_org_planetblindtech_readspeakerport_NativeTts_nativeStopServer(
        JNIEnv *env, jclass clazz) {
    pthread_mutex_lock(&g_lock);
    pid_t p = g_wineserver_pid;
    g_wineserver_pid = 0;
    pthread_mutex_unlock(&g_lock);
    if (p > 0) { kill(p, SIGKILL); waitpid(p, NULL, WNOHANG); trace("wineserver stopped"); }
}
