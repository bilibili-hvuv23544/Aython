"""最小示例：hello.py"""
import os
import sys
import platform

print("Hello from Python", sys.version.split()[0])
print("平台：", platform.machine(), platform.system())
print("应用目录：", os.getcwd())
print("工作目录内容：")
for name in sorted(os.listdir("."))[:20]:
    print("  -", name)

print("\n试试：python tkdemo.py")
