package com.hvuv23544.aython;

import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Java 宿主与 CPython 解释器之间的唯一通道。
 *
 * 线程模型：
 *   - 解释器活在 native 线程里，是唯一持有 GIL 的线程；
 *   - Java 侧不直接调 Python，而是把「作业」塞进 JOBS 队列，
 *     由解释器线程自己 nextJob() 取走执行；
 *   - 所以所有 native 方法都只在解释器线程上被调用，天然没有并发问题。
 *
 * 加载顺序很重要：libpython 必须先于 libaython 载入，lib-dynload 里的
 * 扩展模块 dlopen 时才能按 soname 命中已经加载的实体。
 */
public final class AythonBridge {

    private static final String TAG = "AythonBridge";

    /**
     * 解释器 .so 的名字按 ABI 固定：libarmv8a / libarmv7a / libarmeabi。
     * 这里按设备实际支持的 ABI 顺序试，谁的产物在 APK 里就加载谁。
     */
    private static final String[] PY_SO_BY_ABI = {"armv8a", "armv7a", "armeabi"};

    /** 终端输入 / GUI 事件：Java 生产，Python 消费 */
    static final LinkedBlockingQueue<String> EVENTS = new LinkedBlockingQueue<>();

    static volatile boolean loaded = false;
    static volatile String loadError = null;

    private static final LinkedBlockingQueue<Job> JOBS = new LinkedBlockingQueue<>();
    private static final ConcurrentHashMap<Integer, Job> INFLIGHT = new ConcurrentHashMap<>();
    private static final AtomicInteger SEQ = new AtomicInteger(1);

    private AythonBridge() {}

    static void load() {
        if (loaded || loadError != null) return;
        Throwable last = null;
        for (String name : PY_SO_BY_ABI) {
            try {
                System.loadLibrary(name);
                System.loadLibrary("aython");
                loaded = true;
                loadedSo = name;
                return;
            } catch (Throwable t) {
                last = t;
            }
        }
        loadError = last == null ? "no interpreter .so" : last.toString();
        Log.e(TAG, "native load failed", last);
    }

    /** 实际加载到的解释器库名（armv8a / armv7a / armeabi） */
    static volatile String loadedSo = null;

    /* ------------------------------------------------------------------ */
    /* 作业队列                                                            */
    /* ------------------------------------------------------------------ */

    static final class Job {
        final int id = SEQ.getAndIncrement();
        final String kind, path, args;
        final CountDownLatch done = new CountDownLatch(1);
        volatile int rc = -1;

        Job(String kind, String path, String args) {
            this.kind = kind;
            this.path = path == null ? "" : path;
            this.args = args == null ? "" : args;
        }
    }

    /** 由 native（解释器线程）阻塞调用，取下一个作业 */
    static String[] nextJob() throws InterruptedException {
        Job j = JOBS.take();
        return new String[]{j.kind, j.path, j.args, String.valueOf(j.id)};
    }

    /** 解释器线程跑完一个作业后回调，唤醒等待方 */
    static void completeJob(int id, int rc) {
        Job j = INFLIGHT.remove(id);
        if (j != null) {
            j.rc = rc;
            j.done.countDown();
        }
    }

    static int runJob(String kind, String path, String args, int timeoutSec) {
        Job j = new Job(kind, path, args);
        INFLIGHT.put(j.id, j);
        JOBS.offer(j);
        try {
            if (!j.done.await(timeoutSec <= 0 ? Integer.MAX_VALUE : timeoutSec, TimeUnit.SECONDS)) {
                MainActivity a = MainActivity.get();
                if (a != null) a.write(Res.s(R.string.aythonbridge_01));
                return -1;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return -130;
        }
        return j.rc;
    }

    static int runFile(String path, String args) {
        return runJob("run", path, args, 0);
    }

    static int runCode(String code) {
        return runJob("code", code, "", 0);
    }

    /* ------------------------------------------------------------------ */
    /* native                                                             */
    /* ------------------------------------------------------------------ */

    /** homeDir = files/python；appDir = files；soDir = nativeLibraryDir */
    static native void nativeInit(String homeDir, String appDir, String soDir);

    static native void nativeStart();

    static native int nativeRunFile(String path, String[] argv, int jobId);

    static native int nativeRunCode(String code, int jobId);

    static native void nativeInterrupt();

    /**
     * 音频泵：把 ffmpeg 的 stdout（裸 PCM）喂给 AudioTrack。
     * native 线程两端都走 JNI：InputStream.read(byte[]) → AudioTrack.write(...)。
     */
    static native void nativeAudioPump(android.media.AudioTrack track,
                                       java.io.InputStream pcm, int bufBytes);

    static native void nativeAudioStop();

    /** ffmpeg 可执行文件（打包装成了 libffmpeg.so，才能被 exec） */
    static java.io.File ffmpegBinary() {
        MainActivity a = MainActivity.get();
        if (a == null) return null;
        String dir = a.getApplicationInfo().nativeLibraryDir;
        java.io.File f = new java.io.File(dir, "libffmpeg.so");
        if (f.canExecute()) return f;
        java.io.File alt = new java.io.File(a.filesDir(), "bin/ffmpeg");
        return alt.canExecute() ? alt : null;
    }

    /* ---- 以下由 native 层回调（解释器线程） ---- */

    static void onStdout(String s) {
        MainActivity a = MainActivity.get();
        if (a != null) a.write(s);
    }

    static void onTk(String json) {
        MainActivity a = MainActivity.get();
        if (a != null) a.onTk(json);
    }

    /** 阻塞等一个 GUI 事件，ms<=0 无限等 */
    static String pollTkEvent(int ms) {
        try {
            if (ms <= 0) return EVENTS.take();
            return EVENTS.poll(ms, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            return null;
        }
    }

    static void pushTkEvent(String json) {
        EVENTS.offer(json);
    }

    static String pickFile() {
        MainActivity a = MainActivity.get();
        return a == null ? null : a.pickFileBlocking("*/*");
    }

    static String pickFolder() {
        MainActivity a = MainActivity.get();
        return a == null ? null : a.pickTreeBlocking();
    }

    static void messageBox(String title, String msg) {
        MainActivity a = MainActivity.get();
        if (a != null) a.messageBoxBlocking(title, msg);
    }

    static String screenInfo() {
        MainActivity a = MainActivity.get();
        return a == null ? "1080x1920@3.0" : a.screenInfo();
    }

    static String appDirPath() {
        MainActivity a = MainActivity.get();
        return a == null ? "/" : a.filesDir().getAbsolutePath();
    }

    /** 读一个文件的文本内容，失败返回 null */
    static String readText(String path) {
        FileInputStream in = null;
        try {
            in = new FileInputStream(path);
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[65536];
            int r;
            while ((r = in.read(buf)) > 0) bo.write(buf, 0, r);
            return new String(bo.toByteArray(), "UTF-8");
        } catch (Throwable t) {
            return null;
        } finally {
            try { if (in != null) in.close(); } catch (Throwable ignored) { }
        }
    }
}
