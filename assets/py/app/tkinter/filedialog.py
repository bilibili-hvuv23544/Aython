"""filedialog：直接调系统 SAF 选择器，返回的是应用目录里的真实路径。

因为 Android 的存储模型和桌面不同，这里返回的是「已经复制进应用目录」的
文件绝对路径；saveas 也不写回原目录，而是给一个建议文件名。
"""

import os

import _aython


def askopenfilename(**kw):
    p = _aython.pick_file()
    return p or ""


def askopenfilenames(**kw):
    p = _aython.pick_file()
    return (p,) if p else ()


def askopenfile(mode="r", **kw):
    p = askopenfilename(**kw)
    return open(p, mode, encoding="utf-8") if p else None


def askdirectory(**kw):
    p = _aython.pick_folder()
    return p or ""


def asksaveasfilename(**kw):
    initial = kw.get("initialfile") or "untitled.txt"
    app = _aython.app_dir()
    return os.path.join(app, initial)
