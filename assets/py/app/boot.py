"""Aython 解释器启动脚本。

由 JNI 在 Py_Initialize 之后 import：把 stdout/stderr 接到终端，
再把 tkinter 兼容层需要的东西准备好。每跑完一个作业会再调一次 reset()，
防止脚本自己改过 sys.stdout 之后输出就丢了。
"""

import os
import sys
import _aython


class _TermWriter:
    encoding = "utf-8"
    errors = "replace"

    def __init__(self, tag):
        self._tag = tag

    def write(self, s):
        if not isinstance(s, str):
            s = str(s)
        if s:
            _aython.write(s)
        return len(s)

    def writelines(self, lines):
        for line in lines:
            self.write(line)

    def flush(self):
        _aython.flush()

    def isatty(self):
        return True

    def fileno(self):
        raise OSError("terminal has no fileno")

    def close(self):
        pass


_stdout = _TermWriter("stdout")
_stderr = _TermWriter("stderr")


_MM = "%d.%d" % sys.version_info[:2]
_TAG = "%d%d" % sys.version_info[:2]


def reset():
    sys.stdout = _stdout
    sys.stderr = _stderr
    # 标准库 zip / site-packages：不依赖 prefix 推导，缺了就直接插进去
    for _p in (os.path.join(sys.prefix, "lib", "python%s.zip" % _TAG),
               os.path.join(sys.prefix, "lib", "python%s" % _MM, "site-packages")):
        if os.path.exists(_p) and _p not in sys.path:
            sys.path.insert(0, _p)
    app = _aython.app_dir()
    if app and app not in sys.path:
        sys.path.insert(0, app)


reset()

# input() 直接读终端：GUI 里没有 stdin，用对话框代替太吵，就明确报错
def _no_stdin(*_a, **_k):
    raise RuntimeError("这个环境没有 stdin，请用 tkinter 或脚本参数传数据")


sys.stdin = None
