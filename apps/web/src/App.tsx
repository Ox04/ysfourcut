import { MEASURED_BLEED, type BleedModel, type StripOrientation } from '@ysfourcut/imaging';
import { useCallback, useEffect, useMemo, useState } from 'react';
import { ApiError, api, pairingUrl, takeBootstrapCodeFromLocation } from './api/client';
import {
  SCHEMA_VERSION,
  describeError,
  type HealthResponse,
  type PrinterProfileResponse,
  type PrintersResponse,
} from './api/contract';
import { AdminPanel } from './admin/AdminPanel';
import { RemotePanel } from './remote/RemotePanel';
import { BoothFlow } from './booth/BoothFlow';
import { BoothPreview } from './booth/BoothPreview';
import { CameraPicker } from './camera/CameraPicker';
import DevPrintCheck from './dev/DevPrintCheck';
import { Button } from './ui/Button';
import { StatusBadge, TicketPanel } from './ui/parts';

type LoadState =
  | { kind: 'loading' }
  | { kind: 'offline'; message: string }
  | { kind: 'unauthenticated'; health: HealthResponse }
  | { kind: 'ready'; health: HealthResponse; profile: PrinterProfileResponse; printers: PrintersResponse };

/**
 * 앱 뼈대. 연결이 끝나면 부스 화면(07번 디자인)이 중심이 되고,
 * 프로필·오류 주입 같은 운영 도구는 아래 "장치·점검" 패널로 분리한다.
 * 제품 흐름은 BoothFlow 하나이며, 07번의 인공 fixture 미리보기(BoothPreview)는
 * 개발 실행에서만 `#scene=` 해시로 열린다(운영 번들에는 들어가지 않는다).
 */
export default function App() {
  const [state, setState] = useState<LoadState>({ kind: 'loading' });
  const [notice, setNotice] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const [printBusy, setPrintBusy] = useState(false);
  // 장치 패널에서 프로필·모의 오류를 바꾸면 부스가 서버 값을 다시 읽게 한다.
  const [deviceRevision, setDeviceRevision] = useState(0);
  // 인쇄 배치. 가로(돌려 보기)가 사진 dot이 더 많다.
  const [orientation, setOrientation] = useState<StripOrientation>('landscape');
  // ponytail: CPP-3000 실측 모델에 세기만 곱한다. 새로고침하면 초기화된다. 프린터가 여러 종류가 되면 프로필로 옮긴다.
  const [bleedStrength, setBleedStrength] = useState(1);
  const bleed = useMemo<BleedModel>(
    () => ({
      ...MEASURED_BLEED,
      // 열에 세기를 곱하는 것과 같다.
      threshold: MEASURED_BLEED.threshold / bleedStrength,
      span: MEASURED_BLEED.span / bleedStrength,
    }),
    [bleedStrength],
  );
  // 93번: 노트북 관리자 화면. 주소 끝에 #admin을 붙여 연다.
  const isAdminHash = () => typeof window !== 'undefined' && /(^#|&)admin(=|&|$)/.test(window.location.hash);
  // 94번: 리모컨 화면(#remote). 토스 프론트 앱이 띄운다.
  const isRemoteHash = () => typeof window !== 'undefined' && /(^#|&)remote(=|&|$)/.test(window.location.hash);
  const [adminView, setAdminView] = useState(isAdminHash);
  const [remoteView, setRemoteView] = useState(isRemoteHash);
  useEffect(() => {
    const onHashChange = () => {
      setAdminView(isAdminHash());
      setRemoteView(isRemoteHash());
    };
    window.addEventListener('hashchange', onHashChange);
    return () => window.removeEventListener('hashchange', onHashChange);
  }, []);
  const [designPreview, setDesignPreview] = useState(
    () => import.meta.env.DEV && typeof window !== 'undefined' && window.location.hash.includes('scene='),
  );

  const load = useCallback(async () => {
    try {
      const health = await api.health();
      if (!health.session.authenticated) {
        setState({ kind: 'unauthenticated', health });
        return;
      }

      const [profile, printers] = await Promise.all([api.printerProfile(), api.printers()]);
      setState({ kind: 'ready', health, profile, printers });
    } catch (error) {
      setState({
        kind: 'offline',
        message:
          error instanceof ApiError
            ? describeError(error.detail)
            : '로컬 프로그램에 연결하지 못했어요. `npm run dev`가 실행 중인지 확인해 주세요.',
      });
    }
  }, []);

  useEffect(() => {
    if (!import.meta.env.DEV) return;
    const onHashChange = () => setDesignPreview(window.location.hash.includes('scene='));
    window.addEventListener('hashchange', onHashChange);
    return () => window.removeEventListener('hashchange', onHashChange);
  }, []);

  useEffect(() => {
    void (async () => {
      // 주소에 일회용 코드가 있으면 즉시 지우고 세션으로 교환한다.
      const code = takeBootstrapCodeFromLocation(window.location, window.history);
      if (code) {
        try {
          await api.bootstrap(code);
          setNotice('로컬 프로그램과 연결했어요.');
        } catch (error) {
          setNotice(error instanceof ApiError ? describeError(error.detail) : '연결에 실패했어요.');
        }
      }

      await load();
    })();
  }, [load]);

  const selectProfile = useCallback(
    async (profileId: string, expectedRevision: string) => {
      setBusy(true);
      setNotice(null);
      try {
        await api.savePrinterProfile({ schemaVersion: SCHEMA_VERSION, profileId, expectedRevision });
        await load();
        // 80/58mm 선택은 합성 폭과 접수 revision을 함께 바꾼다.
        setDeviceRevision((value) => value + 1);
      } catch (error) {
        setNotice(error instanceof ApiError ? describeError(error.detail) : '설정을 저장하지 못했어요.');
      } finally {
        setBusy(false);
      }
    },
    [load],
  );

  if (state.kind === 'ready' && remoteView) {
    return <RemotePanel />;
  }

  if (state.kind === 'ready' && adminView) {
    return <AdminPanel orientation={orientation} bleed={bleed} />;
  }

  if (state.kind === 'ready') {
    return (
      <>
        {notice && (
          <p className="app-notice" role="status">
            {notice}
          </p>
        )}
        {/* 기본은 실제 카메라 흐름(08번). #scene= 해시가 있으면 07번 디자인 미리보기를 연다. */}
        {/* import.meta.env.DEV는 빌드 시 false로 접혀 인공 fixture 화면이 운영 번들에서 빠진다. */}
        {import.meta.env.DEV && designPreview ? (
          <BoothPreview profile={state.profile.profile} />
        ) : (
          <BoothFlow
            hostInstanceId={state.health.hostInstanceId}
            deviceRevision={deviceRevision}
            orientation={orientation}
            bleed={bleed}
            onPrintBusyChange={setPrintBusy}
          />
        )}

        <details className="device-panel">
          <summary>장치·점검 (운영 도구)</summary>
          <div className="device-panel__body">
            <CameraPicker disabled={printBusy} />

            <TicketPanel title="프린터 프로필">
              <p className="device-panel__meta">
                <strong>{state.profile.profile.displayName}</strong> · {state.profile.profile.profileId}
                <br />
                revision <code>{state.profile.profile.revision}</code>
                {state.profile.profile.kind === 'virtual' && (
                  <>
                    {' '}
                    <StatusBadge tone="virtual">가상 프로필 · AHAPOS 미검증</StatusBadge>
                  </>
                )}
              </p>
              <p className="device-panel__meta">
                호스트 {state.health.hostVersion} ({state.health.environment}) · OS 프린터 큐 조회:{' '}
                {String(state.printers.osQueryPerformed)}
              </p>
              <ul className="device-panel__profiles">
                {state.printers.printers.map((printer) => (
                  <li key={printer.profileId}>
                    <Button
                      size="md"
                      disabled={busy || printBusy || printer.isSelected}
                      onClick={() => void selectProfile(printer.profileId, state.profile.profile.revision)}
                    >
                      {printer.isSelected ? '사용 중' : '사용하기'}
                    </Button>{' '}
                    {printer.displayName} · {printer.paper.paperWidthDots}dot ·{' '}
                    {printer.paper.dpiX.toFixed(1)}DPI
                  </li>
                ))}
              </ul>
            </TicketPanel>

            <TicketPanel title="인쇄 배치">
              <p className="device-panel__meta">
                가로는 종이를 옆으로 돌려 보는 배치예요. 사진이 크게(점이 더 많이) 나오고 종이가 길어져요.
              </p>
              <ul className="device-panel__profiles">
                {(
                  [
                    ['landscape', '가로(돌려 보기)'],
                    ['portrait', '세로'],
                  ] as const
                ).map(([value, label]) => (
                  <li key={value}>
                    <Button
                      size="md"
                      disabled={printBusy || orientation === value}
                      onClick={() => setOrientation(value)}
                    >
                      {orientation === value ? '사용 중' : '사용하기'}
                    </Button>{' '}
                    {label}
                  </li>
                ))}
              </ul>
            </TicketPanel>

            <TicketPanel title="감열 번짐 모델 (실물 출력)">
              <p className="device-panel__meta">
                번짐 시험지·단계표 실측으로 맞춘 모델이에요. 디더링이 번짐을 미리 계산하고, 편집 미리보기도 번진 종이
                모습으로 보여 줘요. 종이가 미리보기보다 어두우면 세기를 올리고, 밝으면 내려요.
              </p>
              <label className="device-panel__meta">
                번짐 세기{' '}
                <input
                  type="range"
                  min={0.5}
                  max={1.5}
                  step={0.05}
                  value={bleedStrength}
                  disabled={printBusy}
                  onChange={(event) => setBleedStrength(Number(event.target.value))}
                />{' '}
                {bleedStrength.toFixed(2)}
              </label>
            </TicketPanel>

            {/* 출력 중에는 설정·모의 오류 변경을 막는다. */}
            {printBusy && (
              <p className="device-panel__meta" role="status">
                출력이 진행 중이라 설정을 바꿀 수 없어요.
              </p>
            )}
            <DevPrintCheck
              profile={state.profile.profile}
              disabled={printBusy}
              onFaultChange={() => setDeviceRevision((value) => value + 1)}
            />
          </div>
        </details>
      </>
    );
  }

  return (
    <main className="gate">
      <TicketPanel className="gate__panel" perforated title="YS Fourcut">
        {notice && <p role="status">{notice}</p>}

        {state.kind === 'loading' && <p>로컬 프로그램 상태를 확인하는 중…</p>}

        {state.kind === 'offline' && (
          <>
            <p>연결 실패: {state.message}</p>
            <Button onClick={() => void load()}>다시 확인</Button>
          </>
        )}

        {state.kind === 'unauthenticated' && (
          <>
            <p>
              아래 버튼을 누르면 로컬 프로그램의 페어링 화면이 일회용 코드를 만들어 이 화면으로
              돌려보냅니다. 코드는 60초 동안 한 번만 쓸 수 있어요.
            </p>
            <p className="gate__meta">
              출력 모드 {state.health.printerMode} · 호스트 {state.health.hostVersion}
            </p>
            <a
              className="btn btn--primary btn--lg"
              href={pairingUrl(import.meta.env.DEV) + (adminView ? '?to=admin' : remoteView ? '?to=remote' : '')}
            >
              로컬 프로그램과 연결하기
            </a>
          </>
        )}
      </TicketPanel>
    </main>
  );
}
