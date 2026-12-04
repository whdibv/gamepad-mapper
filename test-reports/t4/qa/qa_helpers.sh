#!/usr/bin/env bash
# QA 设备侧辅助函数（Git Bash 下 source；调用前 export MSYS_NO_PATHCONV=1）
# ADB 可用环境变量覆盖，默认走 PATH 里的 adb。
QA_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ADB="${ADB:-adb}"
A="${DEV_A:-192.168.0.105:5555}"
B="${DEV_B:-192.168.0.106:5555}"
PKG="icu.wldwz.gamepadmapper"
CFG="/data/data/$PKG/files/crossfire.json"

rc() { "$ADB" -s "$1" shell "su -c '$2'"; }
cat_cfg() { rc "$1" "cat $CFG"; }
start_app() {
  "$ADB" -s "$1" shell "am force-stop $PKG" >/dev/null 2>&1
  "$ADB" -s "$1" shell "am start -n $PKG/.ui.MainActivity" >/dev/null 2>&1
}
clear_log() { "$ADB" -s "$1" logcat -c; }
dump_log() { "$ADB" -s "$1" logcat -d -v threadtime | grep -E "CrossfireSession|CrossfireLink|MappingSession|GrabController" > "$2"; }
dump_ui() {
  "$ADB" -s "$1" shell "uiautomator dump //sdcard/ui.xml" >/dev/null 2>&1
  "$ADB" -s "$1" shell "cat //sdcard/ui.xml" > "$2"
}
shot() { "$ADB" -s "$1" shell screencap -p 2>/dev/null | sed 's/\r$//' > "$2"; }
tap() { DEV="$1" "$QA_ROOT/../../scripts/tap_text.sh" "$2" "${3:-6}"; }
