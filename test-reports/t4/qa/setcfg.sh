#!/usr/bin/env bash
# 写配置到设备（不重启）。用法: setcfg.sh <DEV> <本地json>；ADB 可用环境变量覆盖
set -u
export MSYS_NO_PATHCONV=1
ADB="${ADB:-adb}"
DEV="$1"; SRC="$2"
WINSRC="$(cygpath -w "$SRC" 2>/dev/null || echo "$SRC")"
"$ADB" -s "$DEV" push "$WINSRC" /sdcard/qa_crossfire.json >/dev/null 2>&1 || exit 1
"$ADB" -s "$DEV" shell "su -c 'cp /sdcard/qa_crossfire.json /data/data/icu.wldwz.gamepadmapper/files/crossfire.json && chmod 666 /data/data/icu.wldwz.gamepadmapper/files/crossfire.json'"
