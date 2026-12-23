package com.hvuv23544.aython;

import android.content.Context;

import java.io.File;

/**
 * 应用目录的位置。
 *
 * 用户明确要求「应用目录不是私有目录」，所以根目录取外置的
 * /storage/emulated/0/Android/data/&lt;包名&gt;/files —— 文件管理器里能直接看到、
 * 也能用 pv app-storage 打开。外置存储不可用（极少数机器）才退回私有 files。
 */
final class AythonDirs {

    private AythonDirs() {}

    static File home(Context ctx) {
        try {
            File ext = ctx.getExternalFilesDir(null);
            if (ext != null) {
                //noinspection ResultOfMethodCallIgnored
                ext.mkdirs();
                return ext;
            }
        } catch (Throwable ignored) {
        }
        return ctx.getFilesDir();
    }

    /** 给用户看的一行说明，例如 /storage/emulated/0/Android/data/com.hvuv23544.aython/files */
    static String describe(Context ctx) {
        return home(ctx).getAbsolutePath();
    }
}
