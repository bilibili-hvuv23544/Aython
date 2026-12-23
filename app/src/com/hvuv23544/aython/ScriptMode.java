package com.hvuv23544.aython;

import android.content.Context;
import android.content.res.AssetManager;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * 「单脚本模式」。
 *
 * coder 打出来的 APK 在 assets/coder/main.py 放一个入口脚本（外加 coder/files 里的附属文件），
 * 启动时如果发现它，就不进终端交互循环，而是把脚本铺到应用目录里直接跑。
 * 本体 APK 没有这个文件，照旧进终端。
 */
final class ScriptMode {

    private static final String ENTRY = "coder/main.py";
    private static final String FILES = "coder/files";

    private ScriptMode() {}

    static boolean enabled(Context ctx) {
        try (InputStream in = ctx.getAssets().open(ENTRY)) {
            return in != null;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 跑脚本；返回解释器退出码 */
    static int run(MainActivity act) {
        try {
            File home = AythonDirs.home(act);
            AssetManager am = act.getAssets();

            File dst = new File(home, "__main__.py");
            try (InputStream in = am.open(ENTRY); FileOutputStream out = new FileOutputStream(dst)) {
                copy(in, out);
            }
            spillFiles(am, FILES, home);

            AythonBridge.load();
            if (!AythonBridge.loaded) {
                act.write(Res.s(R.string.scriptmode_01) + AythonBridge.loadError + "\n");
                return 1;
            }
            return AythonBridge.runFile(dst.getAbsolutePath(), "");
        } catch (Throwable t) {
            act.write(Res.s(R.string.scriptmode_02) + t + "\n");
            return 1;
        }
    }

    private static void spillFiles(AssetManager am, String dir, File home) throws IOException {
        String[] kids;
        try {
            kids = am.list(dir);
        } catch (IOException e) {
            return;
        }
        if (kids == null) return;
        for (String k : kids) {
            String path = dir + "/" + k;
            String[] sub;
            try {
                sub = am.list(path);
            } catch (IOException e) {
                continue;
            }
            if (sub != null && sub.length > 0) {
                File d = new File(home, k);
                //noinspection ResultOfMethodCallIgnored
                d.mkdirs();
                spillFiles(am, path, d);
            } else {
                try (InputStream in = am.open(path);
                     FileOutputStream out = new FileOutputStream(new File(home, k))) {
                    copy(in, out);
                }
            }
        }
    }

    private static void copy(InputStream in, FileOutputStream out) throws IOException {
        byte[] buf = new byte[1 << 16];
        int r;
        while ((r = in.read(buf)) > 0) out.write(buf, 0, r);
    }
}
