#!/usr/bin/env bash
# 실물 프린터(COM6)로 부스 서버를 켠다. OpenAI 키는 저장소 밖 ~/.config/YSFourcut/openai.env 에서 읽는다
# (한 줄: OPENAI_API_KEY=sk-...). 파일이 없으면 AI 변환만 '키 없음'으로 꺼진 채 켜진다.
set -euo pipefail
secrets="${XDG_CONFIG_HOME:-$HOME/.config}/YSFourcut/openai.env"
if [[ -f "$secrets" ]]; then
  set -a
  # shellcheck disable=SC1090
  source "$secrets"
  set +a
fi
cd "$(dirname "$0")"
ASPNETCORE_ENVIRONMENT=Production PrinterMode=physical PrinterPort="${PrinterPort:-COM6}" \
  exec ~/.dotnet/dotnet bin/Debug/net10.0/YsFourcut.Host.dll
