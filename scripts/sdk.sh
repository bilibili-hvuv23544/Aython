#!/usr/bin/env bash
# ---------------------------------------------------------------------------
# sdk.sh —— 无 Gradle 构建所需的 Android SDK 组件自举
#
# 只做三件事：
#   1. 找到（或下载）一套 build-tools：aapt2 / d8 / zipalign / apksigner
#   2. 找到（或下载）一个"完整"的 android.jar（必须内嵌 resources.arsc，
#      否则 aapt2 link 会报 failed to load include path / 找不到属性）
#   3. 给出 JAVAC / D8 等变量供 package.sh 使用
#
# 下载顺序：腾讯镜像优先，Google 官方兜底。
# ---------------------------------------------------------------------------
set -uo pipefail

SDK_URLS=(
  "https://mirrors.cloud.tencent.com/AndroidSDK"
  "https://dl.google.com/android/repository"
)

BT_VER="${BT_VER:-34.0.0}"
BT_ZIP_NAME="build-tools_r34-linux.zip"
# API 34 的完整平台包在官方仓库里以 platform-34-extNN_rXX.zip 形式发布，
# 老版本号前缀也一并作为候选，谁先 200 就用谁。
PLATFORM_CANDIDATES=(
  "platform-34-ext12_r01.zip"
  "platform-34-ext11_r01.zip"
  "platform-34-ext10_r01.zip"
  "platform-34_r03.zip"
  "platform-33_r02.zip"
)

log() { printf "\033[36m[sdk]\033[0m %s\n" "$*"; }
die() { printf "\033[31m[sdk] %s\033[0m\n" "$*" >&2; exit 1; }

# 定位 SDK 根目录：$ANDROID_SDK_ROOT > $ANDROID_HOME > 项目内 .build/sdk
sdk_root() {
  if [ -n "${ANDROID_SDK_ROOT:-}" ] && [ -d "$ANDROID_SDK_ROOT" ]; then
    echo "$ANDROID_SDK_ROOT"; return
  fi
  if [ -n "${ANDROID_HOME:-}" ] && [ -d "$ANDROID_HOME" ]; then
    echo "$ANDROID_HOME"; return
  fi
  echo "$ROOT/.build/sdk"
}

download() { # download <相对路径> <输出文件>
  local rel="$1" out="$2" base
  mkdir -p "$(dirname "$out")"
  for base in "${SDK_URLS[@]}"; do
    log "尝试 $base/$rel"
    if curl -fSL --retry 2 --connect-timeout 20 -o "$out.part" "$base/$rel"; then
      mv "$out.part" "$out"
      log "下载成功：$(du -h "$out" | cut -f1)  $rel"
      return 0
    fi
    rm -f "$out.part"
  done
  return 1
}

ensure_build_tools() {
  local sdk="$1" bt="$1/build-tools/$BT_VER"

  # 已有可直接用的（任意版本都行，只要能跑）
  if [ -x "$bt/aapt2" ] && [ -x "$bt/d8" ]; then
    BUILD_TOOLS="$bt"; return
  fi
  if compgen -G "$sdk/build-tools/*/aapt2" >/dev/null 2>&1; then
    local found
    found="$(ls -d "$sdk"/build-tools/*/ 2>/dev/null | tail -1)"
    if [ -x "$found/aapt2" ] && [ -x "$found/d8" ]; then
      BUILD_TOOLS="${found%/}"; log "复用已有 build-tools：$BUILD_TOOLS"; return
    fi
  fi

  log "未找到可用的 build-tools，开始下载（约 60MB）"
  local zip="$ROOT/.build/dl/$BT_ZIP_NAME"
  [ -s "$zip" ] || download "$BT_ZIP_NAME" "$zip" || die "build-tools 下载失败（镜像均不可用）"
  local tmp="$ROOT/.build/tmp-bt"
  rm -rf "$tmp"; mkdir -p "$tmp"
  unzip -qo "$zip" -d "$tmp" || die "build-tools 解压失败"
  # 压缩包内顶层目录名随版本变化，这里抓取实际目录
  local inner
  inner="$(find "$tmp" -maxdepth 2 -name aapt2 -printf '%h\n' | head -1)"
  [ -n "$inner" ] || die "build-tools 压缩包结构异常"
  mkdir -p "$sdk/build-tools"
  rm -rf "$bt"
  mv "$inner" "$bt"
  # 二进制可执行位
  chmod +x "$bt"/aapt2 "$bt"/d8 "$bt"/zipalign "$bt"/apksigner 2>/dev/null
  BUILD_TOOLS="$bt"
  log "build-tools 就绪：$BUILD_TOOLS"
}

# android.jar 的完整性判定：必须能找到 resources.arsc。
# 缺了这个文件，aapt2 link --I 时会报资源表相关错误。
jar_ok() {
  local jar="$1"
  [ -f "$jar" ] || return 1
  [ "$(stat -c%s "$jar" 2>/dev/null || echo 0)" -gt 5000000 ] || return 1
  unzip -l "$jar" 2>/dev/null | grep -qi 'resources\.arsc'
}

ensure_android_jar() {
  local sdk="$1"

  # ① SDK 里任意 platforms/*/android.jar
  local cand=""
  while IFS= read -r j; do
    if jar_ok "$j"; then cand="$j"; break; fi
    log "跳过不完整的 android.jar（无 resources.arsc）：$j" >&2
  done < <(ls -1 "$sdk"/platforms/*/android.jar 2>/dev/null | sort -rV)

  # ② $SDK/android.jar
  if [ -z "$cand" ] && jar_ok "$sdk/android.jar"; then cand="$sdk/android.jar"; fi

  if [ -n "$cand" ]; then
    ANDROID_JAR="$cand"
    log "使用 android.jar：$ANDROID_JAR（$(du -h "$cand" | cut -f1)）"
    return
  fi

  # ③ 自动下载 platform-34（腾讯优先、Google 兜底，约 60MB）
  log "未找到完整 android.jar，自动准备 platform-34"
  local zip="" name
  for name in "${PLATFORM_CANDIDATES[@]}"; do
    local out="$ROOT/.build/dl/$name"
    if [ -s "$out" ]; then zip="$out"; break; fi
    if download "$name" "$out"; then zip="$out"; log "命中平台包：$name"; break; fi
  done
  [ -n "$zip" ] || die "platform 包全部下载失败"

  local tmp="$ROOT/.build/tmp-platform"
  rm -rf "$tmp"; mkdir -p "$tmp"
  unzip -qo "$zip" -d "$tmp" || die "platform 解压失败"
  local src
  src="$(find "$tmp" -maxdepth 3 -name android.jar -printf '%h\n' | head -1)"
  [ -n "$src" ] || die "platform 包内没有 android.jar"

  mkdir -p "$sdk/platforms"
  local dst="$sdk/platforms/android-34"
  rm -rf "$dst"; mv "$src" "$dst"
  ANDROID_JAR="$dst/android.jar"
  jar_ok "$ANDROID_JAR" || die "下载到的 android.jar 依旧不完整"
  log "platform-34 就绪：$ANDROID_JAR"
}

check_jdk() {
  command -v javac >/dev/null || die "未找到 javac，请先装 JDK 17+"
  local v
  v="$(javac -version 2>&1 | awk '{print $2}')"
  log "JDK：$v"
}

sdk_prepare() {
  check_jdk
  SDK="$(sdk_root)"
  mkdir -p "$SDK"
  log "SDK 根目录：$SDK"
  ensure_build_tools "$SDK"
  ensure_android_jar "$SDK"
  AAPT2="$BUILD_TOOLS/aapt2"
  D8="$BUILD_TOOLS/d8"
  ZIPALIGN="$BUILD_TOOLS/zipalign"
  APKSIGNER="$BUILD_TOOLS/apksigner"
  for t in "$AAPT2" "$D8" "$ZIPALIGN" "$APKSIGNER"; do
    [ -x "$t" ] || die "缺少可执行文件：$t"
  done
  export SDK BUILD_TOOLS ANDROID_JAR AAPT2 D8 ZIPALIGN APKSIGNER
}
