import { useEffect, useState } from 'react';
import { api, fetchAdminArtifactUrl, isSessionLost, takeBootstrapCodeFromLocation } from '../api/client';
import { reconnect } from '../api/reconnect';

// 주소의 일회용 코드는 한 번만 교환한다(StrictMode 두 번 실행·1초 폴링이 겹쳐도).
// 이 창을 실제로 열었을 때만 꺼낸다(다른 화면의 코드를 가져가지 않게).
let boot: Promise<unknown> | null = null;
function bootOnce() {
  if (!boot) {
    const code = takeBootstrapCodeFromLocation(window.location, window.history);
    boot = code ? api.bootstrap(code).catch(() => undefined) : Promise.resolve();
  }
  return boot;
}

/** 한 장을 보여 주는 최소 시간. 1초 사이에 여러 장이 나와도 하나씩 차례로 나온다. */
const SHOW_MS = 1500;

/**
 * 가짜 프린터 창. 서버의 출력 알림(/api/printer/feed)을 1초마다 묻고, 새 화면 출력이 생기면
 * 그 작업의 외관 PNG를 받아 영수증처럼 내보낸다. 누가 출력했든(부스·관리자·다시 출력) 서버가 알려 준다.
 * 서버가 다시 켜져 연결이 끊기면 스스로 다시 연결한다.
 */
export function PrinterWindow() {
  const [receipt, setReceipt] = useState<{ id: number; url: string } | null>(null);
  const [count, setCount] = useState(0);
  const [offline, setOffline] = useState(false);

  useEffect(() => {
    document.title = 'YS Fourcut 프린터';
    let seen: number | null = null; // 창을 연 순간 이전 출력은 다시 내지 않는다.
    let stopped = false;
    let running = false; // 앞 요청이 안 끝났으면 겹쳐 묻지 않는다.

    const tick = async () => {
      if (running) return;
      running = true;
      try {
        await bootOnce();
        const feed = await api.printerFeed(seen);
        setOffline(false);
        if (seen === null || feed.seq < seen) {
          // 처음 열었거나 서버를 다시 켜서 순번이 처음부터 다시 시작했다.
          seen = feed.seq;
          return;
        }

        for (const job of feed.jobs) {
          seen = job.seq;
          const url = await fetchAdminArtifactUrl(job.clientJobId, 'appearance').catch(() => null);
          if (stopped) {
            if (url) URL.revokeObjectURL(url);
            return;
          }
          if (!url) continue; // 이미 지워진 이미지(손님이 처음으로)면 건너뛴다.
          setReceipt({ id: job.seq, url });
          setCount((n) => n + 1);
          if (feed.jobs.length > 1) await new Promise((resolve) => setTimeout(resolve, SHOW_MS));
        }
      } catch (error) {
        // 세션이 끊겼으면(서버 재시작) 다시 연결해서 이 창으로 돌아온다. 방금 시도했으면 기다린다.
        if (isSessionLost(error) && reconnect('printer')) return;
        setOffline(true);
      } finally {
        running = false;
      }
    };

    void tick();
    const timer = window.setInterval(() => void tick(), 1000);
    return () => {
      stopped = true;
      window.clearInterval(timer);
    };
  }, []);

  // 새 영수증이 오거나 창을 닫으면 앞 장의 URL을 놓는다.
  useEffect(() => {
    if (!receipt) return;
    return () => URL.revokeObjectURL(receipt.url);
  }, [receipt]);

  return (
    <main className="printer">
      <div className="printer__body">
        <span className={`printer__led${receipt ? ' printer__led--on' : ''}`} />
        <span className="printer__name">AHAPOS · 가짜 프린터</span>
        <div className="printer__slot" />
      </div>
      <div className="printer__paper-well">
        {receipt ? (
          <img key={receipt.id} className="printer__paper" src={receipt.url} alt={`가상 출력 ${count}번째`} />
        ) : (
          <p className="printer__idle">{offline ? '서버에 연결하지 못했어요. 다시 시도하는 중…' : '출력을 기다리는 중…'}</p>
        )}
      </div>
      <p className="printer__count">이번 창에서 {count}장 출력</p>
    </main>
  );
}
