package com.hvuv23544.aython;

import android.content.Context;
import android.graphics.Typeface;

/**
 * 字体：全局用用户给的 TerrarumSansBitmap（assets/fonts/terrarum.otf）。
 *
 * 它是位图风字体，放大到终端字号会有点糊，所以关掉了字体的额外行距，
 * 由各控件自己设行距；加载失败一律退回等宽。
 */
final class Fonts {

    private static Typeface tf;
    private static boolean tried;

    private Fonts() {}

    static Typeface mono(Context c) {
        if (!tried) {
            tried = true;
            try {
                tf = Typeface.createFromAsset(c.getAssets(), "fonts/terrarum.otf");
            } catch (Throwable t) {
                tf = null;
            }
        }
        return tf != null ? tf : Typeface.MONOSPACE;
    }
}
