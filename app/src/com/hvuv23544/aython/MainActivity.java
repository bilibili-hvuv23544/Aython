package com.hvuv23544.aython;

import android.app.Activity;
import android.app.AlertDialog;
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

    private FrameLayout root;
    private ScrollView scroll;
    private HorizontalScrollView hscroll;
    private TextView term;
    private final SpannableStringBuilder outBuf = new SpannableStringBuilder();
    private boolean softWrap = true;   // soft wrap -on/-off 控制的自动换行开关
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
        term.setTextIsSelectable(true);
        term.setLineSpacing(0f, 1.10f);
        term.setMovementMethod(new ScrollingMovementMethod());

        // 三层：ScrollView(竖) → HorizontalScrollView(横) → TextView
        // 自动换行需要这层，纯 TextView 没法既折行又横向滚动
        hscroll = new HorizontalScrollView(this);
        hscroll.setBackgroundColor(0xFF000000);
        hscroll.setHorizontalScrollBarEnabled(false);
        hscroll.addView(term, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        scroll = new ScrollView(this);
        scroll.setBackgroundColor(0xFF000000);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.addView(hscroll, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        console.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        input = new EditText(this);
        input.setTypeface(Fonts.mono(this));
        input.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        input.setTextColor(0xFFF0F0F0);
        input.setHintTextColor(0xFF3A3A3A);
        input.setHint(Res.s(R.string.mainactivity_01));
        input.setBackgroundColor(0xFF0B0B0B);
        input.setSingleLine(true);
        input.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD);
        input.setImeOptions(EditorInfo.IME_ACTION_GO
                | EditorInfo.IME_FLAG_NO_EXTRACT_UI
                | EditorInfo.IME_FLAG_NO_FULLSCREEN);
        input.setPadding(dp(10), dp(8), dp(10), dp(8));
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

        console.addView(input, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 长按输入框才出现特殊键，屏幕上平时只有终端本身
        input.setOnLongClickListener(v -> { showKeyDialog(); return true; });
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

            @Override public void afterTextChanged(Editable s) { }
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
        if (s != null) { input.setText(s); input.setSelection(s.length()); }
    }

    private void submit() {
        String line = input.getText().toString();
        input.setText("");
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
        // 输出窗口只保留最近 400KB，避免长跑脚本把内存吃光
        if (outBuf.length() > 400_000) outBuf.delete(0, 200_000);
        // ANSI 彩色：转义序列翻成 Span 后再拼（append 到同一个 Spannable 才留得住颜色，
        // 也不用每次把 400KB 老内容重新拷一遍）
        outBuf.append(Ansi.hasEscape(chunk) ? Ansi.parse(chunk, 0xFFD8D8D8) : chunk);
        term.setText(outBuf);
        scroll.post(() -> scroll.fullScroll(View.FOCUS_DOWN));
    }

    void clearTerm() {
        ui.post(() -> {
            outBuf.clear();
            term.setText(outBuf);
        });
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
     * on：TextView 宽度跟屏幕走、长行折行（horizontalScrolling=false）
     * off：宽度随内容撑开、由外层 HorizontalScrollView 横向滚动
     * 两种情况都得改 LayoutParams，否则 TextView 会记住上一轮的测量结果。
     */
    void setSoftWrap(boolean on) {
        softWrap = on;
        ui.post(() -> {
            term.setHorizontallyScrolling(!on);
            term.setLayoutParams(new FrameLayout.LayoutParams(
                    on ? ViewGroup.LayoutParams.MATCH_PARENT : ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT));
            hscroll.setFillViewport(on);
            hscroll.setHorizontalScrollBarEnabled(!on);
            hscroll.requestLayout();
            hscroll.scrollTo(0, 0);   // 两种模式都回到最左边，避免残留横向偏移
            scrollToBottom();
        });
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
