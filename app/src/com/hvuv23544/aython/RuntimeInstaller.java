package com.hvuv23544.aython;

import android.content.Context;
import android.os.Build;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * 首次启动时把 Python 运行时铺到应用目录，然后把解释器拉起来。
 *
 * 目录约定：
 *   files/                       ← 应用目录（用户看到的 ~）
 *   files/python/lib/python311.zip        ← 标准库
 *   files/python/lib/python3.11/site-packages/ ← tkinter 兼容层、boot.py
 *
 * 扩展模块全部静态链进 libpython，所以这里没有 lib-dynload，
 * 也就绕开了 Android 10+ 禁止从可写目录 dlopen 的限制。
 */
final class RuntimeInstaller {

    static final String PY_VER = "3.11";
    static final String PY_TAG = "311";            // python311.zip / .stamp-py311
    private static final String STAMP = ".stamp-py" + PY_TAG + "-v1";

    interface Sink { void log(String s); }

    private RuntimeInstaller() {}

    static String abi() {
        String[] abis = Build.SUPPORTED_ABIS;
        if (abis != null && abis.length > 0) {
            for (String a : abis) {
                if ("arm64-v8a".equals(a) || "armeabi-v7a".equals(a) || "armeabi".equals(a)) return a;
            }
            return abis[0];
        }
        return "arm64-v8a";
    }

    static File pyHome(Context ctx) { return new File(AythonDirs.home(ctx), "python"); }

    /** 解包资源，可重复调用（有标记文件就跳过） */
    static boolean install(Context ctx, Sink sink) {
        try {
            File home = AythonDirs.home(ctx);
            File py = pyHome(ctx);
            File marker = new File(py, STAMP + "-" + abi());
            if (marker.exists()) return true;

            sink.log(Res.s(R.string.runtimeinstaller_01));
            deleteTree(py);
            File lib = new File(py, "lib");
            File site = new File(lib, "python" + PY_VER + "/site-packages");
            lib.mkdirs();
            site.mkdirs();

            copyAsset(ctx, "py/stdlib.zip", new File(lib, "python" + PY_TAG + ".zip"));
            copyTree(ctx, "py/app", site);
            marker.createNewFile();

            // 示例脚本（只在缺失时铺）
            copyIfAbsent(ctx, "py/samples/hello.py", new File(home, "hello.py"));
            copyIfAbsent(ctx, "py/samples/tkdemo.py", new File(home, "tkdemo.py"));
            // coder 的缺省签名；用户换成自己的秘钥时直接覆盖这个文件即可
            copyIfAbsent(ctx, "coder/general.p12", new File(home, "general.p12"));
            sink.log(Res.s(R.string.runtimeinstaller_02) + py.getAbsolutePath() + "\n");
            return true;
        } catch (Throwable t) {
            sink.log(Res.s(R.string.runtimeinstaller_03) + t + "\n");
            return false;
        }
    }

    /** 启动解释器线程（只启动一次） */
    static boolean ensureInterpreter(Context ctx, Sink sink) {
        if (!install(ctx, sink)) return false;
        AythonBridge.load();
        if (!AythonBridge.loaded) {
            sink.log(Res.s(R.string.runtimeinstaller_04) + AythonBridge.loadError + "\n");
            return false;
        }
        AythonBridge.nativeInit(pyHome(ctx).getAbsolutePath(),
                AythonDirs.home(ctx).getAbsolutePath(),
                ctx.getApplicationInfo().nativeLibraryDir);
        AythonBridge.nativeStart();
        return true;
    }

    /* ------------------------------------------------------------------ */

    private static void copyIfAbsent(Context ctx, String asset, File dst) {
        if (dst.exists()) return;
        try {
            copyAsset(ctx, asset, dst);
        } catch (Throwable ignored) { }
    }

    private static void copyTree(Context ctx, String assetDir, File dst) throws IOException {
        String[] kids = ctx.getAssets().list(assetDir);
        if (kids == null || kids.length == 0) {
            copyAsset(ctx, assetDir, dst);
            return;
        }
        if (!dst.exists() && !dst.mkdirs()) throw new IOException(Res.s(R.string.runtimeinstaller_05) + dst);
        for (String k : kids) copyTree(ctx, assetDir + "/" + k, new File(dst, k));
    }

    private static void copyAsset(Context ctx, String asset, File dst) throws IOException {
        File parent = dst.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();
        InputStream in = ctx.getAssets().open(asset);
        FileOutputStream out = new FileOutputStream(dst);
        try {
            byte[] buf = new byte[262144];
            int r;
            while ((r = in.read(buf)) > 0) out.write(buf, 0, r);
            out.flush();
        } finally {
            out.close();
            in.close();
        }
    }

    static boolean deleteTree(File f) {
        if (f == null) return true;
        if (!f.exists()) return true;
        File[] kids = f.listFiles();
        boolean ok = true;
        if (kids != null) for (File k : kids) ok &= deleteTree(k);
        return f.delete() && ok;
    }
}
