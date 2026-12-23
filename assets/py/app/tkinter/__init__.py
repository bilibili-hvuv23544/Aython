"""tkinter 兼容层（Aython 版）。

Android 上没有 X11，标准 Tk 无法弹窗，所以这里用纯 Python 重新实现了一份
「够用的 tkinter」：布局在 Python 侧算成绝对像素，Java 侧负责把一棵视图描述
渲染成真实 Android 控件（见 TkHost.java）。

支持：Tk / Toplevel / Frame / Label / Button / Entry / Text / Checkbutton /
Canvas / Listbox，三种几何管理器 pack / grid / place，StringVar 等变量，
after / update / update_idletasks / mainloop / destroy，
以及 messagebox / filedialog / ttk 的常用部分。

不支持（会明确报错或静默降级）：Notebook、Treeview、Menu、Canvas 的
事件绑定、图片、ttk 主题。
"""

import json
import time

import _aython

__all__ = [
    "Tk", "Toplevel", "Frame", "Label", "Button", "Entry", "Text",
    "Checkbutton", "Canvas", "Listbox", "StringVar", "IntVar", "DoubleVar",
    "BooleanVar", "mainloop", "TclError", "W", "E", "N", "S", "LEFT", "RIGHT",
    "TOP", "BOTTOM", "BOTH", "X", "Y", "NONE", "END", "DISABLED", "NORMAL",
]


class TclError(Exception):
    pass


# --- 几何常量 -------------------------------------------------------------
W, E, N, S = "w", "e", "n", "s"
LEFT, RIGHT, TOP, BOTTOM = "left", "right", "top", "bottom"
BOTH, X, Y, NONE = "both", "x", "y", "none"
END = "end"
NORMAL, DISABLED = "normal", "disabled"

# --- 屏幕参数 -------------------------------------------------------------
_density = 3.0
_screen_w, _screen_h = 1080, 1920


def _read_screen():
    global _density, _screen_w, _screen_h
    try:
        info = _aython.screen() or ""
        size, _, dens = info.partition("@")
        w, _, h = size.partition("x")
        _screen_w, _screen_h = int(w), int(h)
        _density = float(dens or 3.0)
    except Exception:
        pass


_read_screen()

_CHAR_W = 0.62      # 等宽字体平均字宽系数
_LINE_H = 1.45


def _px(v, default=0):
    """Tk 的像素就是物理像素：几何一律 1:1，只有字号才按屏幕密度放大"""
    try:
        return int(round(float(v))) if v is not None else default
    except Exception:
        return default


def _font_px(spec):
    """font=("Courier", 12) / 12 / "TkFixedFont" → 像素字号"""
    size = 10
    if isinstance(spec, (int, float)):
        size = spec
    elif isinstance(spec, (tuple, list)) and len(spec) >= 2:
        try:
            size = abs(int(spec[1]))
        except Exception:
            size = 10
    return max(8, int(size * _density))


def _char_em(ch):
    """单字符宽度（单位 em）。用的是 Terrarum 位图字体的口径：
    全角/汉字≈1em，ASCII 半角≈0.5em，避免中文标签算窄了被截断。"""
    o = ord(ch)
    if o < 0x80:
        return _CHAR_W
    if 0xFF61 <= o <= 0xFFDC:      # 半角片假名等
        return _CHAR_W
    return 1.0


def _text_w(text, fs):
    if not text:
        return 6
    return int(sum(_char_em(c) for c in str(text)) * fs) + 6


_widget_seq = [0]


def _next_id():
    _widget_seq[0] += 1
    return "w%d" % _widget_seq[0]


# ---------------------------------------------------------------------------
# 布局
# ---------------------------------------------------------------------------
class _Widget:
    _kind = "frame"

    def __init__(self, master=None, **kw):
        _widget_seq[0] += 1
        self._id = "w%d" % _widget_seq[0]
        self.master = master
        self.children = []
        self.opts = {
            "bg": kw.get("bg", kw.get("background", None)),
            "fg": kw.get("fg", kw.get("foreground", None)),
            "font": kw.get("font", None),
            "text": kw.get("text", ""),
            "width": kw.get("width", None),
            "height": kw.get("height", None),
        }
        self.pack_info = None
        self.grid_info = None
        self.place_info = None
        self.x = self.y = 0
        self.w = self.h = 0
        self.visible = True
        if master is not None and getattr(master, "children", None) is not None:
            master.children.append(self)

    # -- 常用配置接口 ------------------------------------------------------
    def configure(self, **kw):
        if "text" in kw:
            self.opts["text"] = kw["text"]
        if "bg" in kw or "background" in kw:
            self.opts["bg"] = kw.get("bg", kw.get("background"))
        if "fg" in kw or "foreground" in kw:
            self.opts["fg"] = kw.get("fg", kw.get("foreground"))
        if "font" in kw:
            self.opts["font"] = kw["font"]
        if "width" in kw:
            self.opts["width"] = kw["width"]
        if "height" in kw:
            self.opts["height"] = kw["height"]
        self._on_config(kw)
        _invalidate(self)

    config = configure

    def _on_config(self, kw):
        pass

    def cget(self, key):
        return self.opts.get(key)

    def __getitem__(self, key):
        return self.opts.get(key)

    def __setitem__(self, key, value):
        self.configure(**{key: value})

    # -- 几何管理 ----------------------------------------------------------
    def pack(self, **kw):
        self.pack_info = {
            "side": kw.get("side", TOP),
            "fill": kw.get("fill", NONE),
            "expand": bool(kw.get("expand", 0)),
            "padx": _px(kw.get("padx", 0)),
            "pady": _px(kw.get("pady", 0)),
            "anchor": kw.get("anchor", W),
        }
        self.grid_info = self.place_info = None
        _invalidate(self)
        return self

    def grid(self, **kw):
        self.grid_info = {
            "row": int(kw.get("row", 0)),
            "column": int(kw.get("column", 0)),
            "rowspan": int(kw.get("rowspan", 1)),
            "columnspan": int(kw.get("columnspan", 1)),
            "sticky": kw.get("sticky", ""),
            "padx": _px(kw.get("padx", 0)),
            "pady": _px(kw.get("pady", 0)),
        }
        self.pack_info = self.place_info = None
        _invalidate(self)
        return self

    def place(self, **kw):
        self.place_info = kw
        self.pack_info = self.grid_info = None
        _invalidate(self)
        return self

    def pack_forget(self):
        self.pack_info = None
        _invalidate(self)

    def grid_forget(self):
        self.grid_info = None
        _invalidate(self)

    def destroy(self):
        if self.master is not None and self in self.master.children:
            self.master.children.remove(self)
        for c in list(self.children):
            c.destroy()
        _invalidate(self)

    def winfo_width(self):
        return self.w

    def winfo_height(self):
        return self.h

    def winfo_screenwidth(self):
        return _screen_w

    def winfo_screenheight(self):
        return _screen_h

    def update(self):
        _pump(0)
        _flush_all()

    def update_idletasks(self):
        self.update()

    def after(self, ms, func=None, *args):
        return _after(int(ms), func, args)

    def bell(self):
        pass

    def focus_set(self):
        pass

    # -- 尺寸 --------------------------------------------------------------
    def req_size(self):
        return (0, 0)


class Frame(_Widget):
    _kind = "frame"

    def req_size(self):
        """按子控件的 pack/grid 方向累加，得到容器自然尺寸（与 Tk 行为一致）"""
        need_w = need_h = 0
        cols, rows = {}, {}
        for c in self.children:
            cw, ch = c.req_size()
            info = c.pack_info
            if info is not None:
                padx, pady = info["padx"], info["pady"]
                if info["side"] in (TOP, BOTTOM):
                    need_h += ch + 2 * pady
                    need_w = max(need_w, cw + 2 * padx)
                else:
                    need_w += cw + 2 * padx
                    need_h = max(need_h, ch + 2 * pady)
                continue
            info = c.grid_info
            if info is not None:
                col, row = info["column"], info["row"]
                cols[col] = max(cols.get(col, 0), cw + 2 * info["padx"])
                rows[row] = max(rows.get(row, 0), ch + 2 * info["pady"])
                continue
            info = c.place_info
            if info is not None:
                need_w = max(need_w, _px(info.get("width")) or cw)
                need_h = max(need_h, _px(info.get("height")) or ch)
        if cols:
            need_w = max(need_w, sum(cols.values()))
        if rows:
            need_h = max(need_h, sum(rows.values()))
        return (need_w + 2 * _px(self.opts.get("padx") or 0),
                need_h + 2 * _px(self.opts.get("pady") or 0))


class Label(_Widget):
    _kind = "label"

    def req_size(self):
        fs = _font_px(self.opts.get("font"))
        text = str(self.opts.get("text") or "")
        lines = text.count("\n") + 1
        w = _text_w(max(text, key=len) if "\n" in text else text, fs)
        return (w, int(fs * _LINE_H * lines))


class Button(_Widget):
    _kind = "button"

    def __init__(self, master=None, **kw):
        super().__init__(master, **kw)
        self.command = kw.get("command")
        self.opts["state"] = kw.get("state", NORMAL)

    def _on_config(self, kw):
        if "command" in kw:
            self.command = kw["command"]
        if "state" in kw:
            self.opts["state"] = kw["state"]

    def invoke(self):
        if self.command and self.opts.get("state") != DISABLED:
            self.command()

    def req_size(self):
        fs = _font_px(self.opts.get("font"))
        text = str(self.opts.get("text") or "")
        return (_text_w(text, fs) + _px(20), int(fs * 2.4))


class Entry(_Widget):
    _kind = "edit"

    def __init__(self, master=None, **kw):
        super().__init__(master, **kw)
        self.text = kw.get("textvariable").get() if kw.get("textvariable") else kw.get("text", "")
        self.var = kw.get("textvariable")
        self.show = kw.get("show")
        self.callbacks = []

    def _on_config(self, kw):
        if "textvariable" in kw:
            self.var = kw["textvariable"]

    def get(self):
        return self.text

    def insert(self, index, s):
        self.text = (self.text or "") + str(s)
        if self.var is not None:
            self.var.set(self.text)
        _invalidate(self)

    def delete(self, first, last=None):
        self.text = ""
        if self.var is not None:
            self.var.set("")
        _invalidate(self)

    def bind(self, seq, func, add=None):
        self.callbacks.append(func)

    def req_size(self):
        fs = _font_px(self.opts.get("font"))
        cols = self.opts.get("width") or 18
        try:
            cols = int(cols)
        except Exception:
            cols = 18
        return (int(cols * fs * _CHAR_W) + _px(12), int(fs * 2.0))


class Text(_Widget):
    _kind = "edit"

    def __init__(self, master=None, **kw):
        super().__init__(master, **kw)
        self.buffer = kw.get("text", "")
        self.multi = True

    def get(self, first=None, last=None):
        return self.buffer

    def insert(self, index, s):
        self.buffer = (self.buffer or "") + str(s)
        _invalidate(self)

    def delete(self, first, last=None):
        if str(first) in ("1.0", "0", "0.0") and last in (None, END):
            self.buffer = ""
        else:
            self.buffer = ""
        _invalidate(self)

    def bind(self, seq, func, add=None):
        pass

    def req_size(self):
        fs = _font_px(self.opts.get("font"))
        cols = int(self.opts.get("width") or 24)
        rows = int(self.opts.get("height") or 6)
        return (int(cols * fs * _CHAR_W), int(rows * fs * _LINE_H))


class Checkbutton(_Widget):
    _kind = "check"

    def __init__(self, master=None, **kw):
        super().__init__(master, **kw)
        self.var = kw.get("variable")
        self.command = kw.get("command")
        self.checked = bool(self.var.get()) if self.var is not None else bool(kw.get("onvalue", 1))

    def _on_config(self, kw):
        if "command" in kw:
            self.command = kw["command"]
        if "variable" in kw:
            self.var = kw["variable"]

    def req_size(self):
        fs = _font_px(self.opts.get("font"))
        return (_text_w(str(self.opts.get("text") or ""), fs) + _px(36), int(fs * 2.2))


class Listbox(_Widget):
    _kind = "list"

    def __init__(self, master=None, **kw):
        super().__init__(master, **kw)
        self.items = []
        self.sel = -1

    def insert(self, index, *items):
        for it in items:
            self.items.append(str(it))
        _invalidate(self)

    def delete(self, first, last=None):
        if str(first) == "0" and last in (None, END):
            self.items = []
        _invalidate(self)

    def curselection(self):
        return (self.sel,) if self.sel >= 0 else ()

    def get(self, index):
        return self.items[int(index)]

    def size(self):
        return len(self.items)

    def req_size(self):
        fs = _font_px(self.opts.get("font"))
        w = max([_text_w(i, fs) for i in self.items] + [60])
        h = int(max(3, len(self.items)) * fs * _LINE_H)
        return (w + _px(8), h)


class Canvas(_Widget):
    _kind = "canvas"

    def __init__(self, master=None, **kw):
        super().__init__(master, **kw)
        self.items = []
        self._seq = 0

    def _add(self, kind, **kw):
        self._seq += 1
        item = {"t": kind, "id": self._seq}
        item.update(kw)
        self.items.append(item)
        _invalidate(self)
        return self._seq

    def create_rectangle(self, x1, y1, x2, y2, **kw):
        return self._add("rect", x1=x1, y1=y1, x2=x2, y2=y2, **kw)

    def create_oval(self, x1, y1, x2, y2, **kw):
        return self._add("oval", x1=x1, y1=y1, x2=x2, y2=y2, **kw)

    def create_line(self, *coords, **kw):
        if len(coords) >= 4:
            return self._add("line", x1=coords[0], y1=coords[1],
                             x2=coords[2], y2=coords[3], **kw)
        return self._add("line", **kw)

    def create_polygon(self, *coords, **kw):
        pts = []
        for c in coords:
            pts.append(c)
        return self._add("polygon", points=pts, **kw)

    def create_text(self, x, y, **kw):
        return self._add("text", x=x, y=y, **kw)

    def delete(self, which):
        if str(which) == "all":
            self.items = []
        else:
            self.items = [i for i in self.items if i["id"] != which and i["id"] != str(which)]
        _invalidate(self)

    def bind(self, seq, func, add=None):
        pass

    def req_size(self):
        w = _px(self.opts.get("width") or 0)
        h = _px(self.opts.get("height") or 0)
        return (w or 200, h or 150)


# ---------------------------------------------------------------------------
# 变量
# ---------------------------------------------------------------------------
class Variable:
    def __init__(self, master=None, value=None, name=None):
        self._v = value
        self._traces = []

    def get(self):
        return self._v

    def set(self, value):
        self._v = value
        for cb in list(self._traces):
            try:
                cb()
            except Exception:
                pass

    def trace_add(self, mode, callback):
        self._traces.append(callback)


class StringVar(Variable):
    def __init__(self, master=None, value="", name=None):
        super().__init__(master, value)


class IntVar(Variable):
    def __init__(self, master=None, value=0, name=None):
        super().__init__(master, int(value or 0))


class DoubleVar(Variable):
    def __init__(self, master=None, value=0.0, name=None):
        super().__init__(master, float(value or 0.0))


class BooleanVar(Variable):
    def __init__(self, master=None, value=False, name=None):
        super().__init__(master, bool(value))


# ---------------------------------------------------------------------------
# 渲染
# ---------------------------------------------------------------------------
_dirty = [True]
_after_jobs = []
_current_root = [None]


def _invalidate(widget=None):
    _dirty[0] = True


def _flatten(widget, out, ox, oy):
    cw, ch = widget.w, widget.h
    x, y = ox + widget.x, oy + widget.y
    if widget._kind != "frame":
        fs = _font_px(widget.opts.get("font"))
        node = {
            "id": widget._id,
            "t": widget._kind,
            "x": x,
            "y": y,
            "w": max(0, cw),
            "h": max(0, ch),
            "fs": fs,
        }
        bg = widget.opts.get("bg")
        fg = widget.opts.get("fg")
        if bg:
            node["bg"] = bg
        if fg:
            node["fg"] = fg
        if widget._kind in ("label", "button", "check"):
            node["text"] = str(widget.opts.get("text") or "")
        elif widget._kind == "edit":
            node["text"] = widget.buffer if isinstance(widget, Text) else (widget.text or "")
            node["multi"] = bool(getattr(widget, "multi", False))
        elif widget._kind == "list":
            node["items"] = list(widget.items)
            node["sel"] = widget.sel
        elif widget._kind == "canvas":
            node["items"] = _canvas_items(widget, cw, ch)
        if widget._kind == "check":
            node["checked"] = bool(widget.checked)
        out.append(node)
    for c in widget.children:
        if c.pack_info is None and c.grid_info is None and c.place_info is None:
            continue
        _flatten(c, out, x, y)


def _canvas_items(canvas, cw, ch):
    out = []
    for it in canvas.items:
        d = {"t": it.get("t")}
        for k in ("x1", "y1", "x2", "y2", "x", "y", "fs", "text", "fill",
                  "outline", "w", "anchor", "points"):
            if k in it:
                v = it[k]
                if k in ("fill", "outline") and isinstance(v, str):
                    pass
                d[k] = v
        if "fill" in d and "fg" in it:
            d["fill"] = it["fg"]
        out.append(d)
    return out


def _layout_all(root):
    """从根窗口开始递归算绝对坐标"""
    _layout_one(root, 0, 0, root.w, root.h)


def _layout_one(widget, x, y, w, h):
    widget.x, widget.y, widget.w, widget.h = x, y, w, h
    _layout_children(widget)


def _layout_children(widget):
    """按各子控件自己的几何管理器，把父容器分给它们"""
    packed = [c for c in widget.children if c.pack_info is not None]
    gridded = [c for c in widget.children if c.grid_info is not None]
    placed = [c for c in widget.children if c.place_info is not None]

    if packed:
        _layout_pack(packed, widget.w, widget.h)
    if gridded:
        _layout_grid(gridded, widget.w, widget.h)
    for c in placed:
        info = c.place_info
        cw = _px(info.get("width")) or int(float(info.get("relwidth", 0)) * widget.w)
        chh = _px(info.get("height")) or int(float(info.get("relheight", 0)) * widget.h)
        if not cw or not chh:
            rw, rh = c.req_size()
            cw = cw or rw
            chh = chh or rh
        cx = _px(info.get("x", 0)) + int(float(info.get("relx", 0)) * widget.w)
        cy = _px(info.get("y", 0)) + int(float(info.get("rely", 0)) * widget.h)
        _layout_one(c, cx, cy, max(0, cw), max(0, chh))

    for c in widget.children:
        if c.pack_info is None and c.grid_info is None and c.place_info is None:
            c.x = c.y = 0
            c.w, c.h = c.req_size()


def _layout_pack(children, aw, ah):
    """pack 布局：先按自然尺寸摆一遍，再把剩余空间分给 expand 的控件"""
    main_vertical = any(c.pack_info["side"] in (TOP, BOTTOM) for c in children)
    expanders = [c for c in children if c.pack_info.get("expand")]

    need = 0
    for c in children:
        rw, rh = c.req_size()
        padx, pady = c.pack_info["padx"], c.pack_info["pady"]
        if c.pack_info["side"] in (TOP, BOTTOM):
            need += rh + 2 * pady
        else:
            need += rw + 2 * padx
    avail = ah if main_vertical else aw
    extra_each = max(0, (avail - need) // len(expanders)) if expanders else 0

    x = y = 0
    w, h = aw, ah
    cur = {"top": y, "bottom": y + h, "left": x, "right": x + w}
    for c in children:
        info = c.pack_info
        rw, rh = c.req_size()
        padx, pady = info["padx"], info["pady"]
        fill, side = info["fill"], info["side"]
        grow = extra_each if info.get("expand") else 0

        if side in (TOP, BOTTOM):
            cw = (w - 2 * padx) if fill in (X, BOTH) else min(rw, max(0, w - 2 * padx))
            chh = rh + grow
            chh = min(chh, max(0, cur["bottom"] - cur["top"] - 2 * pady))
            if side == TOP:
                cy = cur["top"] + pady
                cur["top"] += chh + 2 * pady
            else:
                cy = cur["bottom"] - pady - chh
                cur["bottom"] -= chh + 2 * pady
            cx = x + padx + ((w - 2 * padx) - cw) // 2
        else:
            chh = (h - 2 * pady) if fill in (Y, BOTH) else min(rh, max(0, h - 2 * pady))
            cw = min(rw + grow, max(0, cur["right"] - cur["left"] - 2 * padx))
            if side == LEFT:
                cx = cur["left"] + padx
                cur["left"] += cw + 2 * padx
            else:
                cx = cur["right"] - padx - cw
                cur["right"] -= cw + 2 * padx
            cy = y + pady + ((h - 2 * pady) - chh) // 2

        _layout_one(c, cx, cy, max(0, cw), max(0, chh))


def _layout_grid(children, aw, ah):
    x = y = 0
    w, h = aw, ah
    rows, cols = {}, {}
    need_r, need_c = {}, {}
    for c in children:
        info = c.grid_info
        rw, rh = c.req_size()
        r, col = info["row"], info["column"]
        need_r[r] = max(need_r.get(r, 0), rh + 2 * info["pady"])
        need_c[col] = max(need_c.get(col, 0), rw + 2 * info["padx"])

    total_h = sum(need_r.values())
    total_w = sum(need_c.values())
    extra_h = max(0, h - total_h)
    extra_w = max(0, w - total_w)
    nr, nc = max(need_r) + 1 if need_r else 0, max(need_c) + 1 if need_c else 0
    for r in range(nr):
        rows[r] = need_r.get(r, 0) + (extra_h // nr if nr else 0)
    for col in range(nc):
        cols[col] = need_c.get(col, 0) + (extra_w // nc if nc else 0)

    ypos, acc = {}, y
    for r in range(nr):
        ypos[r] = acc
        acc += rows[r]
    xpos, acc = {}, x
    for col in range(nc):
        xpos[col] = acc
        acc += cols[col]

    for c in children:
        info = c.grid_info
        r, col = info["row"], info["column"]
        cell_w, cell_h = cols.get(col, 0), rows.get(r, 0)
        rw, rh = c.req_size()
        st = info["sticky"] or ""
        cw = cell_w - 2 * info["padx"] if ("e" in st and "w" in st) else min(rw, cell_w)
        chh = cell_h - 2 * info["pady"] if ("n" in st and "s" in st) else min(rh, cell_h)
        cx = xpos.get(col, x) + info["padx"]
        cy = ypos.get(r, y) + info["pady"]
        if "e" in st and "w" not in st:
            cx = xpos.get(col, x) + cell_w - cw - info["padx"]
        if "s" in st and "n" not in st:
            cy = ypos.get(r, y) + cell_h - chh - info["pady"]
        _layout_one(c, cx, cy, max(0, cw), max(0, chh))


def _render(root):
    _dirty[0] = False
    _layout_all(root)
    nodes = []
    for c in root.children:
        _flatten(c, nodes, 0, 0)
    frame = {
        "cmd": "show",
        "fid": root._fid,
        "title": root._title or "tk",
        "x": root._x,
        "y": root._y,
        "w": root.w,
        "h": root.h,
        "bg": root.opts.get("bg") or "#ffffff",
        "nodes": nodes,
    }
    _aython.tk_push(json.dumps(frame))


def _flush_all():
    root = _current_root[0]
    if root is not None and not root._destroyed and _dirty[0]:
        _render(root)


# ---------------------------------------------------------------------------
# 事件
# ---------------------------------------------------------------------------
_widget_map = {}


def _dispatch(payload):
    try:
        ev = json.loads(payload)
    except Exception:
        return
    if ev.get("ev") == "destroy":
        root = _current_root[0]
        if root is not None:
            root._destroyed = True
        return
    wid = ev.get("id")
    w = _widget_map.get(wid)
    if w is None:
        return
    kind = ev.get("ev")
    try:
        if kind == "command":
            if isinstance(w, Checkbutton):
                if w.var is not None:
                    w.var.set(bool(ev.get("c") == "1"))
                w.checked = ev.get("c") == "1"
                _invalidate(w)
                if w.command:
                    w.command()
            elif getattr(w, "command", None):
                w.command()
        elif kind == "select":
            # SurfaceView 渲染层点中列表行时回抛
            if isinstance(w, Listbox):
                i = int(ev.get("i", -1))
                if 0 <= i < len(w.items):
                    w.sel = i
                    if getattr(w, "var", None) is not None:
                        w.var.set(w.items[i])
                    _invalidate(w)
                    for cb in getattr(w, "callbacks", []):
                        try:
                            cb(None)
                        except Exception:
                            pass
        elif kind == "value":
            v = ev.get("v", "")
            if isinstance(w, Entry):
                w.text = v
                if w.var is not None:
                    w.var.set(v)
                for cb in w.callbacks:
                    try:
                        cb(None)
                    except Exception:
                        pass
            elif isinstance(w, Text):
                w.buffer = v
            _invalidate(w)
    except Exception as exc:  # 回调里的异常不能打断主循环
        import traceback
        traceback.print_exc()


def _pump(wait_ms):
    payload = _aython.tk_wait(wait_ms)
    if payload:
        _dispatch(payload)


def _after(ms, func, args):
    job = [time.monotonic() + ms / 1000.0, func, args, True]
    _after_jobs.append(job)
    return len(_after_jobs) - 1


def _run_after():
    if not _after_jobs:
        return
    now = time.monotonic()
    for job in list(_after_jobs):
        if job[3] and job[0] <= now:
            job[3] = False
            _after_jobs.remove(job)
            try:
                job[1](*job[2])
            except Exception:
                import traceback
                traceback.print_exc()


# ---------------------------------------------------------------------------
# 顶层窗口
# ---------------------------------------------------------------------------
class Tk(_Widget):
    _kind = "frame"

    def __init__(self, screenName=None, baseName=None, **kw):
        super().__init__(None, **kw)
        self._fid = "tk%d" % (int(time.time() * 1000) % 1000000)
        self._title = kw.get("title", "tk")
        self._destroyed = False
        # 默认按屏幕比例给窗口尺寸：手机上 560x420 这种固定值会挤成一团
        self.w = _px(kw.get("width")) or max(320, int(_screen_w * 0.92))
        self.h = _px(kw.get("height")) or max(240, int(_screen_h * 0.58))
        self._x = max(0, (_screen_w - self.w) // 2)
        self._y = max(0, (_screen_h - self.h) // 3)
        _current_root[0] = self
        _widget_map.clear()

    def title(self, s=None):
        if s is None:
            return self._title
        self._title = str(s)
        _aython.tk_push(json.dumps({"cmd": "title", "title": self._title}))
        return s

    wm_title = title

    def geometry(self, spec=None):
        if spec is None:
            return "%dx%d+%d+%d" % (self.w, self.h, self._x, self._y)
        try:
            size, _, pos = str(spec).partition("+")
            w, _, h = size.partition("x")
            self.w = int(w) if w else self.w
            self.h = int(h) if h else self.h
            if pos:
                parts = [int(p) for p in str(spec).split("+")[1:]]
                if len(parts) >= 2:
                    self._x, self._y = parts[0], parts[1]
            elif "-" in str(spec):
                self._x = (_screen_w - self.w) // 2
                self._y = max(0, (_screen_h - self.h) // 3)
        except Exception:
            pass
        _invalidate(self)
        return spec

    def wm_geometry(self, spec=None):
        return self.geometry(spec)

    def resizable(self, *a):
        pass

    def minsize(self, *a):
        pass

    def maxsize(self, *a):
        pass

    def configure(self, **kw):
        super().configure(**kw)
        if "title" in kw:
            self.title(kw["title"])
        _invalidate(self)

    config = configure

    def protocol(self, name, func):
        pass

    def withdraw(self):
        self.visible = False
        _aython.tk_push(json.dumps({"cmd": "hide"}))

    def deiconify(self):
        self.visible = True
        _invalidate(self)

    def mainloop(self, n=0):
        _mainloop(self)

    def quit(self):
        self._destroyed = True

    def destroy(self):
        self._destroyed = True
        _aython.tk_push(json.dumps({"cmd": "hide"}))


class Toplevel(Tk):
    def __init__(self, master=None, **kw):
        super().__init__(**kw)
        self.master = master


def _mainloop(root=None):
    root = root or _current_root[0]
    if root is None:
        return
    while not root._destroyed:
        _pump(60)
        _run_after()
        _flush_all()
    _aython.tk_push(json.dumps({"cmd": "hide"}))


def mainloop(n=0):
    _mainloop(None)


def _register(widget):
    _widget_map[widget._id] = widget
    for c in widget.children:
        _register(c)


# 每次渲染前重建 id → widget 映射，保证事件能落到对象上
_orig_render = _render


def _render_with_map(root):
    _widget_map.clear()
    _register(root)
    _orig_render(root)


_render = _render_with_map
