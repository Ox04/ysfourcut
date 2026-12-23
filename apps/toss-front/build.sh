#!/usr/bin/env bash
# WSL에서 토스 프론트 앱을 빌드한다. Windows의 toss\tools(JDK17·Gradle·SDK)를 그 창에서만 쓴다.
# 사용법: apps/toss-front/build.sh [install]   (install: adb로 설치하고 PC 호스트를 adb reverse로 연결)
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
WIN_TOSS=/mnt/c/Users/msilo/toss
OUT=$WIN_TOSS/build-ysfront
ADB=${ADB:-/mnt/c/Users/msilo/AppData/Local/Microsoft/WinGet/Packages/Genymobile.scrcpy_Microsoft.Winget.Source_8wekyb3d8bbwe/scrcpy-win64-v5.0.1/adb.exe}
rsync -a --delete --exclude build --exclude .gradle --exclude build.sh "$HERE/" "$OUT/"
echo "sdk.dir=C:/Users/msilo/toss/tools/android-sdk" > "$OUT/local.properties"
powershell.exe -NoProfile -ExecutionPolicy Bypass -Command \
  ". C:\\Users\\msilo\\toss\\tools\\env.ps1 | Out-Null; Set-Location C:\\Users\\msilo\\toss\\build-ysfront; gradle --no-daemon -q assembleDebug; exit \$LASTEXITCODE"
APK="$OUT/app/build/outputs/apk/debug/app-debug.apk"
ls -la "$APK"
if [ "${1:-}" = install ]; then
  "$ADB" install -r "$(wslpath -w "$APK")"
  "$ADB" shell pm grant com.example.booth android.permission.WRITE_SECURE_SETTINGS
  "$ADB" reverse tcp:4317 tcp:4317
  "$ADB" shell am start -n com.example.booth/.MainActivity
fi
