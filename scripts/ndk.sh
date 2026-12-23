#!/usr/bin/env bash
# ---------------------------------------------------------------------------
# ndk.sh —— 两套 NDK 的管理
#
#   arm64-v8a / armeabi-v7a  →  最新 NDK（默认 r27c，本地已有更高版本就直接用）
#   armeabi（ARMv5）          →  NDK r16b（r17 起官方删掉了 armeabi）
#
# 只 source，不执行。对外三个函数：
#   ndk_prepare [abi…]   确保需要的 NDK 就位
#   ndk_cc <abi>         echo 该 ABI 的 clang
#   ndk_env <abi>        export CC/CXX/AR/RANLIB/STRIP/NM/READELF/PATH
#   ndk_libname <abi>    echo 产物库名（armv8a / armv7a / armeabi）
# ---------------------------------------------------------------------------
: "${ROOT:?请先设置 ROOT}"
BUILD="$ROOT/.build"
DL="$BUILD/dl"
API="${API:-24}"
API_LEGACY="${API_LEGACY:-21}"     # r16 最高只认到 21 的 sysroot 组合
LATEST_VER="${LATEST_VER:-r27c}"
LEGACY_VER="${LEGACY_VER:-r16b}"

mkdir -p "$DL" "$BUILD/ndk"

ndk_log() { printf "\033[35m[ndk]\033[0m %s\n" "$*" >&2; }   # 必须走 stderr：调用方用 $(...) 取路径

_fetch() { # _fetch <dest> <url…>
  local dest="$1"; shift
  [ -s "$dest" ] && return 0
  local u
  for u in "$@"; do
    ndk_log "下载 $u"
    if curl -fL --retry 3 --retry-delay 2 --connect-timeout 20 \
         -o "$dest.part" "$u" && [ -s "$dest.part" ]; then
      mv "$dest.part" "$dest"
      return 0
    fi
    rm -f "$dest.part"
  done
  return 1
}

ndk_libname() {
  case "$1" in
    arm64-v8a)   echo armv8a ;;
    armeabi-v7a) echo armv7a ;;
    armeabi)     echo armeabi ;;
    *) echo "未知 ABI: $1" >&2; return 1 ;;
  esac
}

ndk_host_triple() {
  case "$1" in
    arm64-v8a)   echo aarch64-linux-android ;;
    armeabi-v7a) echo armv7a-linux-androideabi ;;
    armeabi)     echo armv5te-linux-androideabi ;;
    x86_64)      echo x86_64-linux-android ;;
    *) echo "未知 ABI: $1" >&2; return 1 ;;
  esac
}

# ---------------------------------------------------------------------------
# 最新 NDK：优先复用本地已有（r23+ 都行），没有才下 r27c
# ---------------------------------------------------------------------------
ndk_latest() {
  local d best=""
  for d in "$BUILD"/ndk/android-ndk-r*; do
    [ -d "$d/toolchains/llvm/prebuilt/linux-x86_64" ] || continue
    case "$(basename "$d")" in
      android-ndk-r16b|android-ndk-r16) continue ;;
    esac
    if [ -z "$best" ] || [ "$(printf '%s\n%s\n' "$best" "$d" | sort -V | tail -1)" = "$d" ]; then
      best="$d"
    fi
  done
  if [ -n "$best" ]; then echo "$best"; return 0; fi

  local zip="$DL/android-ndk-$LATEST_VER-linux.zip"
  _fetch "$zip" \
    "https://mirrors.cloud.tencent.com/AndroidSDK/android-ndk-$LATEST_VER-linux.zip" \
    "https://dl.google.com/android/repository/android-ndk-$LATEST_VER-linux.zip" \
    || return 1
  ndk_log "解包 $LATEST_VER"
  unzip -q "$zip" -d "$BUILD/ndk.tmp" || return 1
  mkdir -p "$BUILD/ndk"
  local extracted
  extracted="$(find "$BUILD/ndk.tmp" -maxdepth 1 -name 'android-ndk-*' -type d | head -1)"
  mv "$extracted" "$BUILD/ndk/android-ndk-$LATEST_VER"
  rm -rf "$BUILD/ndk.tmp"
  echo "$BUILD/ndk/android-ndk-$LATEST_VER"
}

# ---------------------------------------------------------------------------
# 老 NDK：只给 armeabi 用
# ---------------------------------------------------------------------------
ndk_legacy() {
  local d="$BUILD/ndk/android-ndk-$LEGACY_VER"
  if [ -d "$d/toolchains/llvm/prebuilt/linux-x86_64" ]; then echo "$d"; return 0; fi
  local zip="$DL/android-ndk-$LEGACY_VER-linux-x86_64.zip"
  _fetch "$zip" \
    "https://mirrors.cloud.tencent.com/AndroidSDK/android-ndk-$LEGACY_VER-linux-x86_64.zip" \
    "https://dl.google.com/android/repository/android-ndk-$LEGACY_VER-linux-x86_64.zip" \
    || return 1
  ndk_log "解包 $LEGACY_VER"
  unzip -q "$zip" -d "$BUILD/ndk.tmp" || return 1
  mkdir -p "$BUILD/ndk"
  mv "$(find "$BUILD/ndk.tmp" -maxdepth 1 -name 'android-ndk-*' -type d | head -1)" "$d"
  rm -rf "$BUILD/ndk.tmp"
  echo "$d"
}

# r16b 的 prebuilt 二进制是 2018 年编的，硬依赖 libncurses.so.5/libtinfo.so.5；
# 现代发行版只有 .so.6，做一组 soname 兼容软链即可（ABI 兼容）
_legacy_shim() {
  local d="$BUILD/tc/lib5"
  mkdir -p "$d"
  [ -e "$d/libncurses.so.5" ] || \
    ln -sf "$(ls /lib/*/libncurses.so.6 /usr/lib/*/libncurses.so.6 2>/dev/null | head -1)" "$d/libncurses.so.5"
  [ -e "$d/libtinfo.so.5" ] || \
    ln -sf "$(ls /lib/*/libtinfo.so.6 /usr/lib/*/libtinfo.so.6 2>/dev/null | head -1)" "$d/libtinfo.so.5"
  echo "$d"
}

# armeabi 的 clang 包一层：r16b 的头文件在 $NDK/sysroot，crt/libc 在
# $NDK/platforms/android-<api>/arch-arm/usr/lib，libgcc 在 gcc-4.9 里，
# 链接器也只能用 r16 自带的 GNU ld —— 这几件事必须一次说清，写进 wrapper。
_armeabi_wrapper() {
  local ndk16="$1" tc w t4 pl glib shim
  tc="$ndk16/toolchains/llvm/prebuilt/linux-x86_64"
  t4="$ndk16/toolchains/arm-linux-androideabi-4.9/prebuilt/linux-x86_64"
  pl="$ndk16/platforms/android-${API_LEGACY}/arch-arm/usr/lib"
  glib="$(ls -d "$t4"/lib/gcc/arm-linux-androideabi/*/ 2>/dev/null | head -1)"
  glib="${glib%/}"
  shim="$(_legacy_shim)"
  w="$BUILD/tc/armeabi-clang"
  mkdir -p "$BUILD/tc"
  [ -d "$pl" ] || { echo "缺少 $pl" >&2; return 1; }
  cat > "$w" <<EOF
#!/usr/bin/env bash
# 由 scripts/ndk.sh 生成：NDK r16b 编 ARMv5（armeabi）
exec env LD_LIBRARY_PATH="$shim\${LD_LIBRARY_PATH:+:\$LD_LIBRARY_PATH}" \\
  "$tc/bin/clang" --target=armv5te-linux-androideabi${API_LEGACY} \\
  --sysroot="$ndk16/sysroot" \\
  -isystem "$ndk16/sysroot/usr/include/arm-linux-androideabi" \\
  -march=armv5te -mfloat-abi=softfp -mfpu=vfpv3-d16 \\
  -B"$pl" -L"$pl" -L"$glib" -L"$t4/arm-linux-androideabi/lib" \\
  -fuse-ld="$t4/bin/arm-linux-androideabi-ld" \\
  -Wno-unused-command-line-argument "\$@"
EOF
  chmod +x "$w"
  echo "$w"
}

# ---------------------------------------------------------------------------
ndk_prepare() {
  local abis=("$@") abi need_latest=0 need_legacy=0
  [ ${#abis[@]} -eq 0 ] && abis=(arm64-v8a armeabi-v7a)
  for abi in "${abis[@]}"; do
    case "$abi" in
      armeabi) need_legacy=1 ;;
      *) need_latest=1 ;;
    esac
  done
  if [ "$need_latest" = "1" ]; then
    local d; d="$(ndk_latest)" || { echo "最新 NDK 准备失败" >&2; return 1; }
    ndk_log "最新 NDK：$(basename "$d")"
  fi
  if [ "$need_legacy" = "1" ]; then
    local d; d="$(ndk_legacy)" || { echo "NDK r16 准备失败" >&2; return 1; }
    ndk_log "老 NDK：$(basename "$d")（armeabi 专用）"
    _armeabi_wrapper "$d" >/dev/null
  fi
}

ndk_cc() {
  case "$1" in
    armeabi)
      local l; l="$(ndk_legacy)" || return 1
      _armeabi_wrapper "$l"
      ;;
    *)
      local l tc t
      l="$(ndk_latest)" || return 1
      tc="$l/toolchains/llvm/prebuilt/linux-x86_64"
      t="$(ndk_host_triple "$1")" || return 1
      echo "$tc/bin/${t}${API}-clang"
      ;;
  esac
}

ndk_env() {
  local abi="$1" tc
  case "$abi" in
    armeabi)
      tc="$(ndk_legacy)/toolchains/llvm/prebuilt/linux-x86_64"
      export CC="$(ndk_cc armeabi)"
      export CXX="$CC"
      export CFLAGS_EXTRA="-march=armv5te -mfloat-abi=softfp -mfpu=vfpv3-d16"
      export LIBS_EXTRA="-latomic"
      export ANDROID_API="$API_LEGACY"
      export LD_LIBRARY_PATH="$(_legacy_shim)${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}"
      ;;
    *)
      tc="$(ndk_latest)/toolchains/llvm/prebuilt/linux-x86_64"
      export CC="$tc/bin/$(ndk_host_triple "$abi")${API}-clang"
      export CXX="$tc/bin/$(ndk_host_triple "$abi")${API}-clang++"
      export CFLAGS_EXTRA=""
      export LIBS_EXTRA=""
      export ANDROID_API="$API"
      ;;
  esac
  [ -d "$tc" ] || { echo "缺少 NDK toolchain: $tc" >&2; return 1; }
  export AR="$tc/bin/llvm-ar"
  export RANLIB="$tc/bin/llvm-ranlib"
  export STRIP="$tc/bin/llvm-strip"
  export NM="$tc/bin/llvm-nm"
  export READELF="$tc/bin/llvm-readelf"
  export PATH="$tc/bin:$PATH"
  # r16b 没带 llvm-ranlib，GNU binutils 才是齐的
  if [ "$abi" = "armeabi" ]; then
    local t4
    t4="$(ndk_legacy)/toolchains/arm-linux-androideabi-4.9/prebuilt/linux-x86_64/bin"
    [ -x "$RANLIB" ] || export RANLIB="$t4/arm-linux-androideabi-ranlib"
    [ -x "$AR" ] || export AR="$t4/arm-linux-androideabi-ar"
    [ -x "$STRIP" ] || export STRIP="$t4/arm-linux-androideabi-strip"
    [ -x "$NM" ] || export NM="$t4/arm-linux-androideabi-nm"
  fi
  export NDK_TC="$tc"
  # $NDK/toolchains/llvm/prebuilt/linux-x86_64 → 往上四级才是 NDK 根
  export ANDROID_NDK_ROOT="$(cd "$tc/../../../.." && pwd)"
  export ANDROID_NDK_HOME="$ANDROID_NDK_ROOT"
}
