#!/usr/bin/env bash
# 用 uiautomator 的 UI 树精确定位控件并点击，避免靠截图猜坐标。
# 用法: ./tap_text.sh <文本> [最多滚动次数]
#
# 注意：设备侧路径一律写成 //sdcard/... ，Git Bash 才不会把它翻译成本地路径。
set -u
ADB="${ADB:-/d/tools/android-sdk/platform-tools/adb.exe}"
DEV="${DEV:-127.0.0.1:7555}"
# 落盘路径要传给 Windows 端的 python，必须先转成 Windows 形式
ROOT_WIN="$(cd "$(dirname "$0")/.." && pwd)"
command -v cygpath >/dev/null 2>&1 && ROOT_WIN="$(cygpath -w "$ROOT_WIN")"
LOCAL_UI="${LOCAL_UI:-$ROOT_WIN/build/ui.xml}"
TEXT="$1"
MAX_SCROLL="${2:-4}"

dump_ui() {
  "$ADB" -s "$DEV" shell "uiautomator dump //sdcard/ui.xml" >/dev/null 2>&1
  "$ADB" -s "$DEV" shell "cat //sdcard/ui.xml" > "$LOCAL_UI" 2>/dev/null
}

find_center() {
  python - "$TEXT" "$LOCAL_UI" <<'EOF'
import re, sys, io
target, path = sys.argv[1], sys.argv[2]
s = io.open(path, encoding='utf-8', errors='ignore').read()
for m in re.finditer(r'text="([^"]*)"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', s):
    if m.group(1).strip() == target:
        x1, y1, x2, y2 = map(int, m.groups()[1:])
        print(f"{(x1 + x2) // 2} {(y1 + y2) // 2}")
        break
EOF
}

for i in $(seq 0 "$MAX_SCROLL"); do
  dump_ui
  CENTER=$(find_center)
  if [ -n "${CENTER:-}" ]; then
    echo "found '$TEXT' at $CENTER (scroll $i)"
    "$ADB" -s "$DEV" shell input tap $CENTER
    exit 0
  fi
  "$ADB" -s "$DEV" shell input swipe 360 950 360 450 300 >/dev/null 2>&1
  sleep 1
done

echo "not found: $TEXT"
exit 1
