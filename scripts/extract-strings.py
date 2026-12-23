#!/usr/bin/env python3
"""把 Java 里的中文字面量搬到 res/values/strings.xml，并改写成 Res.s(R.string.x)。

一次性脚本：跑完把改过的 .java 和 strings.xml 留在仓库里，之后手改就行。
"""
import glob
import os
import re
import sys

CJK = re.compile(r'[\u4e00-\u9fff\u3000-\u303f\uff00-\uffef]')
LIT = re.compile(r'"((?:[^"\\\n]|\\.)*)"')
ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
JAVA = sorted(glob.glob(os.path.join(ROOT, 'app/src/**/*.java'), recursive=True))
XML = os.path.join(ROOT, 'app/res/values/strings.xml')


def xml_escape(v):
    v = v.replace('&', '&amp;').replace('<', '&lt;').replace('>', '&gt;')
    # 用双引号包住以便保留首尾空格；内部引号转义
    v = v.replace('"', '\\"')
    return '"%s"' % v


def key_for(path, used):
    stem = os.path.splitext(os.path.basename(path))[0].lower()
    stem = re.sub(r'[^a-z0-9]+', '_', stem).strip('_')
    n = 1
    while True:
        k = '%s_%02d' % (stem, n)
        if k not in used:
            used.add(k)
            return k
        n += 1


def main():
    used = set()
    by_text = {}          # 原文 -> key（同文复用）
    order = []
    changed = []

    for path in JAVA:
        if path.endswith('Res.java'):
            continue
        src = open(path, encoding='utf-8').read()
        hits = []

        def repl(m):
            body = m.group(1)
            if not CJK.search(body):
                return m.group(0)
            if body not in by_text:
                k = key_for(path, used)
                by_text[body] = k
                order.append((k, body))
            hits.append(by_text[body])
            return 'Res.s(R.string.%s)' % by_text[body]

        new = LIT.sub(repl, src)
        if new != src:
            # 静态字段初始化早于 onCreate，Res 还没拿到 Context
            for m in LIT.finditer(src):
                if CJK.search(m.group(1)):
                    line_start = src.rfind('\n', 0, m.start()) + 1
                    line = src[line_start:src.find('\n', m.start())]
                    if 'static final' in line or re.search(r'static\b', line):
                        print('  ! 静态字段里有中文，需手工处理: %s: %s' % (path, line.strip()[:80]))
            open(path, 'w', encoding='utf-8').write(new)
            changed.append((os.path.relpath(path, ROOT), len(hits)))

    # strings.xml：保留 app_name，其余全量重写
    head = ('<?xml version="1.0" encoding="utf-8"?>\n'
            '<!-- 由 scripts/extract-strings.py 生成：命令行/界面文案集中在这里，编进 resources.arsc -->\n'
            '<resources>\n'
            '    <string name="app_name">Aython</string>\n')
    body = []
    for k, text in order:
        body.append('    <string name="%s">%s</string>\n' % (k, xml_escape(text)))
    open(XML, 'w', encoding='utf-8').write(head + ''.join(body) + '</resources>\n')

    print('字面量 %d 条（去重后 %d 个资源）' % (sum(n for _, n in changed), len(order)))
    for f, n in changed:
        print('  %4d %s' % (n, f))


if __name__ == '__main__':
    sys.exit(main())
