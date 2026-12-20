# Windows 네이티브 작업 인수인계 (Codex용)

작성일: 2026-09-07. WSL(Fedora 42) 세션에서 코드를 읽고 Windows 쪽 상태를 조회해 확인한 사실만 적는다.
Windows에서 아직 실행하지 않은 것은 NOT_RUN으로 남겨 두었고, 그것을 채우는 게 이 문서를 받는 쪽의 일이다.

**전제가 바뀌었다.** 이제 WSL을 거치지 않고 노트북의 Windows에서 직접 개발하고 실행한다. 그래서
`npm run dev`도 Windows에서 돌아가야 하고, 아래 3절의 스크립트 결함 2건이 다른 모든 작업을 막는다.
그것부터 고친다.

작업 규칙은 저장소 루트의 `AGENTS.md`를 따른다. 한국어로 기록하고, 작업 브랜치와 Pull Request를 쓰고,
실행하지 않은 검증을 통과로 적지 않는다.

## 1. 맡길 일과 맡기지 않을 일

**맡길 일**

- Windows에서 `npm run dev`, `build:host`, `test:host`, `package:win`이 동작하게 만든다. 3절.
- Windows Chrome/Edge와 실물 웹캠으로 부스 흐름 확인. 02/05/06/07/08/09/10/11/12번의 공통 잔여 항목.
- `dist/win-x64/YsFourcut.Host.exe`(self-contained 배포판) 실행 확인. 13번의 AC-13-03/04.

**맡기지 않을 일**

- 90/91번 AHAPOS 실물 프린터 작업. 실물 프린터가 준비되고 사용자가 그 번호를 요청할 때만 한다.
- UI 재디자인. 디자인은 04/07/12번 산출물이 확정본이다.
- 드라이버 설치·교체, 방화벽 규칙 변경. 지금까지 필요하지 않았다.
- `main` 직접 push, force push, merge, 브랜치 삭제.

## 2. 의존성 설치

관리자 PowerShell에서 실행한다. nvm-windows는 관리자 권한이 필요하다. winget ID와 버전은
2026-09-07에 winget 카탈로그에서 직접 조회해 확인했다.

```powershell
'Git.Git','CoreyButler.NVMforWindows','Microsoft.DotNet.SDK.10' | ForEach-Object {
  winget install -e --id $_ --accept-source-agreements --accept-package-agreements
}
```

| 패키지 | winget ID | 카탈로그 버전 | 이유 |
| --- | --- | --- | --- |
| Git | `Git.Git` | 2.55.0.3 | 저장소 clone과 브랜치·PR 작업 |
| NVM for Windows | `CoreyButler.NVMforWindows` | 1.2.2 | `.nvmrc`의 Node 24.19.0 고정을 지키기 위해. `OpenJS.NodeJS.LTS`는 버전이 밀릴 수 있어 쓰지 않는다 |
| .NET SDK 10 | `Microsoft.DotNet.SDK.10` | 10.0.400 | 이 저장소가 지금까지 쓴 SDK와 같은 10.0.400 |

설치 후 **새 관리자 PowerShell 창**을 열고 Node를 고정한 뒤 저장소를 가져온다.

```powershell
nvm install 24.19.0
nvm use 24.19.0

cd $env:USERPROFILE
git clone https://github.com/Ox04/ysfourcut.git
cd ysfourcut
npm ci

node --version    # v24.19.0
dotnet --version  # 10.0.4xx
```

WSL 폴더를 네트워크 경로로 공유해 쓰지 말고 Windows 로컬 디스크에 clone한다. `node_modules`,
`obj/`, `bin/`은 플랫폼별 산출물이라 두 OS가 같은 폴더를 공유하면 서로 깨뜨린다.

Chrome 152와 Edge 152는 이 PC에 이미 있었다. 노트북이 다른 기기라면 둘 중 하나만 있으면 된다.

## 3. 먼저 고쳐야 하는 스크립트 결함 2건

WSL에서 코드를 읽고 찾은 것이다. **Windows에서 실행해 확인한 것은 아니다.** 재현부터 확인하고 고친다.
이 두 건이 남아 있으면 Windows에서 개발 서버도 배포 패키징도 시작되지 않는다.

**가. `dotnet` 실행 파일을 찾지 못한다.** `scripts/lib/dotnet.mjs`의 `findOnPath`가 `dotnet`이라는
이름만 PATH에서 찾는다. Windows에서는 `dotnet.exe`다. 탐색이 실패하고, 이어지는 사용자 범위 후보
`~/.dotnet/dotnet`도 Windows에는 없어서 `null`을 반환한다.

임시 우회는 환경 변수다.

```powershell
$env:DOTNET_BIN = 'C:\Program Files\dotnet\dotnet.exe'
```

제대로 된 수정은 `findOnPath`가 Windows에서 `PATHEXT` 후보를 함께 보게 하는 것이다.

**나. `node_modules/.bin`의 확장자 없는 shim을 실행할 수 없다.** `scripts/dev.mjs`와
`scripts/package-win.mjs`가 `node_modules/.bin/vite`, `node_modules/.bin/tsc`를 `spawn`에 그대로
넘긴다. Windows에서 npm은 같은 자리에 `vite`(sh 스크립트), `vite.cmd`, `vite.ps1`을 함께 만든다.
`existsSync` 검사는 확장자 없는 sh 스크립트를 찾아 통과하지만 `spawn`은 그 파일을 실행하지 못한다.

수정 방향은 Windows에서 `.cmd` 후보를 고르거나 `shell: true`를 주는 것이다. 어느 쪽이든 기존 Linux
동작을 깨지 않는지 함께 확인한다.

**영향 범위** — 코드를 읽고 판단한 것이며 실행으로 확인하지 않았다.

| npm 스크립트 | 예상 | 이유 |
| --- | --- | --- |
| `typecheck` / `lint` / `test` / `build` | 동작 | npm이 워크스페이스 bin을 직접 해석한다. 커스텀 spawn을 거치지 않는다 |
| `dev` | 막힘 | 나 |
| `build:host` / `test:host` / `test:all` | 막힘 | 가 |
| `package:win` | 막힘 | 가 + 나 |

**고치기 전에 당장 움직이려면** 두 프로세스를 창 두 개에서 따로 띄운다. `dev.mjs`를 건너뛰는 것뿐이라
종료 정리는 직접 해야 한다.

```powershell
npm run dev --workspace apps/web                     # Vite 5173
dotnet run --project apps/print-host/YsFourcut.Host.csproj   # 호스트 4317
```

먼저 `npm run typecheck`, `lint`, `test`를 돌려 Windows에서도 통과하는지 본다. Linux 기준 통과
수치는 웹 129개(imaging 52 + web 77)다. 수치가 달라지면 그 자체가 포팅 결함이다. 그다음 위 두 건을
고치고 `npm run test:host`(Linux 기준 164개)와 `npm run dev`를 차례로 확인한다.

## 4. 개발 실행과 브라우저·웹캠 확인

두 건을 고치면 `npm run dev` 하나로 Vite(5173)와 .NET 호스트(4317)가 Windows에서 함께 뜬다. WSL을
거치던 때와 달리 모두 같은 OS 안이라 포트 전달을 신경 쓸 필요가 없다.

```powershell
npm run dev
```

Chrome 또는 Edge에서 `http://127.0.0.1:5173`을 연다. 이후 절차는 `README.md`의
"Windows 브라우저·웹캠 확인 절차" 6단계와 같다.

1. `연결이 필요해요` 화면에서 **로컬 프로그램과 연결하기**를 눌러 페어링한다. 코드는 60초·1회만
   유효하다. 버튼 대신 `http://127.0.0.1:4317/pair`를 직접 열어도 된다.
2. 카메라 권한 팝업을 승인하면 실물 웹캠 미리보기가 뜬다. `127.0.0.1`은 보안 컨텍스트라
   `getUserMedia()`가 HTTPS 없이 동작한다.
3. 네 컷 촬영 → 필요한 컷만 다시 찍기 → 편집 → 가상 출력까지 실물 웹캠으로 한 번 진행한다.
4. 결과 화면에서 정리(clear)까지 마친다.

이 저장소가 지금까지 확인한 것은 헤드리스 가짜 카메라 기준이다. 실물 웹캠·실물 브라우저 결과는
별개 근거이므로 따로 적는다.

## 5. 배포판 실행 확인과 AC-13-04의 함정

AC-13-03은 배포판이 Windows에서 실행되는지, AC-13-04는 **.NET SDK와 Node가 없는 PC**에서도
실행되는지를 묻는다.

```powershell
npm run package:win
& .\dist\win-x64\YsFourcut.Host.exe
```

확인할 것, 순서대로.

1. 콘솔에 `Now listening on: http://127.0.0.1:4317`이 뜨는가.
2. `curl.exe http://127.0.0.1:4317/api/health`가 200과 `printerMode=virtual`을 주는가.
3. 브라우저에서 `http://127.0.0.1:4317`을 열면 화면이 뜨는가. 개발과 달리 배포판은 Vite가 아니라
   이 호스트 하나가 화면과 API를 모두 서빙한다.
4. 개발자 도구 Network 탭에서 외부 CDN 요청 없이 `wwwroot`의 JS·CSS·한글 폰트만 로드되는가.

**여기서 AC-13-04는 이 노트북만으로는 깨끗하게 증명되지 않는다.** 2절에서 이미 SDK와 Node를 설치했기
때문이다. 선택지는 셋이고, 어느 것을 골랐는지 handoff에 그대로 적는다.

- 다른 Windows 기기가 있으면 `dist/win-x64` 폴더만 복사해 거기서 실행한다. 이게 유일한 완전한 근거다.
- SDK·Node 설치 **전에** 미리 만들어 둔 배포판을 실행해 둔다. 지금은 이미 늦었다면 건너뛴다.
- 같은 노트북에서 PATH를 비운 셸로 실행한다. 약한 근거이므로 **PASS로 적지 않고 partial로 남기고**
  약한 근거임을 명시한다.

참고로 2026-09-07 기준 이 PC(노트북과 같은 기기라면)에는 .NET SDK가 없었고 ASP.NET Core 공유
런타임(`Microsoft.AspNetCore.App`)도 없었다. `NETCore.App`과 `WindowsDesktop` 8/9/10 런타임만 있었다.
프레임워크 의존 실행으로 우연히 성공할 여지가 없는 상태였다는 뜻이다. 노트북이 다른 기기라면 설치 전에
아래로 다시 확인한다.

```powershell
dotnet --list-sdks; dotnet --list-runtimes; node --version; git --version
```

## 6. 채워야 할 검증 목록

| 항목 | 현재 | 확인 방법 |
| --- | --- | --- |
| Windows 스크립트 동작 | 미확인 | 3절 |
| AC-13-03 | NOT_RUN | 5절. 배포판 실행, 브라우저 bootstrap, 오프라인 자산 |
| AC-13-04 | NOT_RUN | 5절. 세 선택지 중 무엇을 썼는지 명시 |
| AC-08-04 | NOT_RUN | 4절. 실물 웹캠으로 네 컷 촬영 |
| 02/05/06/07/08/09/10/11/12 | Windows 브라우저 부분만 미확인 | 4절 |

`docs/VALIDATION.md`가 Linux 자동·헤드리스 근거와 Windows·실물 NOT_RUN을 나눠 적고 있다. 같은 구분을
유지한다. 헤드리스에서 통과한 것을 Windows 통과로 옮겨 적지 않는다.

개발 실행(5173)과 배포 실행(4317 단독)은 다른 경로다. 어느 쪽에서 확인했는지 매번 적는다.

## 7. 기록과 게시

- `tasks/PROGRESS.md`의 해당 번호 상태와 메모를 갱신한다.
- `tasks/handoffs/NN.md`에 변경 파일, 실제 실행한 검증, 남은 일, 재개 위치를 30줄 안팎으로 남긴다.
- 브랜치는 `claude/task-13-windows-run`처럼 번호와 짧은 슬러그를 쓴다. `codex/` 접두사를 써도 되지만
  한 작업에 한 브랜치를 유지한다.
- 커밋에 `.env`, `.mcp.json`, 토큰, 원본 사진, `dist/`, `node_modules/`, `obj/`, `bin/`을 넣지 않는다.
- PR 본문에 목적, 변경, AC별 근거, 실제 실행한 검증, NOT_RUN과 그 사유를 적는다.
- 스크립트 수정은 Windows에서 되는 것만으로 끝내지 않는다. Linux CI(`.github/workflows/ci.yml`)가
  같은 스크립트를 쓰므로 PR의 CI 통과까지 확인한다.

## 8. 관련 문서

읽어야 할 것만 읽는다. 전부 훑지 않는다.

- `AGENTS.md` — 작업 규칙 전체.
- `README.md` — "Windows 브라우저·웹캠 확인 절차"와 "Windows 배포판" 절.
- `tasks/13.md`, `tasks/handoffs/13.md` — 배포판이 무엇을 확인했고 무엇을 남겼는지.
- `docs/ENVIRONMENT.md` — 지금까지 확인된 환경과 `DOTNET_BIN` 규약.
- `docs/VALIDATION.md` — 검수 네 갈래와 NOT_RUN 목록.
- `docs/API_CONTRACT.md` — 페어링·작업 접수 계약.
