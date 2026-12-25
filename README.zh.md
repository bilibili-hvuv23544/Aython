# Aython —— 把 CPython + 终端塞进一个 APK

[English](README.md)

现在只是测试，不是正式版

一个**完全不用 Gradle**的 Android 工程：`aapt2 + javac + d8 + zipalign(+apksigner)` 手工串起来，
把交叉编译好的 CPython（**三套 ABI**）打进 APK，用 JNI 嵌进一个全屏终端里跑。
终端里敲 `python xxx.py`，脚本里 `import tkinter`，窗口就真的铺在屏幕上。

```
./build.sh                 # 一条命令：自举 SDK/NDK → 编 CPython → 编 JNI → 出 Aython-unsigned.apk
./build.sh --sign          # 顺手用 debug key 签一份可直接 adb install 的
```

默认产出 **未签名** `Aython-unsigned.apk`；要装机包就加 `--sign`。

---

## 1. 三套 ABI 与两套 NDK

| ABI | 解释器产物 | 用哪套 NDK | 目标 |
|---|---|---|---|
| `arm64-v8a` | `app/lib/arm64-v8a/libarmv8a.so` | 最新 NDK（本地有 r23+ 就复用，否则下 r27c） | `aarch64-linux-android24` |
| `armeabi-v7a` | `app/lib/armeabi-v7a/libarmv7a.so` | 同上 | `armv7a-linux-androideabi24` |
| `armeabi` | `app/lib/armeabi/libarmeabi.so` | **NDK r16b** | `--target=armv5te-linux-androideabi21` |

`armeabi`（ARMv5）在 NDK r17 之后被官方删除，所以这一档必须退回 r16；
`scripts/ndk.sh` 会分别准备两套 NDK，并给 armeabi 生成一个 clang 包装脚本
（`-march=armv5te -mfloat-abi=softfp -mfpu=vfpv3-d16`），autoconf 那边看到的就是一个普通 CC。

库名去掉版本号是刻意的：`lib/<abi>/` 是 Android 上应用唯一能"带可执行文件"的目录
（安装时解到 `nativeLibraryDir`，只有那里允许 exec / dlopen）。名字里带 ABI，出问题时
`ls lib/` 一眼看清哪个包构建成功了。

```
ABIS="arm64-v8a armeabi-v7a armeabi"   # build.sh / build-python.sh 都吃这个变量
PYFULL=3.11.9                          # 换 Python 小版本（默认 3.11.9）
```

组件版本：CPython **3.11.9**、OpenSSL 3.0.15（静态）、zlib 1.3.1（静态）、minSdk 24、targetSdk 34。

---

## 2. 自动准备 android.jar

`aapt2 link -I android.jar` 需要一个**完整**的 platform jar；很多 SDK 里那份被裁过，
缺 `resources.arsc`，一链资源就报错。`scripts/sdk.sh` 的判断顺序：

1. `$SDK/platforms/*/android.jar`（按版本从高到低，逐个校验）；
2. `$SDK/android.jar`；
3. 都不合格 → 下载 `platform-34`（**腾讯镜像优先，Google 兜底**，约 60MB），
   解到 `platforms/android-34/`，再校验一次。

"完整"的判据就是两条：体积 > 5MB，且 `unzip -l` 里能看见 `resources.arsc`。

build-tools 同理：优先复用 `$SDK/build-tools/*`，没有就下 `build-tools_r34`。

---

## 3. 构建管线（每一步都能单独跑）

| 步骤 | 脚本 | 做什么 |
|---|---|---|
| 1 | `scripts/jdk.sh` | 没有 `javac` 就抓一个 Temurin 17 到 `.build/jdk` |
| 2 | `scripts/sdk.sh` | build-tools + 完整 android.jar（见上） |
| 3 | `scripts/ndk.sh` | 两套 NDK 就位 + armeabi 的 clang 包装 |
| 4 | `scripts/build-python.sh` | zlib → OpenSSL → CPython（**两遍 configure**）→ `lib<abi>.so` + `assets/py/stdlib.zip` |
| 5 | `scripts/fetch-ffmpeg.sh` | 预编译 ffmpeg → `lib/<abi>/libffmpeg.so`（失败自动退源码编） |
| 6 | `build.sh` 内联 | `clang -shared jni/aython.c` → `libaython.so` |
| 7 | `build.sh` 内联 | `aapt2 compile/link -A assets` → `base.apk` |
| 8 | `build.sh` 内联 | `javac → d8` → 塞 dex 与 `lib/<abi>/*.so` → `zipalign -p 4` |

**为什么 configure 要跑两遍**：模块清单模板 `Modules/Setup.stdlib` 是第一遍 configure
才生成的；第一遍跑完把这份清单筛成 `Modules/Setup.local`（只留不依赖第三方库的模块，
全部标 `*static*`），第二遍 configure 才会把它算进 `Makefile` 和 `config.c`。
所有 C 扩展静态链进解释器本体——Android 10+ 不许从应用可写目录 `dlopen`，
散着放 `lib-dynload` 必然失败。

安装后应用目录（`/data/data/com.hvuv23544.aython/files/`）：

```
~/
├── python/                          ← 解释器，rm --app / 也会保留它
│   └── lib/
│       ├── python311.zip            ← 标准库
│       └── python3.11/site-packages/{boot.py, tkinter/, pip…}
├── hello.py / tkdemo.py             ← 首次启动铺的示例
└── .history                         ← exit 时写入
```

---

## 4. 终端：输出区 + 功能键条 + 输入行

界面从上到下只有三样：输出区、功能键条、输入行（外加最上层的 Tk SurfaceView）。
没有 ActionBar、没有菜单。

**彩色输出**：`Ansi.java` 把 `ESC[…m` 翻成 `ForegroundColorSpan / BackgroundColorSpan /
StyleSpan / UnderlineSpan`，支持 8 色、亮色、`38;5;n` 256 色、`38;2;r;g;b` 真彩色、粗体下划线；
其它 CSI（清屏、光标移动、私有模式）直接吞掉，不会出现 `[1;32m` 这种垃圾。
所以脚本里 `print("\033[31mred")` 在屏幕上就是红的；`ls` 的目录蓝、`.py` 绿、错误红都用它。

**字体**：全局用 `assets/fonts/terrarum.otf`（Terrarum Sans Bitmap，CFF 轮廓 + COLR 彩色层），
`Fonts.mono()` 加载失败自动退回等宽。

**文案**：命令行/界面上显示的文字共 200 条集中在 `app/res/values/strings.xml`，
编进 `resources.arsc`，代码里只留 `Res.s(R.string.xxx)`（`scripts/extract-strings.py` 批量抽出来的）。

功能键条（输入行正上方）：`ESC  CTRL  ALT  ↑  ↓  ←  →`

| 键 | 行为 |
|---|---|
| `ESC` | 往输入行插入一个 ESC（`\x1b`），配合后续字符可以手搓转义序列 |
| `CTRL` | **粘滞修饰键**：点亮后输入的下一个字符被改写成控制字符（`a`→`\x01`，`c`→`\x03`，`[`→ESC…），改完自动熄灭 |
| `ALT` | 同上，下一个字符前加 ESC（`x`→`ESC x`），即终端里的 Alt 组合 |
| `↑` / `↓` | 翻历史命令 |
| `←` / `→` | 在输入行里移动光标（改错字不用重新打） |

`TAB / ^C / ^D / ⏎` 仍藏在**输入框长按**弹出的特殊键菜单里，平时不占屏幕。

| 命令 | 行为 |
|---|---|
| `ls [path]` | 列目录；应用根目录下会多一个 `storage/`，是已授权系统文件夹的投影；进了 `storage/x` 就列真实文件 |
| `cd [dir]` | 切目录；不带参数回应用目录；`cd storage/<授权名>[/sub]` 进入 SAF 目录（可再往下 cd） |
| `get storage` | 弹系统文件夹选择器（SAF `OPEN_DOCUMENT_TREE`），持久化授权 |
| `pv app-storage` | 用系统文件管理器打开应用目录（`/storage/emulated/0/Android/data/com.hvuv23544.aython/files`，自带 `DocumentsProvider`） |
| `exit` | 立刻退出命令行，把输入过的所有命令写进 `~/.history` |
| `rm [-f] [--app] <path>` | `-f` 不问直接删；`--app` 以应用根为基准；删 `/` 时**即使带 `-f` 也二次确认**，确认后清空应用目录但保留 `python/` |
| `python [script.py] [args]` | 跑脚本；`-m mod`、`-c "code"`、`-V` 都支持；直接给 `storage/…/x.py` 也能跑（先镜像所在目录） |
| `pip <…>` | 等价 `python -m pip`，走 HTTPS（OpenSSL 已静态链进来） |
| `import file` | 弹系统文件选择器（Java 侧 `ACTION_OPEN_DOCUMENT`），选中的脚本复制进应用目录，随后 `python xxx.py` 即可运行 |
| `unzip / zip / tar / file` | 纯 Java 实现（zip-slip 防护、ustar、魔数识别） |
| `bash [-c cmd \| script.sh]` | 内置解释器：`;`、`&&`、`\|\|`、`>`/`>>`、`$VAR`、`cd/pwd/echo/export/exit/true/false` |
| `ffmpeg …` | 有 ffmpeg 二进制就原样执行（输出实时回流），没有则降级为 `-c copy` 转封装 + probe |
| `ffplay <audio>` | `ffmpeg -i in -f s16le -` → **JNI 泵** → `AudioTrack` 出声 |
| `soft wrap -on \| -off` | 终端输出自动换行开关；`-off` 后长行不再折行，改为左右滑动查看（不带参数打印当前状态） |
| `help` / `clear` | 命令表 / 清屏 |

`bash` 是**进程内实现的解释器子集**，不是 GNU bash 二进制——理由见第 6 节第 1 条。
真 GNU bash 需要 pty + fork/exec 模型，属于另一套架构（可另做 `scripts/build-bash.sh`）。

---

## 5. ffmpeg / ffplay 与 AudioTrack

- `scripts/fetch-ffmpeg.sh` 先把对应 ABI 的静态 ffmpeg 下下来，校验 ELF 机器字符合格后
  装成 `lib/<abi>/libffmpeg.so`（名字带 `lib…so` 才能被解到 `nativeLibraryDir` 并 exec）。

  > 实测：公共渠道的"按 ABI 预编译 ffmpeg CLI"现在基本都 404（2025 年后一批仓库归档），
  > 所以这一步经常落空 —— 脚本会**自动退回 `ffmpeg 6.1.1` 源码交叉编译**（每 ABI 5–15 分钟）。
  > 想用现成二进制就指一个地址：`FFMPEG_URL=<直链>`，
  > 或分开给 `FFMPEG_URL_ARM64 / FFMPEG_URL_V7A / FFMPEG_URL_ARMEABI`。
- `ffmpeg`：二进制在就 `ProcessBuilder` 原样跑，stdout 逐行回流终端，`Ctrl-C` 走 `proc.destroy()`。
- `ffplay`：`ffmpeg -i <file> -f s16le -ar 44100 -ac 2 -`，Java 建 `AudioTrack`（STREAM 模式），
  把 ffmpeg 的 stdout 连同 AudioTrack **一起交给 native**：`PyBridge.nativeAudioPump()` 开线程，
  用 JNI 两端循环 —— `InputStream.read(byte[])` 取 PCM、`AudioTrack.write(byte[],int,int)` 送硬件。
  `write` 阻塞，天然控速，不需要额外节流。
- 二进制缺席时 `ffplay` 退到 `MediaPlayer`（音频照样落到 AudioTrack），`ffmpeg` 退到系统
  `MediaExtractor/MediaMuxer` 只做不改码流的转封装，并明确报"这个构建不支持 X"。

---

## 6. tkinter 兼容层

Android 没有 X11，标准 Tk 起不来，所以 `assets/py/app/tkinter/` 是一份纯 Python 重写：

- **布局在 Python 算**：`pack` / `grid` / `place` 折成绝对像素；
- **渲染在 SurfaceView 上画**：`_aython.tk_push(json)` 把节点树推给 `TkHost`，
  它在 `SurfaceView` 的 `Canvas` 上整窗绘制——遮罩、圆角窗体、标题栏、关闭按钮、
  按钮、输入框（含闪烁光标）、勾选框、列表（选中高亮）、画布图元（矩形/椭圆/线/多边形/文字）。
  不创建任何系统控件，所以主题、字号、圆角全部可控；
- **键盘**：IME 只能挂在真控件上，所以藏了一个 1×1 的透明 `EditText` 收字，
  文本变化回灌到聚焦的输入框节点并回抛 `value` 事件；点空白/别的控件自动收起键盘；
- **事件回流**：按钮/勾选/列表选中由 Java 回抛 JSON，`mainloop()` 里 `_aython.tk_wait(ms)`
  阻塞取事件（等待时释放 GIL）再派发回调。

已实现：`Tk / Toplevel / Frame / Label / Button / Entry / Text / Checkbutton / Canvas / Listbox`、
`StringVar/IntVar/DoubleVar/BooleanVar`、`after / update / update_idletasks / mainloop /
destroy / geometry / title`、`messagebox.*`、`filedialog.*`、`ttk` 常用部分；
Canvas 支持 `create_rectangle / create_oval / create_line / create_polygon / create_text`。

明确不支持：`Notebook`、`Treeview`、`Menu`、图片、ttk 主题、Canvas 上的 `bind`、同时多个 Tk 窗口。

---

## 7. coder —— 把 .py 打成独立 APK（全程在设备上）

`coder build hello.py` 会在 `~/build/hello.apk` 产出一个**自带解释器**的独立应用。
整个打包过程不碰 Gradle，也不依赖 aapt2 / d8 / apksigner（手机上根本没有），三件事全部自己实现：

| 需要的东西 | 常规做法 | Aython 的做法 |
|---|---|---|
| 二进制 `AndroidManifest.xml` | aapt2 link | `Axml.java` 手写 chunk（字符串池 + 资源映射 + 元素树） |
| `classes.dex` | javac + d8 | 直接搬 Aython 自己那份 `assets/coder/classes.dex` |
| 签名 | apksigner（v1+v2+v3） | `V1Signer.java` 手写 JAR 签名 + PKCS#7 DER，targetSdk 29 只认 v1 就够 |
| 对齐 | zipalign | `ZipWriter.java` 写 local header 时按 4 字节补齐 extra |

**生成的 APK 里有什么**：`lib/<abi>/{libarmv8a|libarmv7a|libarmeabi.so, libaython.so, libffmpeg.so}`、
`classes.dex`、`assets/py/**`（stdlib + boot + tkinter + pip）、`assets/coder/main.py`（你的脚本）。
因为复用的是同一套 Java 层和同一份解释器，所以**新应用里 tkinter、pip、ffmpeg/ffplay 全都在**。

启动流程：`MainActivity` 发现 `assets/coder/main.py` 就进「单脚本模式」——铺运行时、把脚本落到应用目录、直接跑，
不进终端交互循环；脚本结束（或 tkinter 窗口关闭）后应用退出。

```bash
coder info                          # 看预置 ABI / 签名 / 模板
coder build hello.py                # → ~/build/hello.apk（三 ABI，缺省签名）
coder build --abi arm64-v8a hello.py            # 只带一个 ABI，体积减 2/3
coder build --pkg com.me.hello --name "Hello" hello.py
coder build --sign ~/my.p12 --alias me --pass secret hello.py
coder build --no-ffmpeg hello.py    # 不塞 ffmpeg（省 40MB）
```

- 缺省包名 `com.hvuv23544.aython.app.<脚本名>`，非法字符转下划线；
- 缺省签名 `~/general.p12`（首次启动由 assets 铺开），别名 `aython-general`、密码 `1234`；
- **换包名不用重编任何 C**：JNI 符号绑的是桥接类 `com.hvuv23544.aython.AythonBridge`，
  这个类名在所有生成的应用里都固定，包名只影响 `AndroidManifest` 的 `package`；
- 宿主侧真要重编原生层，`scripts/ndk.sh` 会先试腾讯镜像、再兜底 `dl.google.com` 拉 NDK。

---

## 8. 设计取舍

| 决定 | 原因 |
|---|---|
| 三 ABI 固定库名 `libarmv7a/armv8a/armeabi.so` | `lib/<abi>` 是唯一允许 exec/dlopen 的目录；名字带 ABI 便于排查 |
| 双 NDK | armeabi(ARMv5) 在 r17 之后被删，只能 r16；其余用最新 |
| 扩展模块全静态 | 绕开 Android 10+ 的 dlopen 限制，也绕开 APK `lib/` 只收 `lib*.so` 的命名问题 |
| 解释器线程独占 GIL | Java 侧只往队列塞"作业"，由解释器线程执行，天然无并发问题 |
| zip/tar/file 用 Java 实现 | 不为三个 ABI 各带一份 busybox，ABI 矩阵小 |
| 默认不签名 | 按需求只出未签名包；`--sign` 才生成装机包（优先 `keys/general.p12`） |
| coder 生成的应用 targetSdk 29 | Android 11+ 只对 targetSdk ≥ 30 强制 v2 签名，手写 v1 就够装机 |

---

## 9. 已知限制

1. **`bash` 是解释器子集**，不支持函数/子 shell/重定向到 fd 号/管道（`CmdBash` 里没实现的一律报错）。
2. **没有 stdin**：`input()` 抛 `RuntimeError`，交互请用 tkinter 或脚本参数。
3. `pip` 需要网络，且只装纯 Python 包（无编译器、无 `_ctypes`）。
4. `tar` 不支持符号链接/硬链接；`zip` 不支持加密与分卷。
5. 单 ABI 构建时请确认设备 ABI 匹配，否则 `System.loadLibrary` 会依次尝试三个名字后失败。
6. `ffmpeg` 预编译源是社区维护的地址，失效时脚本会自动转源码编译（慢，但能出）。
7. `coder` 生成的应用只有 v1 签名（目标 SDK 29），Play 商店不收，侧载没问题；缺省密钥是 1024 位，
   要长期用请 `--sign` 换自己的 2048 位 p12。
8. tkinter 的 SurfaceView 是**单窗口**渲染：同时开多个 Tk 会互相覆盖（python 侧也只维护一个 root）。
9. 彩色只在输出区生效；输入行本身不做语法高亮。位图风字体在小字号下略糊，可换 `Fonts.java` 里的 asset。
10. `coder` 只做「一个入口脚本 + `--add` 追加的平铺文件」，不做整个目录树的相对 import 重排；
   依赖多的项目请打成 zip 再用 `unzip` 放进去。

---

## 10. 目录结构

```
Aython/
├── build.sh                  # 一键构建（未签名 / --sign / --skip-python / --skip-ffmpeg）
├── scripts/
│   ├── jdk.sh                # 没有 javac 时抓 Temurin 17
│   ├── sdk.sh                # build-tools + 完整 android.jar 自举
│   ├── ndk.sh                # 两套 NDK + armeabi clang 包装（lib 名映射也在这）
│   ├── build-python.sh       # zlib/OpenSSL/CPython 交叉编译，产物 lib<abi>.so
│   └── fetch-ffmpeg.sh       # 预编译 ffmpeg → libffmpeg.so（含源码兜底）
├── app/
│   ├── AndroidManifest.xml
│   ├── res/values/strings.xml
│   └── src/com/hvuv23544/aython/  # MainActivity / Shell / Cmd* / AythonBridge / TkHost(SurfaceView)
│                                  # Ansi / Fonts / Res / Axml / V1Signer / ZipWriter / CmdCoder …
├── jni/aython.c              # 解释器线程 + _aython 内置模块 + 音频泵
├── keys/general.p12          # 通用签名（coder 缺省用）
├── assets/fonts/terrarum.otf  # 全局字体
├── app/res/mipmap-*/          # 五档图标（+ v26 自适应）
├── assets/py/
│   ├── app/{boot.py, tkinter/}
│   └── samples/{hello.py, tkdemo.py}
└── .build/                   # 下载物与中间产物（可删）
```

---

## 重要提示
1. 禁止使用general.p12发布项目正式产物，此密钥为testkey，安全性只有RSA 1024。
2. 本项目为AI制作
3. general.p12密码为1234，别名:aython-general