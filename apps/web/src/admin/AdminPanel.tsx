// 93번: 노트북 관리자 화면(#admin). 손님 화면(웹 부스·토스 프론트)과 같은 호스트를 본다.
// AI 그림체 켜기/끄기, 모델·품질·프롬프트, 그림체 실험실(사진 한 장 → 5종 → 바로 출력), 최근 기록.
import { DEFAULT_DITHER_METHOD, type BleedModel, type StripOrientation } from '@ysfourcut/imaging';
import { useCallback, useEffect, useRef, useState } from 'react';
import { ApiError, api } from '../api/client';
import { describeError, type AdminStatusResponse, type StyleView } from '../api/contract';
import { usePrinterProfile } from '../booth/usePrinterProfile';
import { CameraPreview } from '../camera/CameraPreview';
import { useCamera } from '../camera/useCamera';
import { drawFrame } from '../camera/useCaptureSession';
import { toPrintJobBitmap } from '../compose/printJobBitmap';
import { useStripComposition } from '../compose/useStripComposition';
import { stylizeErrorMessage, stylizePhoto } from '../compose/useStylizedPhotos';
import { usePrintJob } from '../print/usePrintJob';
import { openPrinterWindow } from './printerChannel';
import { Button } from '../ui/Button';
import { StatusBadge, TicketPanel } from '../ui/parts';

const errorText = (error: unknown, fallback: string) =>
  error instanceof ApiError ? describeError(error.detail) : fallback;

const time = (iso: string) => new Date(iso).toLocaleTimeString('ko-KR', { hour12: false });

export function AdminPanel({ orientation, bleed }: { orientation: StripOrientation; bleed: BleedModel }) {
  const [status, setStatus] = useState<AdminStatusResponse | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [saving, setSaving] = useState(false);
  const [draft, setDraft] = useState<{ model: string; base: string; styles: Record<string, string> } | null>(null);

  const refresh = useCallback(async () => {
    try {
      setStatus(await api.adminStatus());
      setError(null);
    } catch (e) {
      setError(errorText(e, '호스트 상태를 읽지 못했어요.'));
    }
  }, []);

  useEffect(() => {
    const first = setTimeout(() => void refresh(), 0);
    const timer = setInterval(() => void refresh(), 3000);
    return () => {
      clearTimeout(first);
      clearInterval(timer);
    };
  }, [refresh]);

  const save = (body: Parameters<typeof api.saveAdminStylize>[0]) => apply(() => api.saveAdminStylize(body));

  const apply = async (call: () => Promise<AdminStatusResponse>) => {
    setSaving(true);
    try {
      setStatus(await call());
      setError(null);
      return true;
    } catch (e) {
      setError(errorText(e, '저장하지 못했어요.'));
      return false;
    } finally {
      setSaving(false);
    }
  };

  const startEditing = () =>
    status &&
    setDraft({
      model: status.model,
      base: status.basePrompt,
      styles: Object.fromEntries(status.styles.map((s) => [s.id, s.prompt])),
    });

  if (!status) {
    return (
      <main className="admin">
        <h1 className="admin__title">YS Fourcut 관리자</h1>
        <p role="status">{error ?? '호스트 상태를 읽는 중…'}</p>
      </main>
    );
  }

  const ready = status.enabled && status.keyPresent;
  return (
    <main className="admin">
      <header className="admin__header">
        <h1 className="admin__title">YS Fourcut 관리자</h1>
        <a className="btn btn--quiet" href="#">
          손님 화면으로
        </a>
      </header>
      {error && (
        <p className="admin__error" role="alert">
          {error}
        </p>
      )}

      <div className="admin__grid">
        <TicketPanel title="상태">
          <dl className="admin__facts">
            <dt>프린터</dt>
            <dd>
              {status.profileName}{' '}
              <StatusBadge tone={status.printerMode === 'physical' ? 'ok' : 'virtual'}>
                {status.printerMode === 'physical' ? '실물' : '가상'}
              </StatusBadge>
            </dd>
            {status.fakePrinterAvailable && (
              <>
                <dt>가짜 프린터</dt>
                <dd>
                  <label className="admin__switch">
                    <input
                      type="checkbox"
                      checked={status.fakePrinter}
                      disabled={saving}
                      onChange={(event) => void apply(() => api.saveAdminPrinter(event.target.checked))}
                    />{' '}
                    종이 대신 화면으로 출력
                  </label>{' '}
                  <Button variant="quiet" onClick={openPrinterWindow}>
                    프린터 창 열기
                  </Button>
                </dd>
              </>
            )}
            <dt>AI 변환</dt>
            <dd>
              <StatusBadge tone={ready ? 'ok' : 'warn'}>
                {!status.enabled ? '꺼짐' : status.keyPresent ? '사용 중' : '키 없음'}
              </StatusBadge>{' '}
              {status.provider === 'fake' ? '가짜 모델(원본 그대로 돌려줌, 시험용)' : 'OpenAI'}
            </dd>
            <dt>API 키</dt>
            <dd>
              {status.keyPresent ? '설정됨' : '없음'} · 키는 호스트를 켤 때 환경변수{' '}
              <code>OPENAI_API_KEY</code>로만 넣어요(화면·파일·로그에 남기지 않아요).
            </dd>
          </dl>
        </TicketPanel>

        <TicketPanel title="AI 그림체 변환">
          <label className="admin__switch">
            <input
              type="checkbox"
              checked={status.enabled}
              disabled={saving}
              onChange={(event) => void save({ enabled: event.target.checked })}
            />{' '}
            손님 화면에서 AI 그림체 고르기 허용
          </label>
          <p className="admin__hint">
            켜면 손님이 고른 그림체로 컷마다 사진을 OpenAI에 보내 흑백 일러스트로 바꿔요(컷당 1회 과금). 사진과 결과는
            메모리에만 두고 저장하지 않아요.
          </p>
          <div className="admin__row">
            <span>품질</span>
            {status.qualities.map((q) => (
              <Button
                key={q}
                size="md"
                variant={status.quality === q ? 'primary' : 'quiet'}
                disabled={saving}
                onClick={() => void save({ quality: q })}
              >
                {q}
              </Button>
            ))}
          </div>
          <p className="admin__hint">
            모델 <code>{status.model}</code> · 품질이 높을수록 느리고 비싸요.
          </p>
          <dl className="admin__facts">
            <dt>호출</dt>
            <dd>
              {status.usage.calls.toLocaleString()}회 (성공 {status.usage.succeeded.toLocaleString()} · 실패{' '}
              {status.usage.failed.toLocaleString()})
            </dd>
            <dt>토큰</dt>
            <dd>
              입력 {status.usage.inputTokens.toLocaleString()} · 출력 {status.usage.outputTokens.toLocaleString()}
            </dd>
            <dt>집계 시작</dt>
            <dd>
              {new Date(status.usage.since).toLocaleString()}{' '}
              <Button
                variant="quiet"
                disabled={saving}
                onClick={() => window.confirm('사용량을 0부터 다시 셀까요?') && void apply(api.resetAdminUsage)}
              >
                초기화
              </Button>
            </dd>
          </dl>
          <p className="admin__hint">가짜 모델 호출은 세지 않아요. 실제 요금은 OpenAI 대시보드에서 확인하세요.</p>
        </TicketPanel>
      </div>

      <TicketPanel title="그림체 실험실">
        <StyleLab
          styles={status.styles}
          ready={ready}
          disabledReason={!status.enabled ? 'AI 변환을 켜야 만들 수 있어요.' : 'API 키가 없어요.'}
          orientation={orientation}
          bleed={bleed}
        />
      </TicketPanel>

      <TicketPanel title="프롬프트">
        {draft ? (
          <form
            className="admin__prompts"
            onSubmit={(event) => {
              event.preventDefault();
              void save({ model: draft.model, basePrompt: draft.base, stylePrompts: draft.styles }).then(
                (ok) => ok && setDraft(null),
              );
            }}
          >
            <label>
              모델
              <input value={draft.model} onChange={(e) => setDraft({ ...draft, model: e.target.value })} />
            </label>
            <label>
              공통 프롬프트 (모든 그림체 앞에 붙어요)
              <textarea rows={7} value={draft.base} onChange={(e) => setDraft({ ...draft, base: e.target.value })} />
            </label>
            {status.styles.map((style) => (
              <label key={style.id}>
                {style.name}
                <textarea
                  rows={3}
                  value={draft.styles[style.id] ?? ''}
                  onChange={(e) => setDraft({ ...draft, styles: { ...draft.styles, [style.id]: e.target.value } })}
                />
                <button
                  type="button"
                  className="admin__link"
                  onClick={() => setDraft({ ...draft, styles: { ...draft.styles, [style.id]: style.defaultPrompt } })}
                >
                  기본값으로
                </button>
              </label>
            ))}
            <div className="admin__row">
              <Button variant="primary" type="submit" disabled={saving}>
                저장
              </Button>
              <Button
                variant="quiet"
                disabled={saving}
                onClick={() => setDraft({ ...draft, base: status.defaultBasePrompt })}
              >
                공통 프롬프트 기본값으로
              </Button>
              <Button variant="quiet" disabled={saving} onClick={() => setDraft(null)}>
                취소
              </Button>
            </div>
          </form>
        ) : (
          <>
            <p className="admin__hint">
              공통 프롬프트 뒤에 그림체 설명을 붙여 보내요. 기존 작품·캐릭터 이름은 넣지 않는 것을 권해요.
            </p>
            <ul className="admin__style-list">
              {status.styles.map((s) => (
                <li key={s.id}>
                  <strong>{s.name}</strong> {s.prompt === s.defaultPrompt ? '' : '(수정됨)'} — {s.summary}
                </li>
              ))}
            </ul>
            <Button onClick={startEditing}>프롬프트 편집</Button>
          </>
        )}
      </TicketPanel>

      <div className="admin__grid">
        <TicketPanel title="최근 AI 변환">
          {status.events.length === 0 ? (
            <p className="admin__hint">아직 없어요.</p>
          ) : (
            <table className="admin__table">
              <tbody>
                {status.events.map((e, i) => (
                  <tr key={i}>
                    <td>{time(e.at)}</td>
                    <td>{status.styles.find((s) => s.id === e.styleId)?.name ?? e.styleId}</td>
                    <td>{(e.elapsedMs / 1000).toFixed(1)}초</td>
                    <td>{e.tokens != null ? `${e.tokens.toLocaleString()} 토큰` : ''}</td>
                    <td>{e.ok ? '성공' : <span className="admin__bad">{e.error}</span>}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          )}
        </TicketPanel>
        <TicketPanel title="최근 출력 작업">
          {status.jobs.length === 0 ? (
            <p className="admin__hint">이번 실행에서는 아직 없어요.</p>
          ) : (
            <table className="admin__table">
              <tbody>
                {status.jobs.map((j) => (
                  <tr key={j.clientJobId}>
                    <td>{time(j.createdAt)}</td>
                    <td>
                      <code>{j.clientJobId.slice(0, 8)}</code>
                    </td>
                    <td>{j.state}</td>
                    <td className="admin__bad">{j.failureMessage ?? ''}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          )}
        </TicketPanel>
      </div>
    </main>
  );
}

type LabResult = { status: 'working' } | { status: 'done'; url: string; seconds: number } | { status: 'error'; message: string };

/** 사진 한 장으로 5종을 동시에 만들고, 고른 것을 한 장 출력한다. */
function StyleLab({
  styles,
  ready,
  disabledReason,
  orientation,
  bleed,
}: {
  styles: StyleView[];
  ready: boolean;
  disabledReason: string;
  orientation: StripOrientation;
  bleed: BleedModel;
}) {
  const [photo, setPhoto] = useState<string | null>(null);
  const [results, setResults] = useState<Record<string, LabResult>>({});
  const [chosen, setChosen] = useState<{ url: string; label: string } | null>(null);

  const camera = useCamera();
  const videoRef = useRef<HTMLVideoElement | null>(null);
  const [shooting, setShooting] = useState(false);

  const pick = (file: Blob | undefined) => {
    if (!file) return null;
    if (photo) URL.revokeObjectURL(photo);
    for (const r of Object.values(results)) if (r.status === 'done') URL.revokeObjectURL(r.url);
    setResults({});
    setChosen(null);
    const url = URL.createObjectURL(file);
    setPhoto(url);
    return url;
  };

  const closeCamera = () => {
    camera.stop();
    setShooting(false);
  };

  // 웹캠 한 장 → 바로 전 그림체 변환. 부스와 같은 4:3·좌우 반전으로 찍는다.
  const snap = () => {
    const canvas = videoRef.current && drawFrame(videoRef.current, true);
    if (!canvas) return;
    canvas.toBlob((blob) => {
      const url = pick(blob ?? undefined);
      closeCamera();
      if (url && ready) run(undefined, url);
    }, 'image/jpeg', 0.92);
  };

  const run = (only?: string, source = photo) => {
    if (!source) return;
    for (const style of styles.filter((s) => !only || s.id === only)) {
      const started = performance.now();
      setResults((r) => ({ ...r, [style.id]: { status: 'working' } }));
      stylizePhoto(source, style.id).then(
        (url) =>
          setResults((r) => ({
            ...r,
            [style.id]: { status: 'done', url, seconds: (performance.now() - started) / 1000 },
          })),
        (e) => setResults((r) => ({ ...r, [style.id]: { status: 'error', message: stylizeErrorMessage(e) } })),
      );
    }
  };

  const busy = Object.values(results).some((r) => r.status === 'working');
  return (
    <div className="lab">
      <div className="admin__row">
        <label className="btn btn--quiet">
          사진 고르기
          <input type="file" accept="image/*" hidden onChange={(e) => pick(e.target.files?.[0])} />
        </label>
        <Button
          variant="quiet"
          disabled={busy}
          onClick={() => {
            setShooting(true);
            void camera.start();
          }}
        >
          카메라로 찍기
        </Button>
        <Button variant="primary" disabled={!photo || !ready || busy} onClick={() => run()}>
          {busy ? '만드는 중…' : `${styles.length}종 모두 만들기`}
        </Button>
        {!ready && <span className="admin__hint">{disabledReason}</span>}
      </div>
      {shooting && (
        <div className="lab__camera">
          <div className="booth-flow__camera-frame">
            <CameraPreview
              videoRef={videoRef}
              stream={camera.stream}
              status={camera.status}
              error={camera.error}
              mirrored
              onRetry={() => void camera.start()}
            />
          </div>
          <div className="admin__row">
            <Button variant="primary" disabled={camera.status !== 'ready'} onClick={snap}>
              {ready ? '찍고 바로 변환' : '찍기'}
            </Button>
            <Button variant="quiet" onClick={closeCamera}>
              닫기
            </Button>
          </div>
        </div>
      )}
      {photo && (
        <div className="lab__grid">
          <figure className="lab__card">
            <img src={photo} alt="원본 사진" />
            <figcaption>
              원본
              <Button size="md" onClick={() => setChosen({ url: photo, label: '원본 사진' })}>
                이걸로 출력
              </Button>
            </figcaption>
          </figure>
          {styles.map((style) => {
            const r = results[style.id];
            return (
              <figure key={style.id} className="lab__card">
                {r?.status === 'done' ? (
                  <img src={r.url} alt={`${style.name} 결과`} />
                ) : (
                  <div className="lab__empty">
                    {r?.status === 'working' ? 'AI가 그리는 중…' : r?.status === 'error' ? r.message : '아직 안 만들었어요'}
                  </div>
                )}
                <figcaption>
                  {style.name}
                  {r?.status === 'done' && ` · ${r.seconds.toFixed(0)}초`}
                  {r?.status === 'done' ? (
                    <Button size="md" onClick={() => setChosen({ url: r.url, label: style.name })}>
                      이걸로 출력
                    </Button>
                  ) : (
                    <Button size="md" variant="quiet" disabled={!ready || r?.status === 'working'} onClick={() => run(style.id)}>
                      만들기
                    </Button>
                  )}
                </figcaption>
              </figure>
            );
          })}
        </div>
      )}
      {chosen && <LabPrint key={chosen.url} url={chosen.url} label={chosen.label} orientation={orientation} bleed={bleed} />}
    </div>
  );
}

/** 고른 이미지 한 장을 손님 화면과 같은 합성(데모 한 장 배치)으로 만들어 출력한다. */
function LabPrint({
  url,
  label,
  orientation,
  bleed,
}: {
  url: string;
  label: string;
  orientation: StripOrientation;
  bleed: BleedModel;
}) {
  const printer = usePrinterProfile(0);
  const print = usePrintJob();
  const [sessionDate] = useState(() => new Date().toLocaleDateString('sv-SE'));
  const strip = useStripComposition({
    photoUrls: [url],
    frame: 'basic',
    orientation,
    brightness: 0,
    contrast: 0,
    bleed: printer.paper?.printerMode === 'physical' ? bleed : null,
    caption: '',
    dither: DEFAULT_DITHER_METHOD,
    sessionDate,
    contentWidthDots: printer.paper?.contentWidthDots ?? null,
    limits: printer.paper?.limits ?? null,
    profileRevision: printer.paper?.revision ?? null,
  });

  const composition = strip.composition;
  const paper = printer.paper;
  const phase = print.state.phase;
  return (
    <div className="lab__print">
      <div className="lab__print-preview">
        {composition ? (
          <img src={composition.simulatedUrl ?? composition.previewUrl} alt={`${label} 인쇄 미리보기`} />
        ) : (
          <p>{strip.error?.message ?? printer.error ?? '인쇄 미리보기를 만드는 중…'}</p>
        )}
      </div>
      <div>
        <p>
          <strong>{label}</strong> 인쇄 미리보기 (종이에 나올 흑백)
        </p>
        <Button
          variant="primary"
          disabled={!composition || !paper || strip.isComposing || print.isPrinting}
          onClick={() =>
            composition &&
            paper &&
            print.start({
              clientJobId: crypto.randomUUID(),
              profileId: paper.profileId,
              profileRevision: paper.revision,
              bitmap: toPrintJobBitmap(composition.bitmap),
            })
          }
        >
          {print.isPrinting ? '보내는 중…' : paper?.printerMode === 'physical' ? '프린터로 출력' : '가상 출력'}
        </Button>
        {phase !== 'idle' && (
          <p className="admin__hint" role="status">
            {print.state.status ? `서버 상태: ${print.state.status.state}` : `진행: ${phase}`}
            {print.state.failure ? ` · ${print.state.failure.message}` : ''}
          </p>
        )}
      </div>
    </div>
  );
}
