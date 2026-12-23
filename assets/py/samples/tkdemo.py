"""tkinter 演示：一个真正常驻在屏幕上的窗口。

    python tkdemo.py

窗口由 TkHost 渲染（不是真正的 Tk，但 API 用法基本一致）。
"""
import tkinter as tk
from tkinter import messagebox


def main():
    root = tk.Tk()
    root.title("tkinter 演示")

    tk.Label(root, text="跑在 Android 上的 tkinter", fg="#1a3d6d",
             font=("Courier", 12)).pack(side="top", pady=6)

    body = tk.Frame(root)
    body.pack(side="top", fill="both", expand=True, padx=8, pady=4)

    left = tk.Frame(body)
    left.pack(side="left", fill="y", padx=(0, 6))

    name_var = tk.StringVar(value="")

    tk.Label(left, text="输入：", anchor="w").pack(side="top", pady=2)
    entry = tk.Entry(left, textvariable=name_var, width=14)
    entry.pack(side="top", pady=2)

    out = tk.Label(left, text="（结果在这里）", fg="#555555")
    out.pack(side="top", pady=6)

    def on_click():
        who = name_var.get().strip() or "世界"
        out.configure(text="你好，" + who + "！")
        print("按钮被点击，输入 =", who)

    tk.Button(left, text="打招呼", command=on_click).pack(side="top", pady=4)
    tk.Checkbutton(left, text="打个勾").pack(side="top", pady=4)
    tk.Button(left, text="系统对话框",
              command=lambda: messagebox.showinfo("提示", "这是 Java 弹的原生对话框")).pack(side="top", pady=4)

    canvas = tk.Canvas(body, width=260, height=300, bg="#fbfbfb")
    canvas.pack(side="right", fill="both", expand=True, padx=4, pady=4)
    canvas.create_rectangle(12, 12, 248, 288, fill="#e9f2fc", outline="#3b6ea5")
    canvas.create_text(130, 60, text="Canvas", fs=18, fill="#25456e")
    canvas.create_oval(60, 110, 200, 250, fill="#f7c873", outline="#c8952f")
    canvas.create_line(12, 280, 248, 280, fill="#3b6ea5")

    print("窗口已启动，关掉窗口或按 ^D 退出")
    root.mainloop()


main()
