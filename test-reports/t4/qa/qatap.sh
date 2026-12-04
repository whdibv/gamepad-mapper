#!/usr/bin/env bash
# 设备感知的文字点击：A 横屏 1920x1080，B 竖屏 720x1280
# 用法: qatap.sh <DEV> <TEXT> [MAX_SCROLL]；ADB 可用环境变量覆盖
set -u
export MSYS_NO_PATHCONV=1
ADB="${ADB:-adb}"
DEV="$1"; TEXT="$2"; MAX="${3:-8}"
case "$DEV" in
  *105*) SX=960; SY1=850; SY2=250 ;;
  *106*) SX=360; SY1=1050; SY2=400 ;;
  *) SX=360; SY1=1050; SY2=400 ;;
esac
LOCAL="$(cd "$(dirname "$0")" && pwd)/logs/_tap_ui.xml"
mkdir -p "$(dirname "$LOCAL")"
for i in $(seq 0 "$MAX"); do
  "$ADB" -s "$DEV" shell "uiautomator dump //sdcard/ui.xml" >/dev/null 2>&1
  "$ADB" -s "$DEV" shell "cat //sdcard/ui.xml" > "$LOCAL" 2>/dev/null
  W=$(cygpath -w "$LOCAL" 2>/dev/null || echo "$LOCAL")
  C=$(python -c "
import re,sys,io
s=io.open(sys.argv[1],encoding='utf-8',errors='ignore').read()
tgt=sys.argv[2]
for m in re.finditer(r'text=\"([^\"]*)\"[^>]*bounds=\"\[(\d+),(\d+)\]\[(\d+),(\d+)\]\"',s):
    if m.group(1).strip()==tgt:
        x1,y1,x2,y2=map(int,m.groups()[1:]);print((x1+x2)//2,(y1+y2)//2);break
" "$W" "$TEXT")
  if [ -n "${C:-}" ]; then
    echo "FOUND '$TEXT' at $C (scroll $i)"
    "$ADB" -s "$DEV" shell input tap $C
    exit 0
  fi
  "$ADB" -s "$DEV" shell input swipe $SX $SY1 $SX $SY2 350 >/dev/null 2>&1
done
echo "NOT_FOUND: $TEXT"
exit 1
