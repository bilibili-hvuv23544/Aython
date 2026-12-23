package com.hvuv23544.aython;

import android.content.Context;

/**
 * 文案取用入口。
 *
 * 命令行/界面上显示的文字全部在 res/values/strings.xml 里，编进 resources.arsc，
 * 代码里只留 {@code Res.s(R.string.xxx)}。MainActivity onCreate 第一件事就是 init。
 */
final class Res {

    private static Context app;

    private Res() {}

    static void init(Context c) {
        if (app == null && c != null) app = c.getApplicationContext();
    }

    static String s(int id) {
        if (app == null) return "";
        try {
            return app.getString(id);
        } catch (Throwable t) {
            return "";
        }
    }

    static String s(int id, Object... args) {
        if (app == null) return "";
        try {
            return app.getString(id, args);
        } catch (Throwable t) {
            return "";
        }
    }
}
