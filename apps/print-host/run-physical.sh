#!/usr/bin/env bash
# 실물 프린터(COM6)로 부스 서버를 켠다. OpenAI 키는 저장소 밖 ~/.config/YSFourcut/openai.env 에서 읽는다
# (한 줄: OPENAI_API_KEY=sk-...). 파일이 없으면 AI 변환만 '키 없음'으로 꺼진 채 켜진다.
set -euo pipefail
# r2.env(사진 저장 QR): R2_ACCOUNT_ID=…, R2_ACCESS_KEY_ID=…, R2_SECRET_ACCESS_KEY=…, R2_BUCKET=… 네 줄.
for secrets in "${XDG_CONFIG_HOME:-$HOME/.config}/YSFourcut/openai.env" "${XDG_CONFIG_HOME:-$HOME/.config}/YSFourcut/r2.env"; do
  if [[ -f "$secrets" ]]; then
    set -a
    # shellcheck disable=SC1090
    source "$secrets"
    set +a
  fi
done
cd "$(dirname "$0")"
ASPNETCORE_ENVIRONMENT=Production PrinterMode=physical PrinterPort="${PrinterPort:-COM6}" \
  exec ~/.dotnet/dotnet bin/Debug/net10.0/YsFourcut.Host.dll
