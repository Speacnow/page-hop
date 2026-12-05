#!/bin/bash
# 按控件 id 或文本点一下：ui-tap.sh <serial> id:btnColor | text:夜间
set -u
ADB="$LOCALAPPDATA/Android/Sdk/platform-tools/adb.exe"
S="$1"
WHAT="$2"
TYPE="${WHAT%%:*}"
VALUE="${WHAT#*:}"

"$ADB" -s "$S" shell uiautomator dump /sdcard/u.xml >/dev/null 2>&1
XML=$("$ADB" -s "$S" shell cat /sdcard/u.xml 2>/dev/null | tr '<' '\n')

if [ "$TYPE" = "id" ]; then
  B=$(echo "$XML" | grep "com.pagehop.reader:id/$VALUE\"" | grep -o 'bounds="[^"]*"' | head -1)
else
  B=$(echo "$XML" | grep "text=\"$VALUE\"" | grep -o 'bounds="[^"]*"' | head -1)
fi

if [ -z "${B:-}" ]; then
  echo "NOTFOUND $WHAT"
  exit 1
fi

COORDS=$(echo "$B" | sed 's/.*\[\([0-9]*\),\([0-9]*\)\]\[\([0-9]*\),\([0-9]*\)\].*/\1 \2 \3 \4/')
read -r X1 Y1 X2 Y2 <<< "$COORDS"
CX=$(( (X1 + X2) / 2 ))
CY=$(( (Y1 + Y2) / 2 ))
"$ADB" -s "$S" shell input tap "$CX" "$CY"
echo "tapped $WHAT at $CX,$CY"
