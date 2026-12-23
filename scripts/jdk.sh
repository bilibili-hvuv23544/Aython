#!/usr/bin/env bash
# ---------------------------------------------------------------------------
# jdk.sh —— 机器上没有 javac 时，抓一个 Temurin JDK 17 到 .build/jdk
# 只做一件事，成功返回 0，失败返回 1。
# ---------------------------------------------------------------------------
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
DEST="$ROOT/.build/jdk"
DL="$ROOT/.build/dl"
VER="17.0.13+11"
FILE="OpenJDK17U-jdk_x64_linux_hotspot_17.0.13_11.tar.gz"
URLS=(
  "https://mirrors.tuna.tsinghua.edu.cn/Adoptium/17/jdk/x64/linux/$FILE"
  "https://mirrors.huaweicloud.com/openjdk/17.0.13/$FILE"
  "https://github.com/adoptium/temurin17-binaries/releases/download/jdk-17.0.13%2B11/$FILE"
)

[ -x "$DEST/bin/javac" ] && exit 0
command -v javac >/dev/null && exit 0

mkdir -p "$DL"
for u in "${URLS[@]}"; do
  echo "[jdk] 尝试 $u"
  if curl -fSL --retry 2 --connect-timeout 20 -o "$DL/$FILE" "$u"; then
    mkdir -p "$DEST"
    tar -xzf "$DL/$FILE" -C "$DEST" --strip-components=1
    [ -x "$DEST/bin/javac" ] && { echo "[jdk] 就绪：$DEST"; exit 0; }
  fi
done

echo "[jdk] 下载失败，请手动安装 JDK 17 并确保 javac 在 PATH 里" >&2
exit 1
