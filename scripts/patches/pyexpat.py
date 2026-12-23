"""pyexpat 垫片（Aython 专用，非 CPython 原件）。

本构建没有把 CPython 自带的 expat 编进来：Android 上没有系统 expat，静态链接
要么走 `--with-system-expat` 自己先编一份 libexpat，要么把 `Modules/expat/*.c`
塞进静态模块表——两条路都要连着 CPython 一起重编。

问题是不编它，pip 就完全跑不起来：`pip` → `pip._internal.commands.search`
→ `import xmlrpc.client` → `from xml.parsers import expat` → `import pyexpat`
→ ModuleNotFoundError，一条链上全塌。

所以这里放一个**能 import、一解析就报清楚错**的替身：

* `import pip` / `import xml.etree.ElementTree` 正常（这些模块只在调用时才用 expat）；
* 真去 `ParserCreate()` 会抛 RuntimeError，并说明怎么拿到真的解释器。

想彻底支持 XML：用 `scripts/build-python.sh` 加 `--with-expat` 重编解释器，
这个 .py 会被静态编入的 C 模块自动盖掉（内置模块优先于路径查找）。
"""

import sys
import types

__all__ = [
    "ParserCreate", "XMLParserType", "error", "ExpatError",
    "version_info", "EXPAT_VERSION", "features", "model", "errors",
    "XML_PARAM_ENTITY_PARSING_NEVER",
    "XML_PARAM_ENTITY_PARSING_UNLESS_STANDALONE",
    "XML_PARAM_ENTITY_PARSING_ALWAYS",
]

version_info = (2, 6, 0)
EXPAT_VERSION = "expat-shim-for-aython"
features = []

XML_PARAM_ENTITY_PARSING_NEVER = 0
XML_PARAM_ENTITY_PARSING_UNLESS_STANDALONE = 1
XML_PARAM_ENTITY_PARSING_ALWAYS = 2


class ExpatError(Exception):
    """与 expat.error 同名的基类，保证 except 能接住。"""


error = ExpatError


class XMLParserType(object):
    """占位类型。真解析器和它无关，只是为了 import 时的类型注解不炸。"""


def ParserCreate(encoding=None, namespace_separator=None, intern=None):
    raise RuntimeError(
        "pyexpat 未编入本解释器：这个 Aython 构建没有静态链接 expat。"
        "纯 Python 侧 import xml.* 可用，但真正解析 XML 需要重编解释器"
        "（给 build-python.sh 加 --with-expat，或改用 lxml/自己解析文本）。"
    )


def _submodule(name):
    m = types.ModuleType("pyexpat." + name)
    m.__doc__ = "占位子模块（见 pyexpat 垫片说明）"
    sys.modules["pyexpat." + name] = m
    return m


model = _submodule("model")
errors = _submodule("errors")
