"""messagebox：全部走系统的阻塞式对话框。

限制：系统对话框只提供单个「好」按钮，所以 ask* 系列答不了「否」，
统一返回 True / "yes"。要真正二选一时，请在脚本里用 Button 自己搭。
"""

import _aython


def _show(title, message, kind="info"):
    _aython.messagebox(str(title), str(message))


def showinfo(title=None, message=None, **kw):
    _show(title or "提示", message or "", "info")


def showwarning(title=None, message=None, **kw):
    _show(title or "警告", message or "", "warn")


def showerror(title=None, message=None, **kw):
    _show(title or "错误", message or "", "error")


def askokcancel(title=None, message=None, **kw):
    _show(title or "确认", message or "", "ask")
    return True


def askyesno(title=None, message=None, **kw):
    _show(title or "确认", message or "", "ask")
    return True


def askquestion(title=None, message=None, **kw):
    _show(title or "询问", message or "", "ask")
    return "yes"


def askretrycancel(title=None, message=None, **kw):
    _show(title or "重试", message or "", "ask")
    return True
