#!/usr/bin/env bash
# adb가 다시 연결될 때마다 기기의 127.0.0.1:4317 → PC 출력 호스트(adb reverse)를 다시 건다.
# reverse는 adb 연결에 묶여 있어서 재연결·재부팅·랜선 교체 때마다 사라진다.
# 사용법: apps/toss-front/keep-reverse.sh   (켜 둔 채로 둔다. Ctrl+C로 끝)
set -u
ADB=${ADB:-/mnt/c/Users/msilo/AppData/Local/Microsoft/WinGet/Packages/Genymobile.scrcpy_Microsoft.Winget.Source_8wekyb3d8bbwe/scrcpy-win64-v5.0.1/adb.exe}
PORT=4317
while true; do
  for serial in $("$ADB" devices 2>/dev/null | tr -d '\r' | awk 'NR>1 && $2=="device" {print $1}'); do
    if ! "$ADB" -s "$serial" reverse --list 2>/dev/null | grep -q "tcp:$PORT tcp:$PORT"; then
      "$ADB" -s "$serial" reverse "tcp:$PORT" "tcp:$PORT" >/dev/null 2>&1 \
        && echo "$(date '+%H:%M:%S') $serial: reverse tcp:$PORT 다시 걸었음"
    fi
  done
  sleep 3
done
