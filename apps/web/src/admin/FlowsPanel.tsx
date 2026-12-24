import { DEFAULT_DITHER_METHOD, type BleedModel, type DitherMethod, type FrameStyle, type StripOrientation } from '@ysfourcut/imaging';
import { useCallback, useEffect, useRef, useState } from 'react';
import { ApiError, api, fetchAdminArtifactUrl, fetchArchiveUrl, flowReport } from '../api/client';
import type { AdminFlowView, FlowComposeSettings, FlowCut, StyleView } from '../api/contract';
import { usePrinterProfile, type PrinterPaper } from '../booth/usePrinterProfile';
import { PhotoWorkerClient } from '../compose/photoWorkerClient';
import { toPrintJobBitmap } from '../compose/printJobBitmap';
import { composeStrip, type ComposedStrip } from '../compose/stripComposer';
import { Button } from '../ui/Button';
import { StatusBadge, TicketPanel, type BadgeTone } from '../ui/parts';
import { ArchiveImage } from './OpsPanels';

// 95번: 손님 한 회차를 촬영 → 컷별 AI → 합성 → 출력 순서로 보여 주고, 실패한 단계만 관리자가 다시 한다.
// AI 다시 = 서버가 보관함의 그 컷 사진으로 다시 변환(유료 1회). 합성·출력 다시 = 이 관리자 화면이 부스와 같은
// 합성 코드로 보관함 이미지를 다시 합성해 새 출력 작업을 만든다. 자동으로 다시 하는 것은 없다.

const clock = (iso: string) => new Date(iso).toLocaleTimeString('ko-KR', { hour12: false });
const errorText = (e: unknown, fallback: string) => (e instanceof ApiError ? e.message : fallback);
const archivePath = (img: { day: string; name: string }) => `/api/admin/archive/${img.day}/${encodeURIComponent(img.name)}`;

type StepState = { tone: BadgeTone; text: string };

/** 회차 한 줄 요약: 단계마다 상태 하나. 문제 있는 첫 단계가 어디인지 바로 보이게. */
function summarize(view: AdminFlowView): { shot: StepState; ai: StepState; compose: StepState; print: StepState } {
  const { flow, prints } = view;
  const cuts = Object.values(flow.cuts);
  const want = flow.composeSettings?.cutCount ?? (cuts.length > 1 ? 4 : cuts.length);
  const shots = cuts.filter((c) => c.photo).length;
  const aiCuts = cuts.filter((c) => c.aiStatus);
  const aiBad = aiCuts.filter((c) => c.aiStatus === 'error').length;
  const aiOk = aiCuts.filter((c) => c.aiStatus === 'ok').length;
  const last = prints.at(-1);
  return {
    shot: { tone: shots >= want && want > 0 ? 'ok' : 'neutral', text: `촬영 ${shots}/${want || '?'}` },
    ai:
      aiCuts.length === 0
        ? { tone: 'neutral', text: flow.composeSettings && !flow.composeSettings.artStyle ? 'AI 안 씀' : 'AI -' }
        : {
            tone: aiBad ? 'danger' : aiOk === aiCuts.length ? 'ok' : 'warn',
            text: `AI ${aiCuts[0].aiStyle ?? ''} ${aiOk}/${aiCuts.length}${aiBad ? ` · 실패 ${aiBad}` : ''}`,
          },
    compose:
      flow.composeStatus === 'error'
        ? { tone: 'danger', text: '합성 실패' }
        : flow.composeStatus === 'ok'
          ? { tone: 'ok', text: '합성' }
          : { tone: 'neutral', text: '합성 -' },
    print: !last
      ? { tone: 'neutral', text: '출력 -' }
      : {
          tone:
            last.state === 'rendered' || last.state === 'submitted'
              ? 'ok'
              : last.state === 'outcome_unknown'
                ? 'warn'
                : last.state && /fail/.test(last.state)
                  ? 'danger'
                  : 'neutral',
          text: `출력 ${last.state ?? '기록 없음(재시작)'}${prints.length > 1 ? ` ·${prints.length}번` : ''}`,
        },
  };
}

export function FlowsPanel({ styles, fakePrinter }: { styles: StyleView[]; fakePrinter: boolean }) {
  const [views, setViews] = useState<AdminFlowView[] | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [open, setOpen] = useState<string | null>(null);
  const [onlyProblems, setOnlyProblems] = useState(false);

  const refresh = useCallback(async () => {
    try {
      setViews(await api.adminFlows());
      setError(null);
    } catch (e) {
      setError(errorText(e, '회차 기록을 읽지 못했어요.'));
    }
  }, []);
  useEffect(() => {
    let alive = true;
    const tick = () => alive && document.visibilityState === 'visible' && void refresh();
    tick();
    const timer = window.setInterval(tick, 2000);
    return () => {
      alive = false;
      window.clearInterval(timer);
    };
  }, [refresh]);

  const shown = (views ?? []).filter((v) => {
    if (!onlyProblems) return true;
    const s = summarize(v);
    return [s.ai, s.compose, s.print].some((x) => x.tone === 'danger' || x.tone === 'warn');
  });

  return (
    <TicketPanel title="손님 회차 — 촬영 → AI → 합성 → 출력">
      <div className="admin__row">
        <label>
          <input type="checkbox" checked={onlyProblems} onChange={(e) => setOnlyProblems(e.target.checked)} /> 문제
          있는 회차만
        </label>
        <span className="admin__hint">줄을 누르면 단계별 이미지·오류와 다시 하기 버튼이 나와요.</span>
      </div>
      {error && <p className="admin__bad">{error}</p>}
      {shown.length === 0 ? (
        <p className="admin__hint">아직 회차가 없어요. 부스에서 찍으면 여기 생겨요.</p>
      ) : (
        <div className="flows">
          {shown.map((v) => {
            const s = summarize(v);
            const isOpen = open === v.flow.id;
            return (
              <div key={v.flow.id} className={`flows__item${isOpen ? ' flows__item--open' : ''}`}>
                <button className="flows__row" onClick={() => setOpen(isOpen ? null : v.flow.id)}>
                  <span className="flows__time">{clock(v.flow.createdAt)}</span>
                  <code>{v.flow.id}</code>
                  {[s.shot, s.ai, s.compose, s.print].map((step, i) => (
                    <span key={i} className="flows__step">
                      {i > 0 && <span className="flows__arrow">→</span>}
                      <StatusBadge tone={step.tone}>{step.text}</StatusBadge>
                    </span>
                  ))}
                </button>
                {isOpen && <FlowDetail view={v} styles={styles} fakePrinter={fakePrinter} onChanged={() => void refresh()} />}
              </div>
            );
          })}
        </div>
      )}
    </TicketPanel>
  );
}

function FlowDetail({
  view,
  styles,
  fakePrinter,
  onChanged,
}: {
  view: AdminFlowView;
  styles: StyleView[];
  fakePrinter: boolean;
  onChanged: () => void;
}) {
  const { flow } = view;
  const printer = usePrinterProfile(0);
  const settings = flow.composeSettings;
  const cutNumbers = Object.keys(flow.cuts)
    .map(Number)
    .sort((a, b) => a - b);
  const cutCount = settings?.cutCount ?? cutNumbers.length;
  // 기본 그림체는 실제 있는 것 중에서만(예전 회차가 쓴 값이 지금 없는 그림체일 수 있다).
  const known = (id: string | null | undefined) => (id && styles.some((s) => s.id === id) ? id : null);
  const [style, setStyle] = useState(
    known(settings?.artStyle) ?? known(Object.values(flow.cuts).find((c) => c.aiStyle)?.aiStyle) ?? styles[0]?.id ?? '',
  );
  const [cutErrors, setCutErrors] = useState<Record<number, string>>({});
  const [busyCuts, setBusyCuts] = useState<ReadonlySet<number>>(new Set());
  const [message, setMessage] = useState<string | null>(null);

  // 확인은 한 번, 여러 컷은 동시에. 누른 컷은 결과가 올 때까지 스피너와 경과 시간을 보여 준다.
  const redoAi = async (cuts: number[]) => {
    const what = cuts.length === 1 ? `${cuts[0]}컷을` : `${cuts.length}개 컷을`;
    if (!window.confirm(`${what} '${style}' 그림체로 다시 변환할까요? (OpenAI 유료 ${cuts.length}회)`)) return;
    setBusyCuts((s) => new Set([...s, ...cuts]));
    setCutErrors((m) => Object.fromEntries(Object.entries(m).filter(([k]) => !cuts.includes(Number(k)))));
    onChanged();
    const results = await Promise.all(
      cuts.map((cut) =>
        api.adminFlowStylize(flow.id, cut, style).then(
          () => `${cut}컷 완료`,
          (e: unknown) => {
            const reason = errorText(e, '다시 만들지 못했어요.');
            setCutErrors((m) => ({ ...m, [cut]: reason }));
            return `${cut}컷 실패: ${reason}`;
          },
        ),
      ),
    );
    setBusyCuts((s) => new Set([...s].filter((n) => !cuts.includes(n))));
    setMessage(results.join(' · '));
    onChanged();
  };

  const failedCuts = cutNumbers.filter((n) => n <= cutCount && flow.cuts[n].aiStatus === 'error');

  return (
    <div className="flows__detail">
      <h4>1. 촬영 · 2. AI 변환</h4>
      <div className="admin__row">
        <span>그림체</span>
        <select value={style} onChange={(e) => setStyle(e.target.value)}>
          {styles.map((s) => (
            <option key={s.id} value={s.id}>
              {s.name}
            </option>
          ))}
        </select>
        {failedCuts.length > 0 && (
          <Button
            variant="primary"
            disabled={failedCuts.some((n) => busyCuts.has(n))}
            onClick={() => void redoAi(failedCuts)}
          >
            실패한 컷 {failedCuts.length}개 AI 다시
          </Button>
        )}
      </div>
      <div className="flows__cuts">
        {cutNumbers.map((n) => (
          <CutCard key={n} n={n} cut={flow.cuts[n]} used={n <= cutCount} busy={busyCuts.has(n)} requestError={cutErrors[n]} onRedo={() => void redoAi([n])} />
        ))}
      </div>
      {message && <p className="admin__hint">{message}</p>}

      <h4>3. 합성 · 4. 출력</h4>
      {flow.composeError && <p className="admin__bad">합성 오류: {flow.composeError}</p>}
      <p className="admin__hint">
        {settings
          ? `부스 설정: 틀 ${settings.frame} · ${settings.orientation === 'landscape' ? '가로' : '세로'} · ${settings.cutCount}컷 · 밝기 ${settings.brightness} · 대비 ${settings.contrast} · 그림체 ${settings.artStyle ?? '없음'}${settings.caption ? ` · 문구 "${settings.caption}"` : ''}`
          : '부스가 출력 전에 멈춰서 합성 설정이 없어요. 기본 설정으로 합성해요.'}
      </p>
      <Recompose view={view} paper={printer.paper} fakePrinter={fakePrinter} onPrinted={onChanged} />

      {view.prints.length > 0 && (
        <table className="admin__table">
          <tbody>
            {view.prints.map((p) => (
              <PrintRow key={p.jobId} flowId={flow.id} print={p} onChanged={onChanged} />
            ))}
          </tbody>
        </table>
      )}

      <h4>기록</h4>
      <ol className="admin__timeline">
        {flow.events.map((e, i) => (
          <li key={i} className={e.level === 'error' ? 'admin__bad' : undefined}>
            {clock(e.at)} <b>{e.step}</b> {e.text}
            {e.byAdmin && ' (관리자)'}
          </li>
        ))}
      </ol>
    </div>
  );
}

/** 붙은 순간부터 초를 센다. 진행 중 표시가 사라지면 같이 사라진다. */
function Working({ label }: { label: string }) {
  const [seconds, setSeconds] = useState(0);
  useEffect(() => {
    const timer = window.setInterval(() => setSeconds((s) => s + 1), 1000);
    return () => window.clearInterval(timer);
  }, []);
  return (
    <div className="flows__working" role="status">
      <span className="flows__spinner" aria-hidden="true" />
      <span>
        {label} {seconds}초
      </span>
      <span className="admin__hint">보통 15~30초</span>
    </div>
  );
}

function CutCard({
  n,
  cut,
  used,
  busy,
  requestError,
  onRedo,
}: {
  n: number;
  cut: FlowCut;
  used: boolean;
  busy: boolean;
  requestError?: string;
  onRedo: () => void;
}) {
  // 이 화면에서 눌렀거나(busy), 다른 화면(부스)에서 진행 중이면(working) 스피너.
  const working = busy || cut.aiStatus === 'working';
  return (
    <figure className={`flows__cut${used ? '' : ' flows__cut--unused'}`}>
      <figcaption>
        <b>{n}컷</b>
        {!used && ' (출력에 안 씀)'}
      </figcaption>
      <div className="flows__pair">
        {cut.photo ? <ArchiveImage url={archivePath(cut.photo)} alt={`${n}컷 원본`} /> : <div className="admin__archive-bitmap">원본 없음</div>}
        {working ? (
          <Working label="그리는 중" />
        ) : cut.aiOut && cut.aiStatus !== 'error' ? (
          <ArchiveImage url={archivePath(cut.aiOut)} alt={`${n}컷 AI`} />
        ) : (
          <div className={`admin__archive-bitmap${cut.aiStatus === 'error' ? ' flows__fail' : ''}`}>
            {cut.aiStatus === 'error' ? 'AI 실패' : 'AI 없음'}
          </div>
        )}
      </div>
      <p className="admin__hint">
        {cut.aiStatus
          ? `${cut.aiStyle} · ${cut.aiStatus}${cut.aiSeconds != null ? ` · ${cut.aiSeconds}초` : ''} · ${cut.aiTries}번째${cut.aiByAdmin ? ' (관리자)' : ''}`
          : ''}
      </p>
      {cut.aiError && !working && <p className="admin__bad">{cut.aiError}</p>}
      {requestError && !working && <p className="admin__bad">다시 하기 거부: {requestError}</p>}
      <button className="admin__link" disabled={working || !cut.photo} onClick={onRedo}>
        {working ? '변환 중…' : '이 컷 AI 다시'}
      </button>
    </figure>
  );
}

type Recomposed = { strip: ComposedStrip; useAi: boolean };

/** 보관함 이미지로 부스와 같은 합성을 다시 하고, 미리보기를 확인한 뒤 새 출력 작업을 만든다. */
function Recompose({
  view,
  paper,
  fakePrinter,
  onPrinted,
}: {
  view: AdminFlowView;
  paper: PrinterPaper | null;
  fakePrinter: boolean;
  onPrinted: () => void;
}) {
  const toPaper = paper?.printerMode === 'physical' && !fakePrinter;
  const { flow } = view;
  const settings = flow.composeSettings;
  const cutNumbers = Object.keys(flow.cuts)
    .map(Number)
    .sort((a, b) => a - b);
  const cutCount = settings?.cutCount ?? (cutNumbers.length >= 4 ? 4 : 1);
  const used = Array.from({ length: cutCount }, (_, i) => flow.cuts[i + 1]);
  const hasAi = (c: FlowCut | undefined) => Boolean(c?.aiStatus === 'ok' && c.aiOut);
  const photosReady = used.every((c) => c?.photo);
  // AI 그림이 한 컷이라도 있으면 고를 수 있다. AI가 실패한 컷은 빼고 나머지로만 합성한다(예: 3컷).
  const aiMissing = used.filter((c) => !hasAi(c)).length;
  const aiReady = aiMissing < used.length;
  const [useAi, setUseAi] = useState<boolean>(Boolean(settings?.artStyle) && aiReady);
  const [result, setResult] = useState<Recomposed | null>(null);
  const [busy, setBusy] = useState(false);
  const [message, setMessage] = useState<string | null>(null);
  const resultRef = useRef<Recomposed | null>(null);
  useEffect(() => () => {
    if (resultRef.current) URL.revokeObjectURL(resultRef.current.strip.previewUrl);
  }, []);

  const compose = async () => {
    if (!paper) return;
    setBusy(true);
    setMessage(null);
    const urls: string[] = [];
    const worker = new PhotoWorkerClient();
    try {
      const chosen = useAi ? used.filter(hasAi) : used;
      for (const c of chosen) urls.push(await fetchArchiveUrl(...pick(c, useAi)));
      const s = settings ?? fallbackSettings(cutCount);
      const strip = await composeStrip(
        {
          revision: 1,
          photoUrls: urls,
          frame: s.frame as FrameStyle,
          orientation: s.orientation as StripOrientation,
          cutCount: chosen.length,
          brightness: s.brightness,
          contrast: s.contrast,
          bleed: paper.printerMode === 'physical' ? ((s.bleed as BleedModel | null) ?? null) : null,
          caption: s.caption,
          dither: s.dither as DitherMethod,
          sessionDate: s.sessionDate,
          contentWidthDots: paper.contentWidthDots,
          limits: paper.limits,
        },
        worker,
      );
      if (strip.simulatedUrl) URL.revokeObjectURL(strip.simulatedUrl);
      if (resultRef.current) URL.revokeObjectURL(resultRef.current.strip.previewUrl);
      resultRef.current = { strip, useAi };
      setResult(resultRef.current);
    } catch (e) {
      setMessage(e instanceof Error ? `합성 실패: ${e.message}` : '합성하지 못했어요.');
    } finally {
      worker.terminate();
      urls.forEach((u) => URL.revokeObjectURL(u));
      setBusy(false);
    }
  };

  const print = async () => {
    if (!result || !paper) return;
    if (toPaper && !window.confirm('실물 프린터로 종이를 출력할까요?')) return;
    setBusy(true);
    const clientJobId = crypto.randomUUID();
    try {
      await api.submitPrintJob({
        schemaVersion: 1,
        clientJobId,
        profileId: paper.profileId,
        profileRevision: paper.revision,
        bitmap: toPrintJobBitmap(result.strip.bitmap),
      });
      // 기록 실패는 출력 실패가 아니다(접수는 됐다). 기다리지 않아야 '실패'로 보고 또 누르는 일이 없다.
      flowReport(flow.id, {
        step: 'print',
        status: 'info',
        message: `관리자 다시 합성·출력 ${clientJobId.slice(0, 8)} (${result.useAi ? 'AI 그림' : '원본 사진'})`,
        jobId: clientJobId,
        byAdmin: true,
      });
      setMessage(`출력 작업 ${clientJobId.slice(0, 8)}을 접수했어요.${toPaper ? '' : ' 가짜 프린터 창에 나와요.'}`);
      onPrinted();
    } catch (e) {
      setMessage(errorText(e, '출력을 접수하지 못했어요.'));
    } finally {
      setBusy(false);
    }
  };

  return (
    <div className="flows__recompose">
      <div className="admin__row">
        <label>
          <input type="radio" checked={useAi} disabled={!aiReady} onChange={() => setUseAi(true)} /> AI 그림으로
          {!aiReady && ' (AI 그림이 한 컷도 없어요)'}
          {aiReady && aiMissing > 0 && ` (실패한 ${aiMissing}컷은 빼고 ${used.length - aiMissing}컷으로)`}
        </label>
        <label>
          <input type="radio" checked={!useAi} disabled={!photosReady} onChange={() => setUseAi(false)} /> 원본 사진으로
        </label>
        <Button variant="quiet" disabled={busy || !paper || !(useAi ? aiReady : photosReady)} onClick={() => void compose()}>
          다시 합성(미리보기)
        </Button>
        {result && (
          <Button variant="primary" disabled={busy} onClick={() => void print()}>
            이걸로 출력 ({toPaper ? '종이' : '가짜 프린터 화면'})
          </Button>
        )}
      </div>
      {message && <p className="admin__hint">{message}</p>}
      {result && <img className="flows__preview" src={result.strip.previewUrl} alt="다시 합성한 네컷" />}
    </div>
  );
}

function pick(cut: FlowCut | undefined, useAi: boolean): [string, string] {
  const img = useAi ? cut?.aiOut : cut?.photo;
  if (!img) throw new Error('보관함에 이미지가 없어요.');
  return [img.day, img.name];
}

function fallbackSettings(cutCount: number): FlowComposeSettings {
  const now = new Date();
  const pad = (v: number) => String(v).padStart(2, '0');
  return {
    frame: 'basic',
    orientation: 'portrait',
    brightness: 0,
    contrast: 0,
    caption: '',
    dither: DEFAULT_DITHER_METHOD,
    sessionDate: `${now.getFullYear()}-${pad(now.getMonth() + 1)}-${pad(now.getDate())}`,
    bleed: null,
    artStyle: null,
    cutCount,
  };
}

function PrintRow({
  flowId,
  print,
  onChanged,
}: {
  flowId: string;
  print: AdminFlowView['prints'][number];
  onChanged: () => void;
}) {
  const [image, setImage] = useState<string | null>(null);
  const [message, setMessage] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  useEffect(() => () => {
    if (image) URL.revokeObjectURL(image);
  }, [image]);

  const reprint = async () => {
    if (busy) return; // 두 번 눌러 두 장 나오지 않게
    setBusy(true);
    try {
      const job = await api.adminReprint(print.jobId, 'current');
      flowReport(flowId, {
        step: 'print',
        status: 'info',
        message: `관리자 같은 비트맵 다시 출력 ${job.clientJobId.slice(0, 8)} ← ${print.jobId.slice(0, 8)}`,
        jobId: job.clientJobId,
        byAdmin: true,
      });
      setMessage(`새 작업 ${job.clientJobId.slice(0, 8)}을 접수했어요.`);
      onChanged();
    } catch (e) {
      setMessage(errorText(e, '다시 출력하지 못했어요.'));
    } finally {
      setBusy(false);
    }
  };

  const showImage = async () => {
    try {
      setImage(await fetchAdminArtifactUrl(print.jobId, 'appearance'));
    } catch (e) {
      setMessage(errorText(e, '결과 이미지가 없어요.'));
    }
  };

  return (
    <tr>
      <td>{clock(print.at)}</td>
      <td>
        <code>{print.jobId.slice(0, 8)}</code>
        {print.byAdmin && ' 관리자'}
      </td>
      <td>
        {print.state ?? '기록 없음(서버 재시작)'} <span className="admin__bad">{print.failureMessage ?? ''}</span>
        {message && <span className="admin__hint"> {message}</span>}
        {image && <img className="flows__preview" src={image} alt="출력 결과" />}
      </td>
      <td>
        <button className="admin__link" disabled={busy || !print.canReprint} onClick={() => void reprint()}>
          같은 비트맵 다시 출력
        </button>{' '}
        <button className="admin__link" onClick={() => void showImage()}>
          결과 보기
        </button>
      </td>
    </tr>
  );
}
