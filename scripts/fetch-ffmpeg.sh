#!/usr/bin/env bash
# ---------------------------------------------------------------------------
# fetch-ffmpeg.sh —— 给三个 ABI 各弄一份 ffmpeg 可执行文件
#
# 产物：app/lib/<abi>/libffmpeg.so   （内容是 ELF 可执行文件，名字带 lib…so
#       只是为了让 PackageManager 把它解到 nativeLibraryDir —— Android 上唯一
#       允许 exec 的、应用能带的目录。运行时直接 exec 这个路径。）
#
# 策略（按需求：优先预编译二进制）：
#   1) 下载对应 ABI 的静态 ffmpeg，校验 ELF 机器字符合；
#      —— 注意：公共渠道的按 ABI 静态 ffmpeg CLI 现在基本都 404 了（2025 年后
#         一批仓库归档/删档），所以这一步经常落空，属预期；
#      你可以用 FFMPEG_URL=<直链> 自己指一个（同一地址服务三个 ABI 时用），
#      或者 FFMPEG_URL_ARM64 / _V7A / _ARMEABI 分别指定。
#   2) 落空就退回源码交叉编译 ffmpeg，慢（每 ABI 约 5–15 分钟）但一定能出。
#
# 用法：
#   scripts/fetch-ffmpeg.sh                 # 三个 ABI
#   ABIS="arm64-v8a" scripts/fetch-ffmpeg.sh
#   FFMPEG_FROM_SOURCE=1 scripts/fetch-ffmpeg.sh
# ---------------------------------------------------------------------------
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
export ROOT
source "$ROOT/scripts/ndk.sh"

DL="$BUILD/dl"; mkdir -p "$DL"
ABIS=(${ABIS:-arm64-v8a armeabi-v7a armeabi})
FFMPEG_VER="${FFMPEG_VER:-6.1.1}"
FROM_SOURCE="${FFMPEG_FROM_SOURCE:-0}"

log() { printf "\033[35m[ffmpeg]\033[0m %s\n" "$*"; }
warn() { printf "\033[33m[ffmpeg]\033[0m %s\n" "$*" >&2; }

# 社区维护的静态构建；按优先级试。列表过期就换 —— 换不了就走源码。
prebuilt_urls() {
  local abi="$1" tag
  case "$abi" in
    arm64-v8a)   tag="arm64-v8a" ;;
    armeabi-v7a) tag="armeabi-v7a" ;;
    armeabi)     tag="armeabi" ;;
  esac
  # 自己指定的优先
  case "$abi" in
    arm64-v8a)   if [ -n "${FFMPEG_URL_ARM64:-}" ]; then echo "$FFMPEG_URL_ARM64"; fi ;;
    armeabi-v7a) if [ -n "${FFMPEG_URL_V7A:-}" ]; then echo "$FFMPEG_URL_V7A"; fi ;;
    armeabi)     if [ -n "${FFMPEG_URL_ARMEABI:-}" ]; then echo "$FFMPEG_URL_ARMEABI"; fi ;;
  esac
  if [ -n "${FFMPEG_URL:-}" ]; then echo "$FFMPEG_URL"; fi
  cat <<EOF
https://github.com/Khang-NT/ffmpeg-binary-android/releases/download/v6.0/$tag/ffmpeg
https://github.com/nekocode/ffmpeg-android/raw/master/prebuilt/$tag/ffmpeg
EOF
}

elf_ok() { # elf_ok <file> <abi>
  local f="$1" abi="$2" machine
  [ -s "$f" ] || return 1
  head -c4 "$f" | od -An -tx1 | tr -d ' \n' | grep -q '^7f454c46' || return 1
  machine="$(readelf -h "$f" 2>/dev/null | awk -F: '/Machine/{print $2}')"
  case "$abi:$machine" in
    arm64-v8a:*AArch64*) return 0 ;;
    armeabi-v7a:*ARM*)   return 0 ;;
    armeabi:*ARM*)       return 0 ;;
    *) return 1 ;;
  esac
}

try_prebuilt() {
  local abi="$1" dest="$2" url
  while read -r url; do
    [ -n "$url" ] || continue
    log "试 $abi ← $url"
    if curl -fL --retry 2 --connect-timeout 15 -o "$dest.part" "$url" \
       && elf_ok "$dest.part" "$abi"; then
      mv "$dest.part" "$dest"; chmod 0755 "$dest"; return 0
    fi
    rm -f "$dest.part"
  done < <(prebuilt_urls "$abi")
  return 1
}

build_from_source() {
  local abi="$1" dest="$2" arch cpu src
  case "$abi" in
    arm64-v8a)   arch=aarch64; cpu=armv8-a ;;
    armeabi-v7a) arch=arm;     cpu=armv7-a ;;
    armeabi)     arch=arm;     cpu=armv5te ;;
  esac
  src="$BUILD/src/ffmpeg-$FFMPEG_VER"
  if [ ! -f "$src/configure" ]; then
    local tgz="$DL/ffmpeg-$FFMPEG_VER.tar.xz"
    if [ ! -s "$tgz" ]; then
      # ffmpeg.org 在国内经常几十 KB/s 卡死，GitHub 的 tag 归档更靠谱
      curl -fL --retry 3 --connect-timeout 20 -m 900 -o "$DL/ffmpeg-$FFMPEG_VER.tar.xz" \
        "https://ffmpeg.org/releases/ffmpeg-$FFMPEG_VER.tar.xz" 2>/dev/null || true
      if [ ! -s "$tgz" ] || [ "$(stat -c%s "$tgz")" -lt 3000000 ]; then
        rm -f "$tgz"
        local gh="$DL/FFmpeg-n$FFMPEG_VER.tar.gz"
        [ -s "$gh" ] || curl -fL --retry 3 --connect-timeout 20 -o "$gh" \
          "https://github.com/FFmpeg/FFmpeg/archive/refs/tags/n$FFMPEG_VER.tar.gz" || return 1
        tar -xzf "$gh" -C "$BUILD/src"
        mv "$BUILD/src/FFmpeg-n$FFMPEG_VER" "$src"
      fi
    fi
    [ -f "$src/configure" ] || tar -xJf "$tgz" -C "$BUILD/src" || return 1
  fi
  ndk_env "$abi"
  log "源码编译 ffmpeg [$abi]（$arch/$cpu）"
  # armeabi 走 r16：头文件在 $NDK/sysroot、crt 在 platforms/、汇编器只能用
  # gcc-4.9 里的 GNU as（r16 的 clang 集成汇编器不认 ffmpeg 的 .altmacro）
  local extra_cc="" as_arg="" sysroot_arg=""
  if [ -d "$NDK_TC/sysroot" ]; then
    sysroot_arg="--sysroot=$NDK_TC/sysroot"
  fi
  if [ "$abi" = "armeabi" ]; then
    local n16 gas was
    n16="$(ndk_legacy)"
    gas="$n16/toolchains/arm-linux-androideabi-4.9/prebuilt/linux-x86_64/bin/arm-linux-androideabi-as"
    # ffmpeg 会给 as 也塞一堆 CFLAGS（-D_ISOC99_SOURCE 之类），GNU as 不认，
    # 包一层把非汇编参数滤掉
    was="$BUILD/tc/armeabi-as"
    {
      echo '#!/usr/bin/env bash'
      echo "# 由 scripts/fetch-ffmpeg.sh 生成：只把 -c/-o/源文件传给 GNU as"
      echo 'args=(); keep=0'
      echo 'for a in "$@"; do'
      echo '  if [ "$keep" = 1 ]; then args+=("$a"); keep=0; continue; fi'
      echo '  case "$a" in'
      echo '    -c) args+=("$a") ;;'
      echo '    -o) args+=("$a"); keep=1 ;;'
      echo '    -*) ;;'
      echo '    *) args+=("$a") ;;'
      echo '  esac'
      echo 'done'
      echo "exec \"$gas\" -march=armv5te -mfloat-abi=softfp -mfpu=vfpv3-d16 \"\${args[@]}\""
    } > "$was"
    chmod +x "$was"
    as_arg="--as=$was"
  fi
  ( cd "$src"
    make distclean >/dev/null 2>&1 || true
    ./configure \
      --target-os=android --arch="$arch" --cpu="$cpu" --enable-cross-compile \
      --cc="$CC" --cxx="$CXX" --ar="$AR" --ranlib="$RANLIB" --strip="$STRIP" \
      $as_arg $sysroot_arg \
      --disable-shared --enable-static --enable-small --disable-debug \
      --disable-doc --disable-ffplay --disable-ffprobe --disable-avdevice \
      --disable-postproc --disable-network \
      --extra-cflags="-fPIC -O2 $CFLAGS_EXTRA" \
      --extra-ldflags="$LIBS_EXTRA" \
      --disable-vulkan --disable-v4l2-m2m \
      $([[ "$abi" == armeabi ]] && echo "--disable-asm --disable-inline-asm --disable-armv6 --disable-armv6t2 --disable-vfp --disable-neon") \
      > "$BUILD/configure-ffmpeg-$abi.log" 2>&1 || {
        tail -20 "$BUILD/configure-ffmpeg-$abi.log" >&2; return 1; }
    make -j"${JOBS:-$(nproc)}" ffmpeg > "$BUILD/make-ffmpeg-$abi.log" 2>&1 || {
      tail -20 "$BUILD/make-ffmpeg-$abi.log" >&2; return 1; }
  )
  [ -f "$src/ffmpeg" ] || return 1
  cp "$src/ffmpeg" "$dest"; chmod 0755 "$dest"
  "$STRIP" --strip-unneeded "$dest" 2>/dev/null || true
}

main() {
  ndk_prepare "${ABIS[@]}" >/dev/null
  local abi dest fail=0
  for abi in "${ABIS[@]}"; do
    dest="$ROOT/app/lib/$abi/libffmpeg.so"
    mkdir -p "$ROOT/app/lib/$abi"
    if elf_ok "$dest" "$abi"; then
      log "$abi 已有 ffmpeg（$(du -h "$dest" | cut -f1)）"
      continue
    fi
    if [ "$FROM_SOURCE" != "1" ] && try_prebuilt "$abi" "$dest"; then
      log "$abi 预编译 ffmpeg 就位（$(du -h "$dest" | cut -f1)）"
      continue
    fi
    if build_from_source "$abi" "$dest" && elf_ok "$dest" "$abi"; then
      log "$abi 源码 ffmpeg 就位（$(du -h "$dest" | cut -f1)）"
      continue
    fi
    warn "$abi 的 ffmpeg 没弄到"
    fail=1
  done
  [ "$fail" = "0" ] || exit 1
}

main "$@"
