#!/usr/bin/env bash
# ---------------------------------------------------------------------------
# build.sh —— 一条命令出 APK。全程不碰 Gradle。
#
# 流程：
#   1. 自举 SDK（aapt2 / d8 / zipalign / apksigner + 完整 android.jar）
#   2. 交叉编译 CPython → app/lib/<abi>/libarmv7a.so|libarmv8a.so|libarmeabi.so
#      最新 NDK 编 arm64-v8a / armeabi-v7a，NDK r16b 编 armeabi（ARMv5）
#   3. 抓预编译 ffmpeg，装成 lib/<abi>/libffmpeg.so（失败不阻断，命令会降级）
#   4. 交叉编译 JNI 胶水 libaython.so
#   5. aapt2 compile/link 资源（-A assets 一并打进去）
#   6. javac → d8 → 组装 → zipalign
#   7. 默认出未签名 APK；加 --sign 用 debug keystore 签一份
#
# 用法：
#   ./build.sh                      # 全流程，未签名产物
#   ./build.sh --sign               # 顺便生成可 adb install 的签名包
#   ./build.sh --skip-python        # 复用已有解释器 .so
#   ./build.sh --skip-jni           # 复用已有 libaython.so（只改了 Java 时）
#   ABIS="arm64-v8a" ./build.sh     # 只出指定 ABI
#   ./build.sh --no-coder-lib       # 不带 coder 的预置库（APK 小 ~87MB，coder 只能出本机 ABI）
# ---------------------------------------------------------------------------
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$ROOT"

SKIP_PYTHON=0
DO_SIGN=0
SKIP_FFMPEG=0
SKIP_JNI=0
CODER_LIB=1
for arg in "$@"; do
  case "$arg" in
    --skip-python) SKIP_PYTHON=1 ;;
    --no-coder-lib) CODER_LIB=0 ;;
    --sign) DO_SIGN=1 ;;
    --skip-ffmpeg) SKIP_FFMPEG=1 ;;
    --skip-jni) SKIP_JNI=1 ;;
    -h|--help) sed -n '2,26p' "$0"; exit 0 ;;
    *) echo "未知参数：$arg" >&2; exit 1 ;;
  esac
done

APPID="com.hvuv23544.aython"
API="${API:-24}"
# targetSdk 固定 29：只有 ≤29 才能用 requestLegacyExternalStorage，
# get storage --pm 才能一个权限弹窗就拿到 /storage/emulated/0 的整盘读写。
# （Android 11+ 仍然尊重 target≤29 的 legacy 存储；30+ 会退化成只能读媒体文件）
TARGET_SDK="${TARGET_SDK:-29}"
PYFULL="${PYFULL:-3.11.9}"          # 与 scripts/build-python.sh 保持一致
PYMM="${PYFULL%.*}"
ABIS=(${ABIS:-arm64-v8a armeabi-v7a armeabi})
OUT="$ROOT/.build/out"
GEN="$ROOT/.build/gen"
CLS="$ROOT/.build/classes"
DEX="$ROOT/.build/dex"

export ROOT
source "$ROOT/scripts/ndk.sh"

log() { printf "\033[32m[build]\033[0m %s\n" "$*"; }
warn() { printf "\033[33m[build]\033[0m %s\n" "$*" >&2; }
die() { printf "\033[31m[build] %s\033[0m\n" "$*" >&2; exit 1; }

# JDK：优先项目内自带；没有就自己抓一个（Temurin 17）
if [ ! -x "$ROOT/.build/jdk/bin/javac" ] && ! command -v javac >/dev/null; then
  log "没有 javac，准备下载 JDK 17 …"
  bash "$ROOT/scripts/jdk.sh" || die "JDK 准备失败"
fi
if [ -x "$ROOT/.build/jdk/bin/javac" ]; then
  export JAVA_HOME="$ROOT/.build/jdk"
  export PATH="$JAVA_HOME/bin:$PATH"
fi
command -v javac >/dev/null || die "没有 javac"

mkdir -p "$OUT" "$GEN" "$CLS" "$DEX" "$ROOT/app/lib"

# --- 1. SDK ---------------------------------------------------------------
source "$ROOT/scripts/sdk.sh"
sdk_prepare

# --- 2. Python 运行时 ------------------------------------------------------
have_python() {
  local abi
  for abi in "${ABIS[@]}"; do
    [ -f "$ROOT/app/lib/$abi/lib$(ndk_libname "$abi").so" ] || return 1
  done
  [ -f "$ROOT/assets/py/stdlib.zip" ]
}

if [ "$SKIP_PYTHON" = "1" ]; then
  have_python || die "--skip-python 但缺少解释器 .so 或 stdlib.zip"
elif ! have_python; then
  log "交叉编译 CPython（首次很慢，三 ABI 加起来约 1–2 小时）"
  ABIS="${ABIS[*]}" bash "$ROOT/scripts/build-python.sh"
else
  log "复用已有 CPython 产物"
fi

# --- 3. ffmpeg（预编译二进制，装成 libffmpeg.so）---------------------------
if [ "$SKIP_FFMPEG" = "1" ]; then
  log "跳过 ffmpeg"
else
  ABIS="${ABIS[*]}" bash "$ROOT/scripts/fetch-ffmpeg.sh" || \
    warn "ffmpeg 未就位：ffmpeg/ffplay 会退回系统解码器（仅转封装），详见上方日志"
fi

# --- 4. JNI ---------------------------------------------------------------
build_native() {
  local abi="$1" libname src
  libname="$(ndk_libname "$abi")"
  # JNI 胶水只有 C 层改过才需要重编；源码树被清理后没有 pyconfig.h 也能这样复用
  if [ "$SKIP_JNI" = "1" ] && [ -f "$ROOT/app/lib/$abi/libaython.so" ]; then
    log "复用已有 JNI [$abi]"
    return 0
  fi
  ndk_env "$abi" || die "NDK 环境准备失败：$abi"

  # 头文件取自源码树；三个 ABI 共用一份 Include，configure 之后才有 pyconfig.h
  src="$ROOT/.build/src/Python-$PYFULL-$abi"
  if [ ! -f "$src/pyconfig.h" ] && [ ! -f "$src/Include/pyconfig.h" ]; then
    src="$ROOT/.build/src/Python-$PYFULL"
  fi
  [ -f "$src/pyconfig.h" ] || [ -f "$src/Include/pyconfig.h" ] || \
    die "缺少 $abi 的 pyconfig.h（先跑一次 scripts/build-python.sh）"

  log "编译 JNI [$abi] → lib$libname.so + libaython.so"
  "$CC" -shared -fPIC -O2 -Wall -Wno-unused-parameter \
    -o "$ROOT/app/lib/$abi/libaython.so" \
    "$ROOT/jni/aython.c" \
    -I"$src/Include" -I"$src" \
    -L"$ROOT/app/lib/$abi" -l"$libname" -llog -landroid \
    -Wl,-rpath,'$ORIGIN' -Wl,--build-id=sha1
  "$STRIP" --strip-unneeded "$ROOT/app/lib/$abi/libaython.so" 2>/dev/null || true
}

for abi in "${ABIS[@]}"; do build_native "$abi"; done

# --- 5. 资源 --------------------------------------------------------------
log "aapt2 编译资源"
rm -rf "$GEN" "$CLS" "$DEX"
mkdir -p "$GEN" "$CLS" "$DEX"
"$AAPT2" compile --dir "$ROOT/app/res" -o "$OUT/res.zip"
"$AAPT2" link \
  -o "$OUT/base.apk" \
  -I "$ANDROID_JAR" \
  --manifest "$ROOT/app/AndroidManifest.xml" \
  -A "$ROOT/assets" \
  --java "$GEN" \
  --min-sdk-version "$API" \
  --target-sdk-version "$TARGET_SDK" \
  --version-code 1 --version-name "1.0" \
  "$OUT/res.zip"

# --- 6. Java → dex --------------------------------------------------------
log "javac"
find "$ROOT/app/src" "$GEN" -name '*.java' > "$OUT/sources.txt"
javac -nowarn -source 8 -target 8 \
  -classpath "$ANDROID_JAR" \
  -encoding UTF-8 \
  -d "$CLS" \
  @"$OUT/sources.txt"

log "d8"
find "$CLS" -name '*.class' > "$OUT/classes.txt"
"$D8" --min-api "$API" --lib "$ANDROID_JAR" --output "$DEX" @"$OUT/classes.txt"

[ -f "$DEX/classes.dex" ] || die "d8 没有产出 classes.dex"

# --- 7. 组装 --------------------------------------------------------------
log "组装 APK"
"${HOSTPY_FOR_BUILD:-python3}" - "$ROOT" "$OUT" "$CODER_LIB" "${ABIS[@]}" <<'PYEOF'
import os, shutil, sys, zipfile
root, out, coder_lib, abis = sys.argv[1], sys.argv[2], sys.argv[3], sys.argv[4:]
base = os.path.join(out, "base.apk")
merged = os.path.join(out, "merged.apk")
shutil.copyfile(base, merged)
n = 0
m = 0
with zipfile.ZipFile(merged, "a", zipfile.ZIP_DEFLATED) as z:
    z.write(os.path.join(root, ".build", "dex", "classes.dex"), "classes.dex")
    for abi in abis:
        d = os.path.join(root, "app", "lib", abi)
        if not os.path.isdir(d):
            continue
        for f in sorted(os.listdir(d)):
            if f.endswith(".so"):
                # .so 用 store 更省 mmap 麻烦，也让 zipalign -p 有用
                z.write(os.path.join(d, f), "lib/%s/%s" % (abi, f),
                        compress_type=zipfile.ZIP_STORED)
                n += 1
    # coder 在设备上凭空造 APK 需要的几样东西（也放 store，省解压时间）
    z.write(os.path.join(root, ".build", "dex", "classes.dex"),
            "assets/coder/classes.dex", compress_type=zipfile.ZIP_STORED)
    p12 = os.path.join(root, "keys", "general.p12")
    if os.path.exists(p12):
        z.write(p12, "assets/coder/general.p12")
    else:
        print("  警告：没有 keys/general.p12，coder 只能用 --sign")
    # coder 生成的应用也要有资源骨架：resources.arsc + res/**（图标、界面文案都在里面）
    src = zipfile.ZipFile(base)
    k = 0
    for info in src.infolist():
        nm = info.filename
        if nm.endswith("/"):
            continue
        if nm == "resources.arsc" or nm.startswith("res/"):
            z.writestr("assets/coder/base/" + nm, src.read(nm),
                       compress_type=zipfile.ZIP_STORED if nm == "resources.arsc"
                       else zipfile.ZIP_DEFLATED)
            k += 1
    print("  coder 资源骨架：%d 个文件" % k)
    if coder_lib == "1":
        for abi in abis:
            d = os.path.join(root, "app", "lib", abi)
            if not os.path.isdir(d):
                continue
            for f in sorted(os.listdir(d)):
                if f.endswith(".so"):
                    z.write(os.path.join(d, f), "assets/coder-lib/%s/%s" % (abi, f),
                            compress_type=zipfile.ZIP_STORED)
                    m += 1
        print("  coder-lib：%d 个 .so" % m)
print("  已并入 classes.dex 与 %d 个 .so" % n)
PYEOF

log "zipalign"
"$ZIPALIGN" -f -p 4 "$OUT/merged.apk" "$OUT/aligned.apk" >/dev/null

# --- 8. 输出 --------------------------------------------------------------
UNSIGNED="$ROOT/Aython-unsigned.apk"
cp "$OUT/aligned.apk" "$UNSIGNED"
log "未签名产物 → $UNSIGNED（$(du -h "$UNSIGNED" | cut -f1)）"

if [ "$DO_SIGN" = "1" ]; then
  # 优先用工程自带的通用签名（也是 coder 的缺省签名），没有才退回调试签名
  if [ -f "$ROOT/keys/general.p12" ]; then
    log "apksigner（keys/general.p12）"
    "$APKSIGNER" sign --ks "$ROOT/keys/general.p12" --ks-type PKCS12 \
      --ks-pass pass:1234 --ks-key-alias aython-general --key-pass pass:1234 \
      --min-sdk-version "$API" \
      --max-sdk-version "$TARGET_SDK" \
      --out "$ROOT/Aython.apk" "$OUT/aligned.apk"
    "$APKSIGNER" verify "$ROOT/Aython.apk" >/dev/null || die "签名校验失败"
    log "签名产物 → $ROOT/Aython.apk（$(du -h "$ROOT/Aython.apk" | cut -f1)）"
    log "安装：adb install -r Aython.apk"
    exit 0
  fi
  KS="$ROOT/.build/debug.keystore"
  if [ ! -f "$KS" ]; then
    log "生成调试签名"
    keytool -genkeypair -v -keystore "$KS" -storepass android -keypass android \
      -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 \
      -dname "CN=Android Debug,O=Android,C=US" >/dev/null 2>&1
  fi
  log "apksigner"
  "$APKSIGNER" sign --ks "$KS" --ks-pass pass:android --key-pass pass:android \
    --min-sdk-version "$API" \
    --out "$ROOT/Aython.apk" "$OUT/aligned.apk"
  "$APKSIGNER" verify "$ROOT/Aython.apk" >/dev/null || die "签名校验失败"
  log "签名产物 → $ROOT/Aython.apk（$(du -h "$ROOT/Aython.apk" | cut -f1)）"
  log "安装：adb install -r Aython.apk"
else
  log "按要求只出未签名包；要可直接安装的包请加 --sign"
fi
