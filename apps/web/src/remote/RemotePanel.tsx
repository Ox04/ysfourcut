import { useCallback, useEffect, useState } from 'react';
import { ApiError, api, isSessionLost } from '../api/client';
import { reconnect } from '../api/reconnect';
import type { RemoteBoothState, RemoteCommandName, RemoteStateResponse } from '../api/contract';

// 94번: 리모컨 화면(#remote). 토스 프론트 앱이 띄우고, PC·아이패드 브라우저에서도 그대로 쓴다.
// 화면에는 부스가 올린 상태만 보여 주고, 버튼은 명령만 보낸다(실행 여부는 부스가 판단).
const POLL_MS = 500;

const RESULT_TEXT: Record<string, string> = {
  accepted: '접수했어요',
  rendering: '만드는 중이에요',
  submitted: '프린터로 보냈어요',
  rendered: '다 됐어요',
  virtual_failed: '출력하지 못했어요',
  failed_before_submit: '프린터에 보내지 못했어요',
  outcome_unknown: '출력 결과를 확인할 수 없어요. 종이를 확인해 주세요',
};

export function RemotePanel() {
  const [remote, setRemote] = useState<RemoteStateResponse | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [pressed, setPressed] = useState<string | null>(null);

  useEffect(() => {
    let stopped = false;
    let timer = 0;
    const poll = async () => {
      try {
        setRemote(await api.remoteState());
        setError(null);
      } catch (e) {
        // 서버를 다시 켜서 세션이 사라졌으면 스스로 다시 연결한다(토스 기기에는 주소창이 없다).
        if (isSessionLost(e) && reconnect('remote')) return;
        setError(e instanceof ApiError ? e.message : '노트북 부스 프로그램에 연결하지 못했어요.');
      }
      if (!stopped) timer = window.setTimeout(() => void poll(), POLL_MS);
    };
    void poll();
    return () => {
      stopped = true;
      window.clearTimeout(timer);
    };
  }, []);

  const send = useCallback((command: RemoteCommandName, arg?: string) => {
    setPressed(command + (arg ?? ''));
    window.setTimeout(() => setPressed(null), 600);
    void api.remoteSend(command, arg).catch((e: unknown) =>
      setError(e instanceof ApiError ? e.message : '명령을 보내지 못했어요.'),
    );
  }, []);

  const state = remote?.boothOnline ? remote.state : null;
  return (
    <main className="remote">
      <header className="remote__head">
        <span className={`remote__dot${state ? ' remote__dot--on' : ''}`} />
        {state ? '부스와 연결됨' : '부스 화면을 기다리는 중'}
      </header>
      {error && <p className="remote__error">{error}</p>}
      {state ? (
        <Screen state={state} send={send} pressed={pressed} />
      ) : (
        <section className="remote__card remote__card--center">
          <h1 className="remote__title">노트북 부스를 켜 주세요</h1>
          <p className="remote__sub">노트북 브라우저에서 부스 화면이 열려 있어야 리모컨이 동작해요.</p>
        </section>
      )}
    </main>
  );
}

function Screen({
  state,
  send,
  pressed,
}: {
  state: RemoteBoothState;
  send: (command: RemoteCommandName, arg?: string) => void;
  pressed: string | null;
}) {
  const btn = (command: RemoteCommandName, label: string, kind: 'primary' | 'plain' | 'danger', disabled = false, arg?: string) => (
    <button
      type="button"
      className={`remote__btn remote__btn--${kind}${pressed === command + (arg ?? '') ? ' remote__btn--sent' : ''}`}
      disabled={disabled}
      onClick={() => send(command, arg)}
    >
      {label}
    </button>
  );

  if (state.step === 'start') {
    return (
      <section className="remote__card">
        <h1 className="remote__title">사진 찍을 준비 됐어요</h1>
        <p className="remote__sub">{state.cameraReady ? '카메라를 보고 버튼을 눌러 주세요.' : '노트북 카메라를 켜는 중이에요…'}</p>
        {btn('start', '네 컷 촬영 시작', 'primary', !state.cameraReady)}
        {btn('demo', '한 장만 찍기', 'plain', !state.cameraReady)}
      </section>
    );
  }

  if (state.step === 'capture') {
    return (
      <section className="remote__card remote__card--center">
        <p className="remote__sub">
          {state.cut} / {state.cuts} 컷
        </p>
        <div className="remote__count" key={`${state.cut}-${state.countdown}`}>
          {state.countdown ?? '찰칵'}
        </div>
        {btn('home', '촬영 그만두기', 'danger')}
      </section>
    );
  }

  if (state.step === 'edit') {
    const styles = [{ id: 'photo', name: '사진 그대로' }, ...state.styles];
    return (
      <section className="remote__card">
        <h1 className="remote__title">잘 나왔어요!</h1>
        {state.styles.length > 0 && (
          <>
            <p className="remote__label">그림체</p>
            <div className="remote__chips">
              {styles.map((s) => {
                const on = (state.artStyle ?? 'photo') === s.id;
                return (
                  <button
                    key={s.id}
                    type="button"
                    className={`remote__chip${on ? ' remote__chip--on' : ''}`}
                    disabled={state.artWorking}
                    onClick={() => send('style', s.id)}
                  >
                    {s.name}
                  </button>
                );
              })}
            </div>
          </>
        )}
        <p className="remote__sub">{state.message ?? (state.printReady ? '노트북 화면에서 미리보기를 확인하세요.' : '미리보기를 만드는 중이에요…')}</p>
        {btn('print', '출력하기', 'primary', !state.printReady)}
        {btn('retake', '다시 찍기', 'plain')}
        {btn('home', '처음으로', 'danger')}
      </section>
    );
  }

  const done = state.result === 'submitted' || state.result === 'rendered';
  const failed = state.result !== null && /fail|unknown/.test(state.result);
  return (
    <section className="remote__card remote__card--center">
      <div className={`remote__badge${done ? ' remote__badge--ok' : failed ? ' remote__badge--bad' : ''}`}>
        {done ? '✓' : failed ? '!' : '…'}
      </div>
      <h1 className="remote__title">{RESULT_TEXT[state.result ?? ''] ?? '출력하는 중이에요'}</h1>
      {state.message && <p className="remote__sub">{state.message}</p>}
      {btn('home', '처음으로', 'primary', state.printing)}
      {(done || failed) && btn('print', failed ? '다시 출력' : '한 장 더', 'plain', state.printing)}
    </section>
  );
}
