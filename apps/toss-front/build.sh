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
# 순수 계산 자체 점검(android.jar는 컴파일·클래스 로딩용, 실제 Android 호출은 하지 않는다)
powershell.exe -NoProfile -Command \
  "\$t='C:\\Users\\msilo\\toss'; \$cp=\"\$t\\tools\\android-sdk\\platforms\\android-34\\android.jar\"; Remove-Item -Recurse -Force \$t\\build-ysfront\\check-out -ErrorAction SilentlyContinue; & \$t\\tools\\jdk17\\bin\\javac.exe -nowarn -encoding UTF-8 -cp \$cp -d \$t\\build-ysfront\\check-out \$t\\build-ysfront\\app\\src\\main\\java\\com\\example\\booth\\Strip.java \$t\\build-ysfront\\check\\StripCheck.java; if (\$LASTEXITCODE) { exit 1 }; & \$t\\tools\\jdk17\\bin\\java.exe -cp \"\$t\\build-ysfront\\check-out;\$cp\" com.example.booth.StripCheck; exit \$LASTEXITCODE"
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
