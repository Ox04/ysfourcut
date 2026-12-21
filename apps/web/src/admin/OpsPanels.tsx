import { useCallback, useEffect, useRef, useState } from 'react';
import { ApiError, api, fetchAdminArtifactUrl } from '../api/client';
import type {
  AdminJobDetail,
  AdminSessionView,
  ArchiveDay,
  ArchiveFile,
  ArtifactKind,
  OpsEntry,
  OpsLevel,
  RemoteCommandName,
  RemoteStateResponse,
  ReprintTarget,
} from '../api/contract';
import { Button } from '../ui/Button';
import { StatusBadge, TicketPanel, type BadgeTone } from '../ui/parts';
import { showAdminJobOnPrinter } from './printerChannel';

// 95번: 관리자 운영 패널. 부스 제어 · 출력 작업(상세·복구) · 운영 로그 · 세션 · 상황별 대처.
// 서버가 알려 준 것만 보여 주고, 복구는 관리자가 누를 때만 한다(자동 재출력 없음).

const clock = (iso: string) => new Date(iso).toLocaleTimeString('ko-KR', { hour12: false });
const since = (iso: string) => {
  const s = Math.max(0, Math.round((Date.now() - new Date(iso).getTime()) / 1000));
  return s < 60 ? `${s}초 전` : s < 3600 ? `${Math.floor(s / 60)}분 전` : `${Math.floor(s / 3600)}시간 전`;
};
const errorText = (e: unknown, fallback: string) => (e instanceof ApiError ? e.message : fallback);

/** 일정 간격으로 불러오기. 탭이 숨겨져 있으면 쉬었다가 돌아오면 바로 다시 읽는다. */
function usePoll<T>(load: () => Promise<T>, ms: number) {
  const [data, setData] = useState<T | null>(null);
  const [error, setError] = useState<string | null>(null);
  const loadRef = useRef(load);
  useEffect(() => {
    loadRef.current = load;
  });
  const refresh = useCallback(async () => {
    try {
      setData(await loadRef.current());
      setError(null);
    } catch (e) {
      setError(errorText(e, '호스트에 연결하지 못했어요.'));
    }
  }, []);
  useEffect(() => {
    void refresh();
    const timer = window.setInterval(() => document.visibilityState === 'visible' && void refresh(), ms);
    const onVisible = () => document.visibilityState === 'visible' && void refresh();
    document.addEventListener('visibilitychange', onVisible);
    return () => {
      window.clearInterval(timer);
      document.removeEventListener('visibilitychange', onVisible);
    };
  }, [ms, refresh]);
  return { data, error, refresh };
}

// ---------------------------------------------------------------- 부스 제어

const STEP_TEXT: Record<string, string> = { start: '시작 화면', capture: '촬영 중', edit: '편집(출력 전)', result: '출력 결과' };

export function BoothControlPanel() {
  const { data, error } = usePoll<RemoteStateResponse>(api.remoteState, 1000);
  const [sent, setSent] = useState<string | null>(null);
  const state = data?.boothOnline ? data.state : null;

  const send = (command: RemoteCommandName, arg?: string) =>
    api.remoteSend(command, arg).then(
      () => setSent(`${command}${arg ? ` ${arg}` : ''} 보냄 (${clock(new Date().toISOString())})`),
      (e: unknown) => setSent(errorText(e, '명령을 보내지 못했어요.')),
    );

  return (
    <TicketPanel title="부스 제어">
      <dl className="admin__facts">
        <dt>부스 화면</dt>
        <dd>
          <StatusBadge tone={state ? 'ok' : 'warn'}>{state ? '연결됨' : '응답 없음'}</StatusBadge>{' '}
          {data?.updatedAt ? `마지막 신호 ${since(data.updatedAt)}` : '신호를 받은 적 없음'}
        </dd>
        {state && (
          <>
            <dt>단계</dt>
            <dd>
              {STEP_TEXT[state.step] ?? state.step}
              {state.step === 'capture' && ` · ${state.cut}/${state.cuts}컷 ${state.countdown ?? ''}`}
              {state.demo && ' · 한 장 모드'}
            </dd>
            <dt>상태</dt>
            <dd>
              카메라 {state.cameraReady ? '준비' : '꺼짐'} · 출력 {state.printReady ? '가능' : '불가'}
              {state.printing && ' · 출력 중'}
              {state.artStyle && ` · 그림체 ${state.artStyle}${state.artWorking ? '(변환 중)' : ''}`}
              {state.result && ` · 결과 ${state.result}`}
            </dd>
            {state.message && (
              <>
                <dt>안내</dt>
                <dd>{state.message}</dd>
              </>
            )}
          </>
        )}
      </dl>
      {error && <p className="admin__bad">{error}</p>}
      <div className="admin__row">
        <Button variant="quiet" disabled={!state || state.step !== 'start'} onClick={() => void send('start')}>
          네 컷 시작
        </Button>
        <Button variant="quiet" disabled={!state || state.step !== 'start'} onClick={() => void send('demo')}>
          한 장 찍기
        </Button>
        <Button variant="quiet" disabled={!state || !(state.step === 'edit' || state.step === 'result')} onClick={() => void send('print')}>
          출력/다시 출력
        </Button>
        <Button variant="quiet" disabled={!state || state.step !== 'edit'} onClick={() => void send('retake')}>
          다시 찍기
        </Button>
        <Button
          variant="quiet"
          disabled={!state || state.step === 'start' || state.printing}
          onClick={() => window.confirm('부스를 처음 화면으로 돌릴까요? 찍은 사진은 지워져요.') && void send('home')}
        >
          처음으로(강제)
        </Button>
      </div>
      <p className="admin__hint">
        {sent ?? '손님 화면 버튼과 같은 조건에서만 실행돼요. 부스 화면이 꺼져 있던 동안 누른 명령은 실행하지 않아요.'}
      </p>
    </TicketPanel>
  );
}

// ---------------------------------------------------------------- 출력 작업

const STATE_TONE: Record<string, BadgeTone> = {
  rendered: 'ok',
  submitted: 'ok',
  accepted: 'neutral',
  rendering: 'neutral',
  submitting: 'neutral',
  virtual_failed: 'danger',
  failed_before_submit: 'danger',
  outcome_unknown: 'warn',
};

const STATE_HELP: Record<string, string> = {
  failed_before_submit: '프린터에 아무것도 보내지 못했어요. 연결·전원·용지를 고친 뒤 "종이로 다시"를 누르세요.',
  outcome_unknown:
    '보내는 도중에 끊겼어요. 종이가 일부만 나왔을 수 있어요. 종이를 확인하고 안 나왔을 때만 "종이로 다시"를 누르세요(메모에 결과를 남겨 두세요).',
  virtual_failed: '서버에서 그림을 만들지 못했어요. 로그의 오류를 확인하고 "현재 설정으로 다시"를 눌러 보세요.',
};

export function JobsPanel({ onShowLogs }: { onShowLogs: (jobId: string) => void }) {
  const { data, error, refresh } = usePoll<AdminJobDetail[]>(api.adminJobs, 2000);
  const [open, setOpen] = useState<string | null>(null);

  return (
    <TicketPanel title="출력 작업 낱개 (테스트 인쇄 포함, 이번 실행 최근 32건)">
      {error && <p className="admin__bad">{error}</p>}
      {!data || data.length === 0 ? (
        <p className="admin__hint">이번 실행에서는 아직 없어요.</p>
      ) : (
        <table className="admin__table admin__jobs">
          <tbody>
            {data.map((j) => (
              <JobRow
                key={j.clientJobId}
                job={j}
                open={open === j.clientJobId}
                onToggle={() => setOpen(open === j.clientJobId ? null : j.clientJobId)}
                onChanged={() => void refresh()}
                onShowLogs={() => onShowLogs(j.clientJobId)}
              />
            ))}
          </tbody>
        </table>
      )}
      <p className="admin__hint">
        다시 출력은 같은 최종 흑백 비트맵으로 <b>새 작업 번호</b>를 만들어요. 15분이 지났거나 서버를 다시 켰으면 아래
        보관함의 &apos;비트맵&apos;에서 다시 출력하세요. 원본 컷·AI 결과도 보관함에 있어요.
      </p>
    </TicketPanel>
  );
}

function JobRow({
  job,
  open,
  onToggle,
  onChanged,
  onShowLogs,
}: {
  job: AdminJobDetail;
  open: boolean;
  onToggle: () => void;
  onChanged: () => void;
  onShowLogs: () => void;
}) {
  const took = (new Date(job.updatedAt).getTime() - new Date(job.createdAt).getTime()) / 1000;
  return (
    <>
      <tr className="admin__job-row" onClick={onToggle}>
        <td>{clock(job.createdAt)}</td>
        <td>
          <code>{job.clientJobId.slice(0, 8)}</code>
          {job.reprintOf && <span className="admin__hint"> ← {job.reprintOf.slice(0, 8)}</span>}
        </td>
        <td>
          {job.origin === 'admin' ? '관리자' : job.origin === 'test' ? '테스트' : '손님'} · {job.printerMode === 'physical' ? '종이' : '화면'}
        </td>
        <td>
          <StatusBadge tone={STATE_TONE[job.state] ?? 'neutral'}>{job.state}</StatusBadge> {took.toFixed(1)}초
        </td>
        <td className="admin__bad">{job.failureMessage ?? ''}</td>
        <td>{job.adminNote ? `📝 ${job.adminNote}` : ''}</td>
      </tr>
      {open && (
        <tr>
          <td colSpan={6}>
            <JobDetail job={job} onChanged={onChanged} onShowLogs={onShowLogs} />
          </td>
        </tr>
      )}
    </>
  );
}

function JobDetail({ job, onChanged, onShowLogs }: { job: AdminJobDetail; onChanged: () => void; onShowLogs: () => void }) {
  const [images, setImages] = useState<Partial<Record<ArtifactKind, string>>>({});
  const [imageError, setImageError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const [message, setMessage] = useState<string | null>(null);
  const [note, setNote] = useState(job.adminNote ?? '');
  const artifacts = job.artifacts.join(',');

  // 펼치면 서버 PNG를 받아 보여 주고, 접으면 Blob URL을 놓는다.
  useEffect(() => {
    let alive = true;
    const urls: string[] = [];
    for (const kind of artifacts ? (artifacts.split(',') as ArtifactKind[]) : []) {
      fetchAdminArtifactUrl(job.clientJobId, kind).then(
        (url) => {
          urls.push(url);
          if (alive) setImages((m) => ({ ...m, [kind]: url }));
          else URL.revokeObjectURL(url);
        },
        (e: unknown) => alive && setImageError(errorText(e, '이미지를 받지 못했어요.')),
      );
    }
    return () => {
      alive = false;
      urls.forEach((u) => URL.revokeObjectURL(u));
    };
  }, [job.clientJobId, artifacts]);

  const reprint = async (target: ReprintTarget) => {
    if (target === 'physical' && !window.confirm('실물 프린터로 종이를 한 장 더 뽑을까요?')) return;
    setBusy(true);
    try {
      const next = await api.adminReprint(job.clientJobId, target);
      setMessage(`새 작업 ${next.clientJobId.slice(0, 8)}을 접수했어요.`);
      void showAdminJobOnPrinter(next.clientJobId);
      onChanged();
    } catch (e) {
      setMessage(errorText(e, '다시 출력하지 못했어요.'));
    } finally {
      setBusy(false);
    }
  };

  const saveNote = async () => {
    try {
      await api.adminNote(job.clientJobId, note);
      setMessage('메모를 저장했어요.');
      onChanged();
    } catch (e) {
      setMessage(errorText(e, '메모를 저장하지 못했어요.'));
    }
  };

  return (
    <div className="admin__job-detail">
      {STATE_HELP[job.state] && <p className="admin__callout">{STATE_HELP[job.state]}</p>}
      <dl className="admin__facts">
        <dt>작업 번호</dt>
        <dd>
          <code>{job.clientJobId}</code>
        </dd>
        <dt>세션</dt>
        <dd>
          <code>{job.session}</code>
        </dd>
        <dt>프로필</dt>
        <dd>
          {job.profileId}@{job.profileRevision}
        </dd>
        <dt>비트맵</dt>
        <dd>
          {job.widthDots ? `${job.widthDots}×${job.heightDots} dot · ${clock(job.bitmapExpiresAt)}에 메모리에서 지움` : '보관 시간이 지나 지웠어요(다시 출력 불가)'}
        </dd>
        {job.failureCode && (
          <>
            <dt>오류 코드</dt>
            <dd>
              <code>{job.failureCode}</code>
            </dd>
          </>
        )}
      </dl>
      <ol className="admin__timeline">
        {job.history.map((h, i) => (
          <li key={i} className={h.code ? 'admin__bad' : undefined}>
            {clock(h.at)} <b>{h.state}</b>
            {h.code && ` · ${h.code}`}
            {h.message && ` · ${h.message}`}
          </li>
        ))}
      </ol>
      <div className="admin__row">
        <Button variant="primary" disabled={busy || !job.canReprint} onClick={() => void reprint('current')}>
          현재 설정으로 다시
        </Button>
        <Button variant="quiet" disabled={busy || !job.canReprint} onClick={() => void reprint('physical')}>
          종이로 다시
        </Button>
        <Button variant="quiet" disabled={busy || !job.canReprint} onClick={() => void reprint('virtual')}>
          화면으로 다시 그리기(이미지 복구)
        </Button>
        <Button variant="quiet" onClick={onShowLogs}>
          이 작업 로그
        </Button>
      </div>
      <div className="admin__row">
        <input
          className="admin__input"
          value={note}
          maxLength={200}
          placeholder="메모: 예) 종이 정상 출력 확인 / 안 나와서 다시 뽑음"
          onChange={(e) => setNote(e.target.value)}
        />
        <Button variant="quiet" onClick={() => void saveNote()}>
          메모 저장
        </Button>
      </div>
      {message && <p className="admin__hint">{message}</p>}
      {imageError && <p className="admin__hint">{imageError}</p>}
      <div className="admin__job-images">
        {(['content', 'paper', 'appearance'] as const).map((kind) =>
          images[kind] ? (
            <figure key={kind}>
              <img src={images[kind]} alt={`${kind} 이미지`} />
              <figcaption>
                {kind}{' '}
                <a href={images[kind]} download={`ysfourcut-${job.clientJobId.slice(0, 8)}-${kind}.png`}>
                  내려받기
                </a>
              </figcaption>
            </figure>
          ) : null,
        )}
      </div>
    </div>
  );
}

// ---------------------------------------------------------------- 운영 로그

const AREAS = ['print', 'stylize', 'remote', 'booth', 'session', 'admin', 'api', 'web:camera', 'web:capture', 'web:compose', 'web:print', 'web:printer', 'web:stylize', 'web:screen'];

export function LogPanel({ jobFilter, onClearJob }: { jobFilter: string | null; onClearJob: () => void }) {
  const [level, setLevel] = useState<OpsLevel | ''>('');
  const [area, setArea] = useState('');
  const [text, setText] = useState('');
  const [paused, setPaused] = useState(false);
  const filterKey = `${level}|${area}|${jobFilter ?? ''}|${paused}`;
  const [log, setLog] = useState<{ key: string; entries: OpsEntry[] }>({ key: '', entries: [] });
  const [error, setError] = useState<string | null>(null);
  const [open, setOpen] = useState<number | null>(null);

  // 필터가 바뀌면 처음부터, 아니면 새 항목만 이어 받는다.
  useEffect(() => {
    let last = 0;
    let alive = true;
    const load = async () => {
      if (paused || document.visibilityState !== 'visible') return;
      try {
        const res = await api.adminLogs({ after: last, level: level || undefined, area, job: jobFilter ?? undefined, limit: 500 });
        if (!alive) return;
        const first = last === 0;
        last = res.last;
        setLog((old) => ({
          key: filterKey,
          entries: first || old.key !== filterKey ? res.entries : [...res.entries, ...old.entries].slice(0, 1000),
        }));
        setError(null);
      } catch (e) {
        if (alive) setError(errorText(e, '로그를 읽지 못했어요.'));
      }
    };
    void load();
    const timer = window.setInterval(() => void load(), 1500);
    return () => {
      alive = false;
      window.clearInterval(timer);
    };
  }, [level, area, jobFilter, paused, filterKey]);

  const entries = log.key === filterKey ? log.entries : [];
  const shown = text ? entries.filter((e) => `${e.message} ${e.detail ?? ''} ${e.job ?? ''}`.includes(text)) : entries;
  const download = () => {
    const blob = new Blob([shown.map((e) => JSON.stringify(e)).join('\n')], { type: 'application/x-ndjson' });
    const url = URL.createObjectURL(blob);
    const a = document.createElement('a');
    a.href = url;
    a.download = `ysfourcut-ops-${new Date().toISOString().slice(0, 19).replace(/[:T]/g, '-')}.jsonl`;
    a.click();
    URL.revokeObjectURL(url);
  };

  return (
    <TicketPanel title="운영 로그">
      <div className="admin__row">
        <select value={level} onChange={(e) => setLevel(e.target.value as OpsLevel | '')}>
          <option value="">전체</option>
          <option value="warn">경고 이상</option>
          <option value="error">오류만</option>
        </select>
        <select value={area} onChange={(e) => setArea(e.target.value)}>
          <option value="">모든 영역</option>
          {AREAS.map((a) => (
            <option key={a} value={a}>
              {a}
            </option>
          ))}
        </select>
        <input className="admin__input" value={text} placeholder="문구 검색" onChange={(e) => setText(e.target.value)} />
        {jobFilter && (
          <Button variant="quiet" onClick={onClearJob}>
            작업 {jobFilter.slice(0, 8)} 필터 해제
          </Button>
        )}
        <Button variant="quiet" onClick={() => setPaused(!paused)}>
          {paused ? '다시 받기' : '멈추기'}
        </Button>
        <Button variant="quiet" onClick={download}>
          보이는 로그 내려받기
        </Button>
      </div>
      {error && <p className="admin__bad">{error}</p>}
      <div className="admin__log">
        {shown.length === 0 ? (
          <p className="admin__hint">조건에 맞는 로그가 없어요.</p>
        ) : (
          shown.map((e) => (
            <div
              key={e.seq}
              className={`admin__log-line admin__log-line--${e.level}`}
              onClick={() => setOpen(open === e.seq ? null : e.seq)}
            >
              <span className="admin__log-time">{clock(e.at)}</span>
              <span className="admin__log-area">{e.area}</span>
              <span className="admin__log-msg">
                {e.message}
                {e.job && <code> {e.job.slice(0, 8)}</code>}
                {e.session && <span className="admin__hint"> · 세션 {e.session}</span>}
              </span>
              {open === e.seq && e.detail && <pre className="admin__log-detail">{e.detail}</pre>}
            </div>
          ))
        )}
      </div>
      <p className="admin__hint">
        최근 1000건은 화면에, 전체는 서버의 <code>ops-log.jsonl</code>(2MB마다 교체)에 남아요. 사진·이미지·API 키는 적지
        않아요.
      </p>
    </TicketPanel>
  );
}

// ---------------------------------------------------------------- 세션

export function SessionsPanel() {
  const { data, error } = usePoll<AdminSessionView[]>(api.adminSessions, 5000);
  return (
    <TicketPanel title="연결된 화면(세션)">
      {error && <p className="admin__bad">{error}</p>}
      <table className="admin__table">
        <tbody>
          {(data ?? []).map((s) => (
            <tr key={s.session}>
              <td>
                <code>{s.session}</code>
              </td>
              <td>연결 {clock(s.createdAt)}</td>
              <td>마지막 {since(s.lastSeen)}</td>
              <td>작업 {s.jobs}</td>
              <td>서버 이미지 {s.artifacts}</td>
            </tr>
          ))}
        </tbody>
      </table>
      <p className="admin__hint">브라우저(기기)마다 하나예요. 같은 브라우저의 부스·관리자 탭은 한 세션을 같이 써요. 12시간 쓰지 않으면 끊겨요.</p>
    </TicketPanel>
  );
}

// ---------------------------------------------------------------- 보관함

const KIND_TEXT: [RegExp, string][] = [
  [/_cut-\d+\.jpg$/, '원본 컷'],
  [/_ai-.*-in\.jpg$/, 'AI 입력'],
  [/_ai-.*-out\./, 'AI 결과'],
  [/_appearance\.png$/, '출력 모양'],
  [/_paper\.png$/, '종이'],
  [/_content\.png$/, '내용'],
  [/_partial-/, '실패 중간'],
  [/_bitmap-.*\.json$/, '비트맵'],
];
const kindOf = (name: string) => KIND_TEXT.find(([re]) => re.test(name))?.[1] ?? '기타';
const mb = (bytes: number) => `${(bytes / 1024 / 1024).toFixed(1)}MB`;

/** 서버에 온 이미지 전부(원본 컷·AI·출력 PNG·비트맵)를 날짜별로 보고, 다시 출력하고, 지운다. */
export function ArchivePanel() {
  const days = usePoll(api.archiveDays, 5000);
  const [day, setDay] = useState<string | null>(null);
  const [loaded, setLoaded] = useState<{ day: string; files: ArchiveFile[] } | null>(null);
  const [message, setMessage] = useState<string | null>(null);
  const shownDay = day ?? days.data?.days[0]?.day ?? null;

  const loadFiles = useCallback(async (d: string | null) => {
    if (!d) return;
    try {
      setLoaded({ day: d, files: await api.archiveFiles(d) });
    } catch (e) {
      setMessage(errorText(e, '보관함을 읽지 못했어요.'));
    }
  }, []);
  const fileCount = days.data?.days.find((d) => d.day === shownDay)?.files;
  useEffect(() => {
    if (!shownDay) return;
    let alive = true;
    api.archiveFiles(shownDay).then(
      (list) => alive && setLoaded({ day: shownDay, files: list }),
      (e: unknown) => alive && setMessage(errorText(e, '보관함을 읽지 못했어요.')),
    );
    return () => {
      alive = false;
    };
  }, [shownDay, fileCount]);
  const files = loaded && loaded.day === shownDay ? loaded.files : null;

  const remove = async (d?: string, name?: string) => {
    const what = name ? '이 파일' : d ? `${d} 보관함 전체` : '보관함 전체(모든 날짜)';
    if (!window.confirm(`${what}을(를) 지울까요? 되돌릴 수 없어요.`)) return;
    try {
      const { deleted } = await api.archiveDelete(d, name);
      setMessage(`${deleted}개를 지웠어요.`);
      if (!name) setDay(null);
      void days.refresh();
      void loadFiles(name ? (d ?? null) : null);
    } catch (e) {
      setMessage(errorText(e, '지우지 못했어요.'));
    }
  };

  const reprint = async (name: string, target: ReprintTarget) => {
    if (!shownDay) return;
    if (target === 'physical' && !window.confirm('실물 프린터로 종이를 한 장 더 뽑을까요?')) return;
    try {
      const job = await api.archiveReprint(shownDay, name, target);
      setMessage(`새 작업 ${job.clientJobId.slice(0, 8)}을 접수했어요. 출력 작업 목록에서 확인하세요.`);
      void showAdminJobOnPrinter(job.clientJobId);
    } catch (e) {
      setMessage(errorText(e, '다시 출력하지 못했어요.'));
    }
  };

  const list: ArchiveDay[] = days.data?.days ?? [];
  return (
    <TicketPanel title="보관함 (서버에 온 이미지 전부)">
      {days.error && <p className="admin__bad">{days.error}</p>}
      <div className="admin__row">
        {list.length === 0 && <span className="admin__hint">비어 있어요.</span>}
        {list.map((d) => (
          <Button key={d.day} variant={d.day === shownDay ? 'primary' : 'quiet'} onClick={() => setDay(d.day)}>
            {d.day} · {d.files}개 · {mb(d.bytes)}
          </Button>
        ))}
      </div>
      <div className="admin__row">
        {shownDay && (
          <Button variant="quiet" onClick={() => void remove(shownDay)}>
            {shownDay} 전부 지우기
          </Button>
        )}
        {list.length > 0 && (
          <Button variant="quiet" onClick={() => void remove()}>
            보관함 전체 지우기
          </Button>
        )}
      </div>
      {message && <p className="admin__hint">{message}</p>}
      <div className="admin__archive">
        {(files ?? []).map((f) => {
          const url = `/api/admin/archive/${shownDay}/${encodeURIComponent(f.name)}`;
          const isImage = /\.(png|jpg)$/.test(f.name);
          const [time, session, job] = f.name.split('_');
          return (
            <figure key={f.name} className="admin__archive-item">
              {isImage ? <ArchiveImage url={url} alt={f.name} /> : <div className="admin__archive-bitmap">1비트 비트맵</div>}
              <figcaption>
                <b>{kindOf(f.name)}</b> {time.slice(0, 2)}:{time.slice(2, 4)}:{time.slice(4, 6)}
                <br />
                <span className="admin__hint">
                  세션 {session}
                  {job !== '-' && ` · 작업 ${job}`} · {Math.ceil(f.bytes / 1024)}KB
                </span>
                <br />
                {f.name.includes('_bitmap-') && (
                  <>
                    <button className="admin__link" onClick={() => void reprint(f.name, 'virtual')}>
                      화면으로 다시
                    </button>{' '}
                    <button className="admin__link" onClick={() => void reprint(f.name, 'physical')}>
                      종이로 다시
                    </button>{' '}
                  </>
                )}
                <a className="admin__link" href={url} download={f.name}>
                  받기
                </a>{' '}
                <button className="admin__link" onClick={() => void remove(shownDay ?? undefined, f.name)}>
                  지우기
                </button>
              </figcaption>
            </figure>
          );
        })}
      </div>
      <p className="admin__hint">
        저장 위치: <code>{days.data?.root ?? '(없음)'}</code> · 디스크 여유가 500MB보다 적으면 저장을 멈추고 로그에 오류를 남겨요.
      </p>
    </TicketPanel>
  );
}

/** 보관함 이미지는 헤더가 필요한 API라서 Blob URL로 받아 보여 준다. */
export function ArchiveImage({ url, alt }: { url: string; alt: string }) {
  const [src, setSrc] = useState<string | null>(null);
  useEffect(() => {
    let alive = true;
    let objectUrl: string | null = null;
    fetch(url, { credentials: 'same-origin', headers: { 'X-YSFourcut-Client': 'web' } })
      .then((r) => (r.ok ? r.blob() : Promise.reject(new Error(String(r.status)))))
      .then((blob) => {
        objectUrl = URL.createObjectURL(blob);
        if (alive) setSrc(objectUrl);
        else URL.revokeObjectURL(objectUrl);
      })
      .catch(() => undefined);
    return () => {
      alive = false;
      if (objectUrl) URL.revokeObjectURL(objectUrl);
    };
  }, [url]);
  return src ? <img src={src} alt={alt} loading="lazy" /> : <div className="admin__archive-bitmap">불러오는 중</div>;
}

// ---------------------------------------------------------------- 상황별 대처

const PLAYBOOK: [string, string][] = [
  ['"디스크 여유 공간이 500MB보다 적어"(archive 오류)', '보관함에서 확인한 날짜를 지우세요. 그동안 이미지는 저장되지 않지만 출력은 계속 돼요.'],
  ['종이가 안 나왔는데 화면은 "보냈어요"', '프린터 전원·용지·덮개 확인 → 출력 작업에서 그 건을 펼쳐 "종이로 다시". 메모에 결과를 남기세요.'],
  ['"출력 결과를 확인할 수 없어요"(outcome_unknown)', '보내다 끊긴 경우예요. 일부만 나왔을 수 있으니 종이를 먼저 보고, 안 나왔을 때만 다시 출력하세요. 자동으로 다시 보내지 않아요.'],
  ['"프린터에 보내지 못했어요"(failed_before_submit)', 'COM 포트가 없거나 열리지 않았어요. USB·전원 확인 후 "종이로 다시". 아무것도 안 나간 상태라 중복 걱정은 없어요.'],
  ['"이미 진행 중인 출력이 있어요"', '앞 작업이 끝나지 않았어요. 출력 작업 목록에서 진행 중인 건이 끝나는지 보세요. 실물은 보통 10초 안에 끝나요.'],
  ['AI 그림체가 계속 실패', '운영 로그 stylize·api에서 OpenAI 오류 문구를 확인하세요(키·한도·모델 이름·검열). 손님에게는 "사진 그대로"로 출력하도록 안내하거나 AI를 끄세요.'],
  ['AI 변환이 너무 느림', '품질을 low로 내리면 빨라져요. 동시에 4건까지만 보내요.'],
  ['리모컨이 "부스 화면을 기다리는 중"', '노트북 부스 탭을 새로고침하고 연결 버튼을 누르세요. 부스 제어 패널의 "마지막 신호"가 몇 초 안이어야 해요.'],
  ['토스 프론트 리모컨이 "다시 연결하는 중"', 'adb reverse가 풀렸을 수 있어요. 노트북에서 keep-reverse.sh가 돌고 있는지, 기기 무선 디버깅이 켜져 있는지 확인하세요.'],
  ['손님이 "처음으로"를 눌러 버림', '15분 안이면 출력 작업에서, 그 뒤에는 보관함의 비트맵에서 다시 출력할 수 있어요. 원본 컷은 보관함에서 받을 수 있어요.'],
  ['부스 화면이 멈춤·카메라 오류', '부스 탭을 새로고침하세요. 찍은 사진은 사라지지만 이미 접수한 출력은 출력 작업 목록에 남아 있어요.'],
  ['서버를 다시 켬', '연결이 끊겨요(각 화면에서 다시 연결). 가짜 프린터는 실물로 돌아가요. 다시 출력은 보관함의 비트맵으로 하세요. 진행 중이던 작업은 서버가 기록으로 상태를 정리해요.'],
];

export function PlaybookPanel() {
  return (
    <TicketPanel title="상황별 대처">
      <dl className="admin__playbook">
        {PLAYBOOK.map(([q, a]) => (
          <div key={q}>
            <dt>{q}</dt>
            <dd>{a}</dd>
          </div>
        ))}
      </dl>
    </TicketPanel>
  );
}
