"""ttk 的最小替身：把常用控件直接映射到基础控件，主题相关的一律忽略。"""

from tkinter import (  # noqa: F401
    Frame, Label, Button, Entry, Checkbutton, Canvas, Listbox,
    StringVar, IntVar, DoubleVar, BooleanVar, END, NORMAL, DISABLED,
    LEFT, RIGHT, TOP, BOTTOM, BOTH, X, Y, NONE, W, E, N, S,
)


class Style:
    def __init__(self, master=None):
        self.theme_use = self._noop

    def _noop(self, *a, **k):
        return None

    def configure(self, *a, **k):
        return None

    def map(self, *a, **k):
        return None


class Separator(Frame):
    def __init__(self, master=None, **kw):
        super().__init__(master, **kw)
        self.opts["bg"] = kw.get("bg", "#d0d0d0")

    def req_size(self):
        return (10, 2)


class LabelFrame(Frame):
    def __init__(self, master=None, **kw):
        super().__init__(master, **kw)
        self.opts["text"] = kw.get("text", "")
        self.opts["bg"] = kw.get("bg", "#f4f4f4")


class Combobox(Entry):
    """下拉框的降级实现：就是一个可输入的 Entry。

    values 只保存在本地，get()/set() 正常，弹出列表不可用。
    """

    def __init__(self, master=None, **kw):
        super().__init__(master, **kw)
        self.values = list(kw.get("values", []) or [])

    def set(self, v):
        self.text = str(v)
        if self.var is not None:
            self.var.set(self.text)
        _invalidate(self)

    def current(self, index=None):
        if index is None:
            try:
                return self.values.index(self.text)
            except ValueError:
                return -1
        if 0 <= index < len(self.values):
            self.set(self.values[index])


class Progressbar(Frame):
    def __init__(self, master=None, **kw):
        super().__init__(master, **kw)
        self.value = 0
        self.maximum = kw.get("maximum", 100)

    def __setitem__(self, key, value):
        if key == "value":
            self.value = value
        else:
            super().__setitem__(key, value)

    def _on_config(self, kw):
        if "value" in kw:
            self.value = kw["value"]

    def req_size(self):
        return (200, 8)


def _invalidate(widget=None):
    from tkinter import _invalidate as inv
    inv(widget)
