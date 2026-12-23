#!/usr/bin/env bash
# ---------------------------------------------------------------------------
# build-python.sh —— 交叉编译 CPython（含 OpenSSL / zlib 静态依赖），一次喂三套 ABI
#
# 产物（文件名按需求固定，不带版本号）：
#   app/lib/arm64-v8a/libarmv8a.so     ← 最新 NDK（clang, armv8-a）
#   app/lib/armeabi-v7a/libarmv7a.so   ← 最新 NDK（clang, armv7-a）
#   app/lib/armeabi/libarmeabi.so      ← NDK r16b（clang --target=armv5te）
#   assets/py/stdlib.zip               ← 标准库（纯 Python 部分，三 ABI 共用）
#
# 为什么叫 libarmv8a 而不是 libpython3.xx：
#   APK 的 lib/<abi>/ 只会被系统解到 nativeLibraryDir，而那里是 Android 上
#   唯一「可执行、可 dlopen」的可写之外目录。用固定名字换 ABI 也能一眼看清。
#
# 关键取舍：所有 C 扩展模块静态链进解释器本体，不打 lib-dynload。
# 原因：Android 10+ 禁止从应用可写目录 dlopen；扩展模块散放进去会直接失败。
#
# 用法：
#   scripts/build-python.sh                        # 三个 ABI
#   ABIS="arm64-v8a" scripts/build-python.sh
#   PYFULL=3.11.9 ...                              # 换版本（默认见下）
# ---------------------------------------------------------------------------
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
source "$ROOT/scripts/ndk.sh"

DL="$BUILD/dl"
API="${API:-24}"
PYFULL="${PYFULL:-3.11.9}"
PYMM="${PYMM:-$(echo "$PYFULL" | cut -d. -f1,2)}"
JOBS="${JOBS:-$(nproc)}"
ABIS=(${ABIS:-arm64-v8a armeabi-v7a armeabi})
HOSTPY="${HOSTPY:-}"
mkdir -p "$DL" "$BUILD/src"

log() { printf "\033[36m[py]\033[0m %s\n" "$*"; }

# ---------------------------------------------------------------------------
# 宿主 python（--with-build-python 需要同小版本）
# ---------------------------------------------------------------------------
pick_hostpy() {
  if [ -n "$HOSTPY" ] && "$HOSTPY" -c 'import sys' 2>/dev/null; then
    local v; v="$("$HOSTPY" -c 'import sys;print("%d.%d"%sys.version_info[:2])')"
    [ "$v" = "$PYMM" ] && { echo "$HOSTPY"; return 0; }
  fi
  local c
  for c in "python$PYMM" python3 python; do
    command -v "$c" >/dev/null 2>&1 || continue
    local v; v="$("$c" -c 'import sys;print("%d.%d"%sys.version_info[:2])' 2>/dev/null || true)"
    [ "$v" = "$PYMM" ] && { command -v "$c"; return 0; }
  done
  echo "找不到 python$PYMM 作为 build-python；请装一个或 export HOSTPY=…" >&2
  return 1
}

# ---------------------------------------------------------------------------
# 源码包
# ---------------------------------------------------------------------------
download_deps() {
  local u
  if [ ! -s "$DL/Python-$PYFULL.tgz" ]; then
    for u in "https://mirrors.huaweicloud.com/python/$PYFULL/Python-$PYFULL.tgz" \
             "https://www.python.org/ftp/python/$PYFULL/Python-$PYFULL.tgz"; do
      log "下载 Python $PYFULL"
      curl -fL --retry 3 --connect-timeout 20 -o "$DL/Python-$PYFULL.tgz.part" "$u" && \
        mv "$DL/Python-$PYFULL.tgz.part" "$DL/Python-$PYFULL.tgz" && break
      rm -f "$DL/Python-$PYFULL.tgz.part"
    done
  fi
  [ -s "$DL/Python-$PYFULL.tgz" ] || { echo "Python 源码下载失败" >&2; return 1; }

  for u in "https://www.zlib.net/fossils/zlib-1.3.1.tar.gz" \
           "https://github.com/madler/zlib/releases/download/v1.3.1/zlib-1.3.1.tar.gz"; do
    [ -s "$DL/zlib-1.3.1.tar.gz" ] && break
    log "下载 zlib"
    curl -fL --retry 3 --connect-timeout 20 -o "$DL/zlib-1.3.1.tar.gz.part" "$u" && \
      mv "$DL/zlib-1.3.1.tar.gz.part" "$DL/zlib-1.3.1.tar.gz" || rm -f "$DL/zlib-1.3.1.tar.gz.part"
  done

  for u in "https://github.com/openssl/openssl/releases/download/openssl-3.0.15/openssl-3.0.15.tar.gz" \
           "https://mirrors.cloud.tencent.com/openssl/source/openssl-3.0.15.tar.gz" \
           "https://www.openssl.org/source/openssl-3.0.15.tar.gz"; do
    [ -s "$DL/openssl-3.0.15.tar.gz" ] && break
    log "下载 OpenSSL"
    curl -fL --retry 3 --connect-timeout 20 -o "$DL/openssl-3.0.15.tar.gz.part" "$u" && \
      mv "$DL/openssl-3.0.15.tar.gz.part" "$DL/openssl-3.0.15.tar.gz" || rm -f "$DL/openssl-3.0.15.tar.gz.part"
  done
  [ -s "$DL/zlib-1.3.1.tar.gz" ] || { echo "zlib 源码缺失" >&2; return 1; }
  [ -s "$DL/openssl-3.0.15.tar.gz" ] || { echo "OpenSSL 源码缺失" >&2; return 1; }
}

# ---------------------------------------------------------------------------
# 静态依赖
# ---------------------------------------------------------------------------
build_zlib() {
  local abi="$1" prefix="$2"
  local src="$BUILD/src/zlib-1.3.1"
  [ -f "$src/configure" ] || tar -xzf "$DL/zlib-1.3.1.tar.gz" -C "$BUILD/src"
  log "zlib [$abi]"
  ( cd "$src"
    make distclean >/dev/null 2>&1 || true
    CC="$CC $CFLAGS_EXTRA" CFLAGS="-fPIC -O2" AR="$AR" RANLIB="$RANLIB" \
      ./configure --static --prefix="$prefix" >/dev/null
    make -j"$JOBS" >/dev/null
    make install >/dev/null )
}

build_openssl() {
  local abi="$1" prefix="$2" target extra=""
  case "$abi" in
    arm64-v8a)   target="android-arm64" ;;
    armeabi-v7a) target="android-arm" ;;
    armeabi)     target="android-arm"; extra="no-asm -march=armv5te -mfloat-abi=softfp -mfpu=vfpv3-d16" ;;
  esac
  local src="$BUILD/src/openssl-3.0.15"
  [ -f "$src/Configure" ] || tar -xzf "$DL/openssl-3.0.15.tar.gz" -C "$BUILD/src"
  log "openssl [$abi] → $target $extra"
  ( cd "$src"
    make clean >/dev/null 2>&1 || true
    ./Configure "$target" -D__ANDROID_API__="$ANDROID_API" --prefix="$prefix" \
      no-shared no-tests no-engine -fPIC $extra \
      --with-ldflags="$LIBS_EXTRA" >/dev/null
    make -j"$JOBS" build_libs >/dev/null
    make install_sw >/dev/null )
}

# ---------------------------------------------------------------------------
# 静态进解释器的扩展模块清单
# ---------------------------------------------------------------------------
write_setup_local() {
  local src="$1" stdlib="$src/Modules/Setup.stdlib" skip
  skip=" _ctypes _uuid _lzma ossaudiodev grp syslog spwd nis resource _multiprocessing _decimal pyexpat _elementtree xxlimited xxlimited_35 _curses _dbm _gdbm readline _testcapi _testinternalcapi "
  {
    echo "*static*"
    grep -vE '^\s*#|^\s*$|^\*' "$stdlib" | while read -r line; do
      local name="${line%% *}"
      case "$skip" in *" $name "*) continue ;; esac
      echo "$line"
    done
  } > "$src/Modules/Setup.local"
  # 3.12 的 Setup.stdlib 里 _sha2 指向一个要单独编的 .a，换成源码直编
  sed -i 's#Modules/_hacl/libHacl_Hash_SHA2.a#_hacl/Hacl_Hash_SHA2.c#' "$src/Modules/Setup.local"
  # shellcheck disable=SC2046
  echo "  静态模块: $(( $(grep -c . "$src/Modules/Setup.local") - 1 )) 个"
}

prune_modules() {
  # configure 会把“它认为能编”的模块全塞进 MODULE_OBJS / SHAREDMODS，
  # 但 Android 上没有 lzma/libffi/libuuid/syslog/grp 这些库，只能摘掉。
  python3 - "$1/Makefile" <<'PYPRUNE'
import sys
path = sys.argv[1]
bad = {"_lzmamodule.o", "grpmodule.o", "syslogmodule.o", "resource.o",
       "ossaudiodev.o", "_uuidmodule.o"}
bad_names = {"_lzma", "grp", "syslog", "resource", "ossaudiodev", "_uuid",
             "_ctypes", "_multiprocessing", "_decimal", "pyexpat", "_elementtree"}
bad_dirs = ("Modules/_ctypes/", "Modules/_multiprocessing/", "Modules/_decimal/")
lines = open(path).read().split("\n")
out, inside = [], None
for line in lines:
    if line.startswith("MODULE_OBJS="):
        inside = "module_objs"; out.append(line); continue
    if inside == "module_objs":
        if line.strip() == "" or not line.startswith("\t"):
            inside = None
        else:
            tok = line.strip().rstrip("\\").strip()
            if tok in bad or tok.startswith(bad_dirs):
                continue
            out.append(line); continue
    if line.startswith("MODSHARED_NAMES="):
        names = [n for n in line.split("=", 1)[1].split() if n not in bad_names]
        out.append("MODSHARED_NAMES= " + " ".join(names)); continue
    if line.startswith("SHAREDMODS="):
        mods = [m for m in line.split("=", 1)[1].split()
                if m.split("$")[0].rstrip("/").split("/")[-1] not in bad_names]
        out.append("SHAREDMODS= " + " ".join(mods)); continue
    out.append(line)
open(path, "w").write("\n".join(out))
print("  已从 Makefile 摘掉 Android 上缺库的模块")
PYPRUNE
}

# ---------------------------------------------------------------------------
_configure() {
  local src="$1" host="$2" prefix="$3" libfile="$4" pass="$5"
  log "CPython configure（第 $pass 遍，$(basename "$src")）"
  ( cd "$src"
    [ "$pass" = "1" ] && { make distclean >/dev/null 2>&1 || true; }
    ./configure \
      --host="$host" --build=x86_64-pc-linux-gnu \
      --enable-shared --with-build-python="$HOSTPY" \
      --disable-ipv6 --without-ensurepip --disable-test-modules \
      --with-openssl="$prefix" \
      CC="$CC $CFLAGS_EXTRA" \
      CFLAGS="-fPIC -O2 -I$prefix/include $CFLAGS_EXTRA" \
      CPPFLAGS="-I$prefix/include" \
      LDFLAGS="-L$prefix/lib -Wl,-rpath-link,$prefix/lib -Wl,-soname,$libfile $LIBS_EXTRA" \
      LIBS="$LIBS_EXTRA" \
      ac_cv_buggy_getaddrinfo=no \
      ac_cv_file__dev_ptmx=yes \
      ac_cv_file__dev_ptc=no \
      > "$BUILD/configure-$pass.log" 2>&1 ) || {
        echo "configure 失败，见 .build/configure-$pass.log" >&2
        tail -30 "$BUILD/configure-$pass.log" >&2
        return 1; }
}

# ---------------------------------------------------------------------------
build_python() {
  local abi="$1" libname libfile prefix host triple
  libname="$(ndk_libname "$abi")"
  libfile="lib${libname}.so"
  prefix="$BUILD/prefix/$abi"
  mkdir -p "$prefix"

  ndk_env "$abi"
  case "$abi" in
    armeabi) host="arm-linux-androideabi" ;;
    *)       host="$(ndk_host_triple "$abi")" ;;
  esac

  # 每个 ABI 一棵独立源码树：pyconfig.h 是架构相关的，共用会互相覆盖，
  # 而且两棵树才能并行编。
  local src="$BUILD/src/Python-$PYFULL-$abi"
  if [ ! -f "$src/configure" ]; then
    tar -xzf "$DL/Python-$PYFULL.tgz" -C "$BUILD/src"
    mv "$BUILD/src/Python-$PYFULL" "$src"
  fi

  [ -f "$prefix/lib/libz.a" ] || build_zlib "$abi" "$prefix"
  [ -f "$prefix/lib/libssl.a" ] || build_openssl "$abi" "$prefix"

  # configure 跑两遍：第一遍生成 Modules/Setup.stdlib（模块清单模板就在这里），
  # 第二遍把写好的 Setup.local 一起算进 Makefile 与 config.c。
  _configure "$src" "$host" "$prefix" "$libfile" "1"
  write_setup_local "$src"
  _configure "$src" "$host" "$prefix" "$libfile" "2"

  prune_modules "$src"
  log "CPython [$abi] make -j$JOBS（慢，去喝杯水）"
  ( cd "$src" && make -j"$JOBS" > "$BUILD/make-$abi.log" 2>&1 ) || {
      echo "make 失败，见 .build/make-$abi.log" >&2
      grep -E "error:|Error [0-9]" "$BUILD/make-$abi.log" | tail -20 >&2
      return 1; }

  [ -f "$src/libpython$PYMM.so" ] || {
    echo "没有生成 libpython$PYMM.so" >&2; return 1; }
  mkdir -p "$ROOT/app/lib/$abi"
  cp "$src/libpython$PYMM.so" "$ROOT/app/lib/$abi/$libfile"
  "$STRIP" --strip-unneeded "$ROOT/app/lib/$abi/$libfile" 2>/dev/null || true
  # CPython 的 Makefile 自己写死 -soname libpythonX.Y.so.1.0，会盖掉 LDFLAGS 里的；
  # 这里直接改 ELF，保证 libaython.so 的 NEEDED 和 APK 里的文件名一致。
  "$HOSTPY" "$ROOT/scripts/fix_soname.py" "$ROOT/app/lib/$abi/$libfile" "$libfile" \
    || echo "  [!] soname 修正失败（运行时靠已加载库的 soname 兜底）" >&2
  log "产出 lib/$abi/$libfile（$(du -h "$ROOT/app/lib/$abi/$libfile" | cut -f1)）"
}

# ---------------------------------------------------------------------------
pack_stdlib() {
  log "打包标准库 → assets/py/stdlib.zip"
  mkdir -p "$ROOT/assets/py/app"
  "$HOSTPY" - "$ROOT" "$PYFULL" "$PYMM" <<'PYEOF'
import os, sys, zipfile
root, pyfull, pymm = sys.argv[1], sys.argv[2], sys.argv[3]
cands = [os.path.join(root, ".build", "src", "Python-%s-%s" % (pyfull, a), "Lib")
         for a in ("arm64-v8a", "armeabi-v7a", "armeabi")]
cands.append(os.path.join(root, ".build", "src", "Python-" + pyfull, "Lib"))
lib = next((c for c in cands if os.path.isdir(c)), cands[-1])
out = os.path.join(root, "assets", "py", "stdlib.zip")
skip = {"test", "idlelib", "turtledemo", "tkinter", "lib2to3", "ensurepip",
        "__pycache__", "site-packages", "dist-packages", "unittest",
        "test2", "tests"}
n = 0
with zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED, compresslevel=9) as z:
    for dirpath, dirnames, filenames in os.walk(lib):
        dirnames[:] = [d for d in dirnames if d not in skip]
        for f in filenames:
            if not (f.endswith(".py") or f.endswith(".pem") or f.endswith(".txt")):
                continue
            full = os.path.join(dirpath, f)
            z.write(full, os.path.relpath(full, lib))
            n += 1
# pyexpat 垫片：不编 expat 也能让 pip 的 import 链走通（scripts/patches/pyexpat.py）
shim = os.path.join(root, "scripts", "patches", "pyexpat.py")
with zipfile.ZipFile(out, "a", zipfile.ZIP_DEFLATED) as z:
    z.write(shim, "pyexpat.py")
print("  标准库 %d 个文件 → %.1f MB（含 pyexpat 垫片）" % (n, os.path.getsize(out) / 1048576))

bundled = os.path.join(lib, "ensurepip", "_bundled")
site = os.path.join(root, "assets", "py", "app")
if os.path.isdir(bundled):
    for whl in sorted(os.listdir(bundled)):
        if whl.startswith("pip-"):
            with zipfile.ZipFile(os.path.join(bundled, whl)) as z:
                z.extractall(site)
            print("  pip ←", whl)
            break
else:
    print("  [!] 没找到 ensurepip 的 wheel，pip 将不可用")
PYEOF
}

main() {
  download_deps
  HOSTPY="$(pick_hostpy)" || exit 1
  log "build-python = $HOSTPY（$PYFULL，ABI: ${ABIS[*]}）"
  ndk_prepare "${ABIS[@]}"
  local abi
  for abi in "${ABIS[@]}"; do
    build_python "$abi"
  done
  pack_stdlib
  log "全部完成"
}

main "$@"
