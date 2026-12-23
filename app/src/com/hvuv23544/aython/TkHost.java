package com.hvuv23544.aython;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * Tk 窗口渲染层 —— 整窗画在 SurfaceView 上。
 *
 * Python 侧的「tkinter」把布局算完，只推一棵绝对定位的节点树；
 * 这里不创建任何控件，而是在 SurfaceView 的 Canvas 上把标题栏、按钮、输入框、
 * 列表、画布图元一次性画出来（像素级可控，也不会被系统控件主题污染）。
 *
 * 唯一拿不到的是键盘输入：IME 必须挂在一个真正的 EditText 上，
 * 所以藏了一个 1×1 的透明 EditText 收字，再回灌到当前聚焦的输入框节点。
 */
class TkHost extends FrameLayout implements SurfaceHolder.Callback {

    private static final int TITLE_H = 28;      // dp
    private static final int CLOSE_W = 46;      // dp
    private static final int RADIUS = 9;        // dp

    /* ---------------- 模型 ---------------- */

    private static final class Node {
        String id = "";
        String type = "label";
        int x, y, w, h;
        int bg, fg = 0xFF1A1A1A;
        int fs;
        String text = "";
        String align = "left";
        boolean bold, multi, checked;
        List<String> items = new ArrayList<>();
        int sel = -1;
        JSONArray canvas;
    }

    private static final class Frame {
        String fid = "";
        String title = "tk";
        int x, y, w, h;
        int bg = Color.WHITE;
        final List<Node> nodes = new ArrayList<>();
    }

    private final SurfaceView surface;
    private final EditText ime;
    private Frame frame;
    private volatile boolean dirty = true;
    private volatile boolean running;
    private Thread painter;

    private Node focused;
    private int cursor;
    private boolean cursorOn = true;

    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint.FontMetrics fm = new Paint.FontMetrics();
    private final Path path = new Path();
    private final RectF rect = new RectF();

    /* ---------------- 构造 ---------------- */

    TkHost(Context c) {
        super(c);
        setClickable(true);

        surface = new SurfaceView(c);
        surface.setZOrderOnTop(true);                 // 盖在终端上，自己画半透明遮罩
        surface.getHolder().addCallback(this);
        surface.getHolder().setFormat(PixelFormat.TRANSLUCENT);
        addView(surface, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        ime = new EditText(c);
        ime.setAlpha(0f);                              // 只用来收键盘，画面上看不见
        ime.setBackgroundColor(Color.TRANSPARENT);
        ime.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD);
        ime.setImeOptions(EditorInfo.IME_ACTION_DONE
                | EditorInfo.IME_FLAG_NO_EXTRACT_UI
                | EditorInfo.IME_FLAG_NO_FULLSCREEN);
        ime.setTypeface(Fonts.mono(c));
        FrameLayout.LayoutParams ilp = new FrameLayout.LayoutParams(1, 1);
        ilp.gravity = Gravity.BOTTOM;
        addView(ime, ilp);

        ime.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }

            @Override public void onTextChanged(CharSequence s, int a, int b, int c) { }

            @Override public void afterTextChanged(Editable s) {
                if (focused == null) return;
                focused.text = s.toString();
                cursor = Math.min(ime.getSelectionStart(), focused.text.length());
                if (cursor < 0) cursor = focused.text.length();
                dirty = true;
                post("{\"id\":" + JSONObject.quote(focused.id)
                        + ",\"ev\":\"value\",\"v\":" + JSONObject.quote(focused.text) + "}");
            }
        });

        stroke.setStyle(Paint.Style.STROKE);
        text.setTypeface(Fonts.mono(c));
    }

    private int dp(float v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    /* ---------------- 对外：解释器推来的帧 ---------------- */

    void apply(String json) {
        JSONObject o;
        try {
            o = new JSONObject(json);
        } catch (Throwable t) {
            return;
        }
        String cmd = o.optString("cmd", "show");

        synchronized (this) {
            if ("hide".equals(cmd)) {
                frame = null;
                focused = null;
                dirty = true;
                hideIme();
                post("{\"ev\":\"destroy\"}");
                postRender();
                setVisibility(GONE);
                return;
            }
            if ("title".equals(cmd)) {
                if (frame != null) frame.title = o.optString("title", "tk");
                dirty = true;
                return;
            }
            Frame f = new Frame();
            f.fid = o.optString("fid", "0");
            f.title = o.optString("title", "tk");
            f.x = Math.max(0, o.optInt("x", 0));
            f.y = Math.max(0, o.optInt("y", 0));
            f.w = Math.max(dp(80), o.optInt("w", dp(260)));
            f.h = Math.max(dp(60), o.optInt("h", dp(180)));
            f.bg = color(o.optString("bg", "#ffffff"), Color.WHITE);

            JSONArray nodes = o.optJSONArray("nodes");
            if (nodes != null) {
                for (int i = 0; i < nodes.length(); i++) {
                    JSONObject n = nodes.optJSONObject(i);
                    if (n == null) continue;
                    Node nd = new Node();
                    nd.id = n.optString("id", "n" + i);
                    nd.type = n.optString("t", "label");
                    nd.x = n.optInt("x", 0);
                    nd.y = n.optInt("y", 0);
                    nd.w = Math.max(0, n.optInt("w", 40));
                    nd.h = Math.max(0, n.optInt("h", 20));
                    nd.fs = n.optInt("fs", 0);
                    nd.text = n.optString("text", "");
                    nd.align = n.optString("align", "left");
                    nd.bold = n.optBoolean("bold", false);
                    nd.multi = n.optBoolean("multi", false);
                    nd.checked = n.optBoolean("checked", false);
                    nd.sel = n.optInt("sel", -1);
                    nd.bg = color(n.optString("bg", ""), Color.TRANSPARENT);
                    nd.fg = color(n.optString("fg", ""), 0xFF1A1A1A);
                    JSONArray items = n.optJSONArray("items");
                    if ("canvas".equals(nd.type)) {
                        nd.canvas = items;
                    } else if (items != null) {
                        for (int k = 0; k < items.length(); k++) nd.items.add(items.optString(k));
                    }
                    if (focused != null && focused.id.equals(nd.id)) {
                        nd.text = focused.text;      // 别把正在编辑的内容覆盖掉
                        focused = nd;
                    }
                    f.nodes.add(nd);
                }
            }
            frame = f;
            dirty = true;
            setVisibility(VISIBLE);
            bringToFront();
        }
        postRender();
    }

    private void postRender() {
        if (running) surface.postInvalidateOnAnimation();
    }

    /* ---------------- SurfaceView ---------------- */

    @Override
    public void surfaceCreated(SurfaceHolder h) {
        running = true;
        painter = new Thread(this::loop, "tk-paint");
        painter.start();
    }

    @Override
    public void surfaceChanged(SurfaceHolder h, int format, int w, int hh) {
        dirty = true;
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder h) {
        running = false;
        Thread t = painter;
        painter = null;
        if (t != null) {
            try {
                t.join(400);
            } catch (InterruptedException ignored) {
            }
        }
    }

    private void loop() {
        long lastBlink = 0;
        while (running) {
            boolean need;
            long now = System.currentTimeMillis();
            if (focused != null && now - lastBlink > 480) {
                lastBlink = now;
                cursorOn = !cursorOn;
                need = true;
            } else {
                need = dirty;
            }
            if (need) {
                dirty = false;
                drawOnce();
            }
            try {
                Thread.sleep(need ? 8 : 24);
            } catch (InterruptedException e) {
                break;
            }
        }
    }

    private void drawOnce() {
        SurfaceHolder h = surface.getHolder();
        if (!h.getSurface().isValid()) return;
        Canvas c = null;
        try {
            c = h.lockCanvas();
            if (c == null) return;
            synchronized (this) {
                paint(c);
            }
        } catch (Throwable ignored) {
        } finally {
            if (c != null) {
                try {
                    h.unlockCanvasAndPost(c);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /* ---------------- 绘制 ---------------- */

    private void paint(Canvas c) {
        c.drawColor(0x7A000000);                        // 压暗底下的终端
        Frame f = frame;
        if (f == null) return;

        int r = dp(RADIUS);
        // 投影
        fill.setStyle(Paint.Style.FILL);
        fill.setColor(0x66000000);
        rect.set(f.x + dp(4), f.y + dp(6), f.x + f.w + dp(4), f.y + f.h + dp(6));
        c.drawRoundRect(rect, r, r, fill);

        // 窗体
        fill.setColor(f.bg);
        rect.set(f.x, f.y, f.x + f.w, f.y + f.h);
        c.drawRoundRect(rect, r, r, fill);

        // 标题栏（圆角只在上沿）
        int th = dp(TITLE_H);
        c.save();
        path.reset();
        path.addRoundRect(new RectF(f.x, f.y, f.x + f.w, f.y + f.h), r, r, Path.Direction.CW);
        c.clipPath(path);
        fill.setColor(0xFF2A2A2A);
        c.drawRect(f.x, f.y, f.x + f.w, f.y + th, fill);
        c.restore();

        // 标题文字
        text.setColor(0xFFEDEDED);
        text.setTextSize(dp(12));
        text.setFakeBoldText(true);
        float ty = f.y + th / 2f - (text.descent() + text.ascent()) / 2f;
        c.drawText(clipToWidth(f.title, f.w - dp(CLOSE_W) - dp(16)), f.x + dp(10), ty, text);
        text.setFakeBoldText(false);

        // 关闭按钮
        text.setColor(0xFFEDEDED);
        text.setTextSize(dp(17));
        text.setTextAlign(Paint.Align.CENTER);
        float cx = f.x + f.w - dp(CLOSE_W) / 2f;
        c.drawText("×", cx, f.y + th / 2f - (text.descent() + text.ascent()) / 2f, text);
        text.setTextAlign(Paint.Align.LEFT);

        // 内容区
        c.save();
        c.clipRect(f.x, f.y + th, f.x + f.w, f.y + f.h);
        for (Node n : f.nodes) drawNode(c, f, n, th);
        c.restore();
    }

    private void drawNode(Canvas c, Frame f, Node n, int th) {
        float x = f.x + n.x;
        float y = f.y + n.y;
        float w = n.w;
        float h = n.h;
        int fs = n.fs > 0 ? n.fs : dp(13);

        text.setTextSize(fs);
        text.setColor(n.fg);
        text.setTypeface(n.bold
                ? Typeface.create(Fonts.mono(getContext()), Typeface.BOLD)
                : Fonts.mono(getContext()));
        text.getFontMetrics(fm);

        switch (n.type) {
            case "button": {
                fill.setStyle(Paint.Style.FILL);
                fill.setColor(n.bg != 0 ? n.bg : 0xFFEDEDED);
                rect.set(x, y, x + w, y + h);
                float br = dp(4);
                c.drawRoundRect(rect, br, br, fill);
                stroke.setColor(0x22000000);
                stroke.setStrokeWidth(dp(1));
                c.drawRoundRect(rect, br, br, stroke);
                text.setTextAlign(Paint.Align.CENTER);
                float by = y + h / 2f - (fm.descent + fm.ascent) / 2f;
                c.drawText(clipToWidth(n.text, w - dp(6)), x + w / 2f, by, text);
                text.setTextAlign(Paint.Align.LEFT);
                break;
            }
            case "edit": {
                fill.setStyle(Paint.Style.FILL);
                fill.setColor(n.bg != 0 ? n.bg : 0xFFF2F2F2);
                rect.set(x, y, x + w, y + h);
                c.drawRoundRect(rect, dp(3), dp(3), fill);
                boolean isFocus = focused != null && focused.id.equals(n.id);
                if (isFocus) {
                    stroke.setColor(0xFF4C8BF5);
                    stroke.setStrokeWidth(dp(1.5f));
                    c.drawRoundRect(rect, dp(3), dp(3), stroke);
                }
                c.save();
                c.clipRect(x + dp(4), y, x + w - dp(4), y + h);
                float lh = (fm.descent - fm.ascent) * 1.18f;
                int line = 0;
                float tx = x + dp(5);
                for (String ln : n.text.split("\n", -1)) {
                    if (ln.isEmpty() && line > 0) {
                        line++;
                        continue;
                    }
                    float by = y + dp(3) + (line + 1) * lh - fm.descent;
                    if (by > y + h + lh) break;
                    c.drawText(ln, tx, by, text);
                    if (isFocus && cursorOn) {
                        int ci = Math.min(cursor, n.text.length());
                        int nl = n.text.indexOf('\n');
                        int firstLineEnd = nl < 0 ? n.text.length() : nl;
                        if (ci <= firstLineEnd) {
                            float cwid = text.measureText(n.text.substring(0, Math.max(0, ci)));
                            float cy0 = by + fm.ascent;
                            stroke.setColor(n.fg);
                            stroke.setStrokeWidth(dp(1.4f));
                            c.drawLine(tx + cwid, cy0, tx + cwid, by, stroke);
                        }
                    }
                    line++;
                }
                c.restore();
                break;
            }
            case "check": {
                int box = dp(16);
                float bx = x + dp(2);
                float by0 = y + (h - box) / 2f;
                stroke.setColor(0xFF6B6B6B);
                stroke.setStrokeWidth(dp(1.4f));
                rect.set(bx, by0, bx + box, by0 + box);
                c.drawRoundRect(rect, dp(2), dp(2), stroke);
                if (n.checked) {
                    stroke.setColor(0xFF2E7D32);
                    stroke.setStrokeWidth(dp(2f));
                    c.drawLine(bx + box * 0.22f, by0 + box * 0.52f, bx + box * 0.44f, by0 + box * 0.76f, stroke);
                    c.drawLine(bx + box * 0.44f, by0 + box * 0.76f, bx + box * 0.80f, by0 + box * 0.26f, stroke);
                }
                text.setTextAlign(Paint.Align.LEFT);
                c.drawText(clipToWidth(n.text, w - box - dp(10)), bx + box + dp(6),
                        y + h / 2f - (fm.descent + fm.ascent) / 2f, text);
                break;
            }
            case "list": {
                fill.setStyle(Paint.Style.FILL);
                fill.setColor(n.bg != 0 ? n.bg : Color.TRANSPARENT);
                if (n.bg != 0) c.drawRect(x, y, x + w, y + h, fill);
                float lh = (fm.descent - fm.ascent) * 1.35f;
                int i = 0;
                for (String it : n.items) {
                    float ry = y + i * lh;
                    if (ry > y + h) break;
                    if (i == n.sel) {
                        fill.setColor(0x334C8BF5);
                        c.drawRect(x, ry, x + w, ry + lh, fill);
                    }
                    text.setColor(i == n.sel ? 0xFF16324F : n.fg);
                    c.drawText((i == n.sel ? "▸ " : "  ") + it, x + dp(4),
                            ry + lh - fm.descent - dp(1), text);
                    i++;
                }
                text.setColor(n.fg);
                break;
            }
            case "canvas": {
                fill.setStyle(Paint.Style.FILL);
                fill.setColor(n.bg != 0 ? n.bg : Color.WHITE);
                c.drawRect(x, y, x + w, y + h, fill);
                if (n.canvas != null) {
                    c.save();
                    c.clipRect(x, y, x + w, y + h);
                    for (int i = 0; i < n.canvas.length(); i++) {
                        JSONObject it = n.canvas.optJSONObject(i);
                        if (it != null) drawCanvasItem(c, it, x, y);
                    }
                    c.restore();
                }
                break;
            }
            default: {                                   // label / text
                if (n.bg != 0) {
                    fill.setStyle(Paint.Style.FILL);
                    fill.setColor(n.bg);
                    c.drawRect(x, y, x + w, y + h, fill);
                }
                float lh = (fm.descent - fm.ascent) * 1.18f;
                int line = 0;
                for (String ln : n.text.split("\n", -1)) {
                    float by = y + (line + 1) * lh - fm.descent;
                    if (by > y + h + lh) break;
                    float tx = x;
                    if ("center".equals(n.align)) {
                        text.setTextAlign(Paint.Align.CENTER);
                        tx = x + w / 2f;
                    } else if ("right".equals(n.align)) {
                        text.setTextAlign(Paint.Align.RIGHT);
                        tx = x + w;
                    }
                    c.drawText(ln, tx, by, text);
                    text.setTextAlign(Paint.Align.LEFT);
                    line++;
                }
                break;
            }
        }
    }

    /** canvas 图元：坐标是相对画布左上角的 Tk 坐标 */
    private void drawCanvasItem(Canvas c, JSONObject it, float ox, float oy) {
        String t = it.optString("t", "");
        int w = Math.max(1, (int) it.optDouble("w", 1));
        int fg = color(it.optString("fill", ""), Color.BLACK);
        int outline = color(it.optString("outline", ""), Color.BLACK);

        switch (t) {
            case "rect": {
                rect.set(ox + (float) it.optDouble("x1", 0), oy + (float) it.optDouble("y1", 0),
                        ox + (float) it.optDouble("x2", 0), oy + (float) it.optDouble("y2", 0));
                fill.setStyle(Paint.Style.FILL);
                fill.setColor(fg);
                c.drawRect(rect, fill);
                if (it.has("outline") && !it.optString("outline").isEmpty()) {
                    stroke.setColor(outline);
                    stroke.setStrokeWidth(dp(w));
                    c.drawRect(rect, stroke);
                }
                break;
            }
            case "oval": {
                rect.set(ox + (float) it.optDouble("x1", 0), oy + (float) it.optDouble("y1", 0),
                        ox + (float) it.optDouble("x2", 0), oy + (float) it.optDouble("y2", 0));
                fill.setStyle(Paint.Style.FILL);
                fill.setColor(fg);
                c.drawOval(rect, fill);
                if (it.has("outline") && !it.optString("outline").isEmpty()) {
                    stroke.setColor(outline);
                    stroke.setStrokeWidth(dp(w));
                    c.drawOval(rect, stroke);
                }
                break;
            }
            case "line": {
                stroke.setColor(fg);
                stroke.setStrokeWidth(dp(w));
                stroke.setPathEffect(null);
                c.drawLine(ox + (float) it.optDouble("x1", 0), oy + (float) it.optDouble("y1", 0),
                        ox + (float) it.optDouble("x2", 0), oy + (float) it.optDouble("y2", 0), stroke);
                break;
            }
            case "polygon": {
                JSONArray pts = it.optJSONArray("points");
                if (pts == null || pts.length() < 4) break;
                path.reset();
                for (int i = 0; i + 1 < pts.length(); i += 2) {
                    float px = ox + (float) pts.optDouble(i, 0);
                    float py = oy + (float) pts.optDouble(i + 1, 0);
                    if (i == 0) path.moveTo(px, py);
                    else path.lineTo(px, py);
                }
                path.close();
                fill.setStyle(Paint.Style.FILL);
                fill.setColor(fg);
                c.drawPath(path, fill);
                if (it.has("outline") && !it.optString("outline").isEmpty()) {
                    stroke.setColor(outline);
                    stroke.setStrokeWidth(dp(w));
                    c.drawPath(path, stroke);
                }
                break;
            }
            case "text": {
                int fs = it.optInt("fs", 0);
                text.setTextSize(fs > 0 ? fs : dp(13));
                text.setColor(fg);
                String anchor = it.optString("anchor", "nw");
                if (anchor.contains("w")) text.setTextAlign(Paint.Align.LEFT);
                else if (anchor.contains("e")) text.setTextAlign(Paint.Align.RIGHT);
                else text.setTextAlign(Paint.Align.CENTER);
                text.getFontMetrics(fm);
                float px = ox + (float) it.optDouble("x", 0);
                float py = oy + (float) it.optDouble("y", 0);
                if (anchor.startsWith("n")) py += -fm.ascent;
                else if (anchor.startsWith("s")) py += -fm.descent;
                else py += (fm.descent - fm.ascent) / 2f - fm.descent;
                c.drawText(it.optString("text", ""), px, py, text);
                text.setTextAlign(Paint.Align.LEFT);
                break;
            }
            default:
                break;
        }
        stroke.setPathEffect(new DashPathEffect(new float[]{1, 1}, 0)); // 复位成无害值
        stroke.setPathEffect(null);
    }

    private String clipToWidth(String s, float max) {
        if (s == null || s.isEmpty()) return "";
        if (text.measureText(s) <= max) return s;
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            b.append(s.charAt(i));
            if (text.measureText(b.toString()) > max - text.measureText("…")) break;
        }
        return b.append('…').toString();
    }

    /* ---------------- 触摸 ---------------- */

    @Override
    public boolean onInterceptTouchEvent(MotionEvent e) {
        return true;
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        Frame f;
        synchronized (this) {
            f = frame;
        }
        if (f == null) return true;
        float px = e.getX();
        float py = e.getY();
        if (e.getAction() == MotionEvent.ACTION_DOWN) {
            // 标题栏右侧关闭
            if (py >= f.y && py <= f.y + dp(TITLE_H)
                    && px >= f.x + f.w - dp(CLOSE_W) && px <= f.x + f.w) {
                commitEdit();
                apply("{\"cmd\":\"hide\"}");
                return true;
            }
            for (int i = f.nodes.size() - 1; i >= 0; i--) {
                Node n = f.nodes.get(i);
                float nx = f.x + n.x, ny = f.y + n.y;
                if (px < nx || px > nx + n.w || py < ny || py > ny + n.h) continue;
                switch (n.type) {
                    case "button":
                        commitEdit();
                        post("{\"id\":" + JSONObject.quote(n.id) + ",\"ev\":\"command\"}");
                        return true;
                    case "check":
                        commitEdit();
                        n.checked = !n.checked;
                        dirty = true;
                        post("{\"id\":" + JSONObject.quote(n.id) + ",\"ev\":\"command\",\"c\":"
                                + (n.checked ? "1" : "0") + "}");
                        return true;
                    case "edit":
                        focusEdit(n);
                        return true;
                    case "list": {
                        int lh = Math.max(dp(12), (int) ((n.fs > 0 ? n.fs : dp(13)) * 1.35f));
                        int idx = (int) ((py - ny) / lh);
                        if (idx >= 0 && idx < n.items.size()) {
                            n.sel = idx;
                            dirty = true;
                            post("{\"id\":" + JSONObject.quote(n.id) + ",\"ev\":\"select\",\"i\":" + idx + "}");
                        }
                        return true;
                    }
                    default:
                        commitEdit();
                        return true;
                }
            }
            commitEdit();     // 点空白处收起键盘
        }
        return true;
    }

    private void focusEdit(Node n) {
        if (focused != null && focused != n) commitEdit();
        focused = n;
        cursor = n.text.length();
        ime.setText(n.text);
        ime.setSelection(cursor);
        ime.requestFocus();
        InputMethodManager imm = (InputMethodManager) getContext()
                .getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null) imm.showSoftInput(ime, InputMethodManager.SHOW_IMPLICIT);
        dirty = true;
    }

    private void commitEdit() {
        if (focused == null) return;
        focused = null;
        hideIme();
        dirty = true;
    }

    private void hideIme() {
        InputMethodManager imm = (InputMethodManager) getContext()
                .getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null) imm.hideSoftInputFromWindow(ime.getWindowToken(), 0);
        ime.clearFocus();
    }

    /* ---------------- 工具 ---------------- */

    private void post(String json) {
        AythonBridge.pushTkEvent(json);
    }

    private static int color(String s, int def) {
        if (s == null) return def;
        s = s.trim();
        if (s.isEmpty() || "none".equalsIgnoreCase(s)) return Color.TRANSPARENT;
        try {
            if (s.startsWith("#")) {
                if (s.length() == 7) return 0xFF000000 | Integer.parseInt(s.substring(1), 16);
                if (s.length() == 9) return (int) Long.parseLong(s.substring(1), 16);
                if (s.length() == 4) {
                    int r = Integer.parseInt(s.substring(1, 2), 16) * 17;
                    int g = Integer.parseInt(s.substring(2, 3), 16) * 17;
                    int b = Integer.parseInt(s.substring(3, 4), 16) * 17;
                    return 0xFF000000 | (r << 16) | (g << 8) | b;
                }
            }
            return Color.parseColor(s);
        } catch (Throwable t) {
            return def;
        }
    }
}
