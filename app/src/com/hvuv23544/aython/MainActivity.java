package com.hvuv23544.aython;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.text.SpannableStringBuilder;
import android.text.style.BackgroundColorSpan;
import android.text.style.ForegroundColorSpan;
import android.view.inputmethod.InputMethodManager;
import android.text.method.ScrollingMovementMethod;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 全屏终端宿主。
 *
 * 界面：一大块输出区 + 一行功能键条（ESC CTRL ALT ↑ ↓ ← →）+ 一行输入框，
 * 外加一个覆盖在最上层的 Tk 层。没有 ActionBar、没有菜单、没有其它按钮。
 * CTRL / ALT 是粘滞修饰键：点亮后下一个字符被改写成控制字符 / ESC 前缀。
 * TAB / ^C / ^D 这类不常用的键仍藏在输入框长按里。
 */
public class MainActivity extends Activity {

    private static MainActivity INSTANCE;
    static MainActivity get() { return INSTANCE; }

    private static final int REQ_PICK_FILE = 0x51;
    private static final int REQ_PICK_TREE = 0x52;
    private static final int REQ_STORAGE = 0x53;
    private static final int REQ_ALL_FILES = 0x54;

    /** get storage --pm 的回调：ok=拿到权限，name=挂载后 storage/ 下的名字 */
    interface StorageCb {
        void done(boolean ok, String name);
    }

    private StorageCb pendingStorage;

    private FrameLayout root;
    private ScrollView scroll;
    private HorizontalScrollView hscroll;
    private TextView term;
    private final SpannableStringBuilder outBuf = new SpannableStringBuilder();
    private int tailStart = 0;        // outBuf 里“历史结束、当前输入行开始”的位置
    private boolean softWrap = false; // soft wrap：off 默认不折行（长行横向滚动），on 才折行
    private EditText input;
    private TkHost tkHost;
    private Shell shell;

    // 功能键条上的粘滞修饰键：按一下亮起，下一个字符按 Ctrl/Alt 生效
    private boolean ctrlPending = false;
    private boolean altPending = false;
    private boolean transforming = false;
    private TextView keyCtrl;
    private TextView keyAlt;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final StringBuilder pending = new StringBuilder();
    private boolean flushScheduled = false;

    private volatile CountDownLatch pickLatch;
    private volatile Object pickResult;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        INSTANCE = this;
        Res.init(this);          // 文案都在 resources.arsc 里，取之前必须先拿到 Context
        goFullscreen();
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(buildUi());
        shell = new Shell(this);
        new Thread(() -> {
            RuntimeInstaller.install(this, this::write);
            // coder 生成的 APK 只跑一个脚本，不铺终端
            if (ScriptMode.enabled(this)) {
                write("[script mode]\n");
                ScriptMode.run(this);
                ui.postDelayed(this::finishAndRemoveTask, 400);
                return;
            }
            shell.start();
        }, "boot").start();
    }

    /* ------------------------------------------------------------------ */
    /* 界面                                                                */
    /* ------------------------------------------------------------------ */

    private void goFullscreen() {
        getWindow().setFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN,
                WindowManager.LayoutParams.FLAG_FULLSCREEN);
        if (Build.VERSION.SDK_INT >= 28) {
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            lp.layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            getWindow().setAttributes(lp);
        }
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) goFullscreen();
    }

    private View buildUi() {
        root = new FrameLayout(this);
        root.setBackgroundColor(0xFF000000);

        LinearLayout console = new LinearLayout(this);
        console.setOrientation(LinearLayout.VERTICAL);
        console.setBackgroundColor(0xFF000000);

        term = new TextView(this);
        term.setTypeface(Fonts.mono(this));
        term.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        term.setTextColor(0xFFD8D8D8);
        term.setBackgroundColor(0xFF000000);
        term.setPadding(dp(10), dp(10), dp(10), dp(4));
        // 默认不开文字选择：可选中状态会把点击手势吃掉，导致"点一下唤起键盘"失效。
        // 要复制时走长按菜单（复制全部 / 开启文字选择）。
        term.setTextIsSelectable(false);
        term.setLineSpacing(0f, 1.10f);
        term.setMovementMethod(new ScrollingMovementMethod());

        // ScrollView(竖) 直接装 TextView：这样文本按屏幕宽度真正折行。
        // 注意不能把它塞进 HorizontalScrollView 里再指望折行——HorizontalScrollView
        // 用 UNSPECIFIED 测量子控件，TextView 会一直按单行铺开，永远不折行。
        scroll = new ScrollView(this);
        scroll.setBackgroundColor(0xFF000000);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.addView(term, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        console.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        input = new InlineInput(this);
        input.setTypeface(Fonts.mono(this));
        input.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        input.setTextColor(0xFFF0F0F0);
        input.setBackgroundColor(0x00000000);
        input.setSingleLine(true);
        // 正常输入法：不加 VISIBLE_PASSWORD（会把键盘切进“安全/隐私”模式），
        // 也不加 NO_SUGGESTIONS（那同样会让 Gboard 变成隐身键盘）
        input.setInputType(InputType.TYPE_CLASS_TEXT);
        input.setImeOptions(EditorInfo.IME_ACTION_GO
                | EditorInfo.IME_FLAG_NO_EXTRACT_UI
                | EditorInfo.IME_FLAG_NO_FULLSCREEN);
        input.setPadding(0, 0, 0, 0);
        input.setAlpha(0f);            // 只是收字的接口，画面上的光标由输出区自己画
        input.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_GO
                    || actionId == EditorInfo.IME_ACTION_DONE
                    || actionId == EditorInfo.IME_NULL) {
                submit();
                return true;
            }
            return false;
        });
        input.setOnKeyListener((v, keyCode, event) -> {
            if (event.getAction() != KeyEvent.ACTION_DOWN) return false;
            if (keyCode == KeyEvent.KEYCODE_ENTER) { submit(); return true; }
            if (keyCode == KeyEvent.KEYCODE_DPAD_UP) { recallHistory(-1); return true; }
            if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN) { recallHistory(1); return true; }
            return false;
        });

        // 输入行上面的功能键条：ESC CTRL ALT ↑ ↓ ← →
        console.addView(buildKeyRow(), new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        console.addView(input, new LinearLayout.LayoutParams(dp(1), dp(1)));

        // 点终端任意位置 = 唤起键盘（光标本来就画在命令行上）
        term.setOnClickListener(v -> focusInput());
        term.setOnLongClickListener(v -> { termMenu(); return true; });
        scroll.setOnClickListener(v -> focusInput());
        installModifierWatcher();

        root.addView(console, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        tkHost = new TkHost(this);
        tkHost.setVisibility(View.GONE);
        root.addView(tkHost, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        return root;
    }

    /* ------------------------------------------------------------------ */
    /* 功能键条：ESC CTRL ALT ↑ ↓ ← →                                      */
    /* ------------------------------------------------------------------ */

    private View buildKeyRow() {
        HorizontalScrollView hs = new HorizontalScrollView(this);
        hs.setBackgroundColor(0xFF0B0B0B);
        hs.setHorizontalScrollBarEnabled(false);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(dp(6), dp(4), dp(6), dp(4));
        String[] keys = {"ESC", "CTRL", "ALT", "↑", "↓", "←", "→"};
        for (String k : keys) {
            TextView b = new TextView(this);
            b.setText(k);
            b.setTypeface(Typeface.MONOSPACE);
            b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            b.setTextColor(0xFFB8B8B8);
            b.setGravity(Gravity.CENTER);
            b.setBackground(keyBg(0xFF1C1C1C));
            // 触控目标够大，手指不容易点错
            b.setPadding(dp(9), dp(7), dp(9), dp(7));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.rightMargin = dp(5);
            b.setLayoutParams(lp);
            b.setOnClickListener(v -> onFunctionKey(k));
            if ("CTRL".equals(k)) keyCtrl = b;
            else if ("ALT".equals(k)) keyAlt = b;
            row.addView(b);
        }
        hs.addView(row);
        return hs;
    }

    private GradientDrawable keyBg(int color) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(4));
        return g;
    }

    private void onFunctionKey(String k) {
        switch (k) {
            case "ESC":  input.append("\u001b"); break;
            case "CTRL": ctrlPending = !ctrlPending; altPending = false; paintMods(); break;
            case "ALT":  altPending = !altPending; ctrlPending = false; paintMods(); break;
            case "↑":    recallHistory(-1); break;
            case "↓":    recallHistory(1); break;
            case "←":    moveCursor(-1); break;
            case "→":    moveCursor(1); break;
            default: break;
        }
    }

    private void paintMods() {
        if (keyCtrl != null) {
            keyCtrl.setBackground(keyBg(ctrlPending ? 0xFF2F6B4F : 0xFF1C1C1C));
            keyCtrl.setTextColor(ctrlPending ? 0xFFE8FFE8 : 0xFFB8B8B8);
        }
        if (keyAlt != null) {
            keyAlt.setBackground(keyBg(altPending ? 0xFF6B5A2F : 0xFF1C1C1C));
            keyAlt.setTextColor(altPending ? 0xFFFFF4D8 : 0xFFB8B8B8);
        }
    }

    private void clearMods() {
        ctrlPending = false;
        altPending = false;
        paintMods();
    }

    private void moveCursor(int d) {
        int p = input.getSelectionStart();
        if (p < 0) p = input.getText().length();
        int n = Math.max(0, Math.min(input.getText().length(), p + d));
        input.setSelection(n);
    }

    /**
     * CTRL / ALT 是粘滞修饰键：亮起后输入的下一个字符被改写成控制字符
     * 或 ESC 前缀（Alt+x 在终端里就是 ESC x）。改写完自动熄灭。
     */
    private void installModifierWatcher() {
        input.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }

            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                if (transforming || (!ctrlPending && !altPending)) return;
                if (count != 1) { clearMods(); return; }
                char ch = s.charAt(start);
                String rep;
                if (ctrlPending) {
                    char c = Character.toLowerCase(ch);
                    if (c >= 'a' && c <= 'z') rep = String.valueOf((char) (c - 'a' + 1));
                    else if (ch == ' ') rep = "\u0000";
                    else if (ch == '[') rep = "\u001b";
                    else if (ch == '\\') rep = "\u001c";
                    else if (ch == ']') rep = "\u001d";
                    else if (ch == '^') rep = "\u001e";
                    else if (ch == '_') rep = "\u001f";
                    else rep = String.valueOf(ch);
                } else {
                    rep = "\u001b" + ch;
                }
                transforming = true;
                try {
                    input.getText().replace(start, start + 1, rep);
                } catch (Throwable ignored) {
                } finally {
                    transforming = false;
                    clearMods();
                }
            }

            @Override public void afterTextChanged(Editable s) {
                renderTail();      // 打字 / CTRL 改写 / 追加 ESC 都要立刻反映到命令行上
            }
        });
    }

    /** 长按输入框：把终端里必须的特殊键弹出来（平时不占屏幕） */
    private void showKeyDialog() {
        final String[] keys = {"ESC", "TAB", "^C", "^D", "↑", "↓", "\u23CE"};
        new AlertDialog.Builder(this)
                .setTitle(Res.s(R.string.mainactivity_02))
                .setItems(keys, (d, which) -> onKeyBar(keys[which]))
                .setNegativeButton(Res.s(R.string.mainactivity_03), null)
                .show();
    }

    private void onKeyBar(String k) {
        switch (k) {
            case "ESC": sendKey(27); break;
            case "TAB": sendKey(9); break;
            case "^C":
                shell.interrupt();
                AythonBridge.nativeInterrupt();
                break;
            case "^D": sendKey(4); break;
            case "↑": recallHistory(-1); break;
            case "↓": recallHistory(1); break;
            case "⏎": submit(); break;
            default: break;
        }
    }

    /** 把特殊键转成输入框里的字符或直接提交 */
    private void sendKey(int code) {
        if (code == 27) { input.append("\u001b"); }
        else if (code == 9) { input.append("\t"); }
        else if (code == 4) { shell.submitRaw(null); }
    }

    private void recallHistory(int dir) {
        String s = shell.history(dir);
        if (s != null) {
            input.setText(s);
            input.setSelection(s.length());
            renderTail();
        }
    }

    private void submit() {
        String line = input.getText().toString();
        // 把这一行固化成历史，光标行重新排到最后
        if (tailStart > outBuf.length()) tailStart = outBuf.length();
        outBuf.delete(tailStart, outBuf.length());
        outBuf.append(line).append("\n");
        tailStart = outBuf.length();
        input.setText("");
        term.setText(outBuf);
        scrollToBottom();
        shell.submitRaw(line);
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    /* ------------------------------------------------------------------ */
    /* 终端输出                                                            */
    /* ------------------------------------------------------------------ */

    void write(String s) {
        if (s == null || s.isEmpty()) return;
        synchronized (pending) { pending.append(s); }
        if (!flushScheduled) {
            flushScheduled = true;
            ui.postDelayed(this::flushOutput, 16);
        }
    }

    private void flushOutput() {
        flushScheduled = false;
        String chunk;
        synchronized (pending) {
            chunk = pending.toString();
            pending.setLength(0);
        }
        if (chunk.isEmpty() || term == null) return;
        appendChunk(chunk);
    }

    /** 往"历史"里追加内容：插在光标行之前，光标行始终留在最后 */
    private void appendChunk(String chunk) {
        // 输出窗口只保留最近 400KB，避免长跑脚本把内存吃光
        if (outBuf.length() > 400_000) {
            int cut = 200_000;
            outBuf.delete(0, cut);
            tailStart = Math.max(0, tailStart - cut);
        }
        // ANSI 彩色：转义序列翻成 Span 后再拼（append 到同一个 Spannable 才留得住颜色）
        CharSequence styled = Ansi.hasEscape(chunk) ? Ansi.parse(chunk, 0xFFD8D8D8) : chunk;
        if (tailStart > outBuf.length()) tailStart = outBuf.length();
        if (tailStart >= outBuf.length()) outBuf.append(styled);
        else outBuf.insert(tailStart, styled);   // 插在输入行前面，别把正在打的行顶掉
        tailStart += styled.length();
        renderTail();
    }

    /**
     * 重画光标行：命令行末尾 = 当前输入 + 反色方块光标。
     * 光标是画在输出区里的，所以屏幕上只有一个"输入位置"，没有第二条输入栏。
     */
    private void renderTail() {
        if (term == null || outBuf == null) return;
        if (tailStart > outBuf.length()) tailStart = outBuf.length();
        outBuf.delete(tailStart, outBuf.length());

        String typed = input == null ? "" : input.getText().toString();
        int base = outBuf.length();
        outBuf.append(typed);

        int cur = input == null ? typed.length() : input.getSelectionStart();
        if (cur < 0 || cur > typed.length()) cur = typed.length();
        int spanFrom;
        if (cur < typed.length()) {
            spanFrom = base + cur;
        } else {
            spanFrom = outBuf.length();
            outBuf.append(' ');
        }
        outBuf.setSpan(new BackgroundColorSpan(0xFFD8D8D8), spanFrom, spanFrom + 1,
                SpannableStringBuilder.SPAN_EXCLUSIVE_EXCLUSIVE);
        outBuf.setSpan(new ForegroundColorSpan(0xFF101010), spanFrom, spanFrom + 1,
                SpannableStringBuilder.SPAN_EXCLUSIVE_EXCLUSIVE);

        term.setText(outBuf);
        scrollToBottom();
    }

    /** 点终端 → 唤起正常输入法，输入落在命令行上 */
    void focusInput() {
        if (input == null) return;
        input.requestFocus();
        InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        if (imm != null) imm.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT);
        renderTail();
    }

    /** 长按终端：复制全部 / 开关文字选择 / 特殊键 */
    private void termMenu() {
        String[] items = {
                Res.s(R.string.mainactivity_15),   // 复制全部
                term.isTextSelectable() ? Res.s(R.string.mainactivity_16) : Res.s(R.string.mainactivity_17),
                Res.s(R.string.mainactivity_02),   // 特殊键
        };
        new AlertDialog.Builder(this)
                .setItems(items, (d, which) -> {
                    if (which == 0) {
                        android.content.ClipboardManager cm =
                                (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                        if (cm != null) {
                            cm.setPrimaryClip(android.content.ClipData.newPlainText("Aython", outBuf.toString()));
                            Toast.makeText(this, Res.s(R.string.mainactivity_18), Toast.LENGTH_SHORT).show();
                        }
                    } else if (which == 1) {
                        term.setTextIsSelectable(!term.isTextSelectable());
                        if (term.isTextSelectable()) {
                            hideKeyboard();
                            Toast.makeText(this, Res.s(R.string.mainactivity_19), Toast.LENGTH_LONG).show();
                        } else {
                            focusInput();
                        }
                    } else {
                        showKeyDialog();
                    }
                })
                .show();
    }

    private void hideKeyboard() {
        InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        if (imm != null) imm.hideSoftInputFromWindow(term.getWindowToken(), 0);
    }

    void clearTerm() {
        ui.post(() -> {
            outBuf.clear();
            tailStart = 0;
            if (input != null) input.setText("");
            renderTail();
        });
    }

    /** 隐藏的收字控件：光标移动也要跟着重画 */
    private final class InlineInput extends EditText {
        InlineInput(Context c) {
            super(c);
        }

        @Override
        protected void onSelectionChanged(int selStart, int selEnd) {
            super.onSelectionChanged(selStart, selEnd);
            if (term != null) renderTail();
        }
    }

    private void scrollToBottom() { scroll.post(() -> scroll.fullScroll(View.FOCUS_DOWN)); }

    /* ------------------------------------------------------------------ */
    /* soft wrap：终端输出是否自动折行                                       */
    /* ------------------------------------------------------------------ */

    /** 当前是否自动换行。 */
    boolean softWrapOn() { return softWrap; }

    /**
     * 切换自动换行。
     *
     * on：TextView 直接挂在 ScrollView 下、宽度 = 屏幕宽 → 长行在屏幕边缘折到下一行。
     * off：TextView 套进 HorizontalScrollView、宽度随内容 → 长行不折，横向拖动看。
     *
     * 关键点：光改 LayoutParams 没用。HorizontalScrollView 以 UNSPECIFIED 测量子控件，
     * TextView 拿到"宽度无限"就不会折行——所以两种模式必须换容器。
     */
    void setSoftWrap(boolean on) {
        softWrap = on;
        ui.post(() -> {
            ViewGroup parent = (ViewGroup) term.getParent();
            if (on) {
                if (parent != scroll) {
                    if (hscroll != null) {
                        hscroll.removeView(term);
                        scroll.removeView(hscroll);
                    } else {
                        ((ViewGroup) term.getParent()).removeView(term);
                    }
                    scroll.addView(term, new ScrollView.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                }
                term.setHorizontallyScrolling(false);
                term.setLayoutParams(new ScrollView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            } else {
                if (parent == scroll) {
                    scroll.removeView(term);
                    if (hscroll == null) {
                        hscroll = new HorizontalScrollView(this);
                        hscroll.setBackgroundColor(0xFF000000);
                        hscroll.setHorizontalScrollBarEnabled(true);
                    } else {
                        hscroll.removeAllViews();
                    }
                    hscroll.addView(term, new FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                    scroll.addView(hscroll, new ScrollView.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                }
                term.setHorizontallyScrolling(true);
                term.setLayoutParams(new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                hscroll.scrollTo(0, hscroll.getScrollY());
            }
            scroll.requestLayout();
            renderTail();
            scrollToBottom();
        });
    }

    /**
     * 申请共享存储（/storage/emulated/0）的访问权，成功后挂到 storage/&lt;name&gt;。
     *
     * 本应用 targetSdk=29 且开了 requestLegacyExternalStorage，所以 Android 10/11/12
     * 上只要 READ/WRITE_EXTERNAL_STORAGE 就能直接读整块外置存储；
     * 只有被拒（或系统更严）时才退到"所有文件访问权限"设置页。
     */
    void requestSharedStorage(StorageCb cb) {
        pendingStorage = cb;
        if (hasStoragePermission()) { grantSharedStorage(); return; }
        requestPermissions(new String[]{
                android.Manifest.permission.READ_EXTERNAL_STORAGE,
                android.Manifest.permission.WRITE_EXTERNAL_STORAGE}, REQ_STORAGE);
    }

    private boolean hasStoragePermission() {
        if (Build.VERSION.SDK_INT >= 30
                && android.os.Environment.isExternalStorageManager()) return true;
        return checkSelfPermissionCompat(android.Manifest.permission.READ_EXTERNAL_STORAGE);
    }

    private boolean checkSelfPermissionCompat(String perm) {
        return checkSelfPermission(perm) == android.content.pm.PackageManager.PERMISSION_GRANTED;
    }

    private void grantSharedStorage() {
        java.io.File root = android.os.Environment.getExternalStorageDirectory();
        String name = shell == null ? "sdcard" : shell.grants.addFile(root, "sdcard");
        StorageCb cb = pendingStorage;
        pendingStorage = null;
        if (cb != null) cb.done(true, name);
    }

    private void failSharedStorage() {
        StorageCb cb = pendingStorage;
        pendingStorage = null;
        if (cb != null) cb.done(false, null);
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] perms, int[] res) {
        super.onRequestPermissionsResult(req, perms, res);
        if (req != REQ_STORAGE) return;
        boolean ok = res.length > 0;
        for (int r : res) if (r != android.content.pm.PackageManager.PERMISSION_GRANTED) ok = false;
        if (ok) { grantSharedStorage(); return; }
        // 运行时权限被拒：Android 11+ 还能申请"所有文件访问权限"
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                Intent i = new Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
                i.setData(Uri.parse("package:" + getPackageName()));
                startActivityForResult(i, REQ_ALL_FILES);
                return;
            } catch (Throwable ignored) {
            }
        }
        failSharedStorage();
    }

    void onTk(String json) { ui.post(() -> tkHost.apply(json)); }

    /** 应用目录：外置 Android/data/&lt;包名&gt;/files，文件管理器可见 */
    File filesDir() { return AythonDirs.home(this); }

    /* ------------------------------------------------------------------ */
    /* 阻塞式对话框 / 选择器                                                */
    /* ------------------------------------------------------------------ */

    String screenInfo() {
        android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
        return dm.widthPixels + "x" + dm.heightPixels + "@" + dm.density;
    }

    String pickFileBlocking(String mime) {
        return (String) awaitPick(REQ_PICK_FILE, mime);
    }

    String pickTreeBlocking() {
        return (String) awaitPick(REQ_PICK_TREE, null);
    }

    private Object awaitPick(int req, String mime) {
        pickResult = null;
        CountDownLatch latch = new CountDownLatch(1);
        pickLatch = latch;
        ui.post(() -> {
            try {
                Intent i;
                if (req == REQ_PICK_TREE) {
                    i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
                    if (Build.VERSION.SDK_INT >= 26) {
                        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, false);
                    }
                } else {
                    i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                    i.addCategory(Intent.CATEGORY_OPENABLE);
                    i.setType(mime == null ? "*/*" : mime);
                }
                startActivityForResult(i, req);
            } catch (Throwable t) {
                pickLatch.countDown();
            }
        });
        try {
            if (!latch.await(600, TimeUnit.SECONDS)) {
                ui.post(() -> {
                    try { if (latch.getCount() > 0) latch.countDown(); } catch (Throwable ignored) { }
                });
            }
        } catch (InterruptedException ignored) { }
        return pickResult;
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        // 从"所有文件访问权限"设置页回来
        if (requestCode == REQ_ALL_FILES) {
            if (Build.VERSION.SDK_INT >= 30 && android.os.Environment.isExternalStorageManager()) {
                grantSharedStorage();
            } else {
                failSharedStorage();
            }
            return;
        }
        if (requestCode != REQ_PICK_FILE && requestCode != REQ_PICK_TREE) return;
        Object result = null;
        try {
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                Uri uri = data.getData();
                if (requestCode == REQ_PICK_TREE) {
                    getContentResolver().takePersistableUriPermission(uri,
                            Intent.FLAG_GRANT_READ_URI_PERMISSION
                                    | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                    result = uri.toString();
                } else {
                    result = importPickedFile(uri);
                }
            }
        } catch (Throwable t) {
            result = null;
        }
        pickResult = result;
        CountDownLatch l = pickLatch;
        if (l != null) l.countDown();
    }

    /** import file：把选中的脚本复制进应用目录，返回落地路径 */
    private String importPickedFile(Uri uri) throws IOException {
        String name = UriNames.displayName(this, uri);
        if (name == null || name.trim().isEmpty()) name = "imported.py";
        name = name.replaceAll("[^A-Za-z0-9._\\-\\u4e00-\\u9fa5]", "_");
        if (!name.toLowerCase().endsWith(".py")) name = name + ".py";
        File dst = new File(getFilesDir(), name);
        int n = 1;
        String base = name.substring(0, name.length() - 3);
        while (dst.exists()) dst = new File(getFilesDir(), base + "_" + (n++) + ".py");
        InputStream in = getContentResolver().openInputStream(uri);
        if (in == null) return null;
        FileOutputStream out = new FileOutputStream(dst);
        byte[] buf = new byte[65536];
        int r;
        while ((r = in.read(buf)) > 0) out.write(buf, 0, r);
        out.flush();
        out.close();
        in.close();
        return dst.getAbsolutePath();
    }

    void messageBoxBlocking(String title, String msg) {
        final CountDownLatch latch = new CountDownLatch(1);
        ui.post(() -> {
            try {
                new AlertDialog.Builder(this)
                        .setTitle(title == null ? "" : title)
                        .setMessage(msg == null ? "" : msg)
                        .setPositiveButton(Res.s(R.string.mainactivity_04), (d, w) -> latch.countDown())
                        .setCancelable(false)
                        .show();
            } catch (Throwable t) {
                latch.countDown();
            }
        });
        try { latch.await(300, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
    }

    boolean confirmBlocking(String title, String msg) {
        final CountDownLatch latch = new CountDownLatch(1);
        final boolean[] yes = {false};
        ui.post(() -> {
            try {
                new AlertDialog.Builder(this)
                        .setTitle(title == null ? "" : title)
                        .setMessage(msg == null ? "" : msg)
                        .setPositiveButton(Res.s(R.string.mainactivity_05), (d, w) -> { yes[0] = true; latch.countDown(); })
                        .setNegativeButton(Res.s(R.string.mainactivity_03), (d, w) -> latch.countDown())
                        .setCancelable(false)
                        .show();
            } catch (Throwable t) {
                latch.countDown();
            }
        });
        try { latch.await(300, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
        return yes[0];
    }

    void openUri(Intent i) { ui.post(() -> { try { startActivity(i); } catch (Throwable t) { write(Res.s(R.string.mainactivity_06) + t + "\n"); } }); }

    @Override
    public void onBackPressed() {
        if (tkHost != null && tkHost.getVisibility() == View.VISIBLE) {
            tkHost.apply("{\"cmd\":\"hide\"}");
            return;
        }
        super.onBackPressed();
    }
}
