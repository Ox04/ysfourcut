import { useEffect, useState } from 'react';
import { ApiError, api, fetchAdminArtifactUrl, takeBootstrapCodeFromLocation } from '../api/client';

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

    const tick = async () => {
      try {
        const code = takeBootstrapCodeFromLocation(window.location, window.history);
        if (code) await api.bootstrap(code);
        const feed = await api.printerFeed();
        setOffline(false);
        if (seen !== null && feed.seq !== seen && feed.clientJobId) {
          const url = await fetchAdminArtifactUrl(feed.clientJobId, 'appearance');
          if (stopped) {
            URL.revokeObjectURL(url);
            return;
          }
          setReceipt({ id: feed.seq, url });
          setCount((n) => n + 1);
        }
        seen = feed.seq;
      } catch (error) {
        // 세션이 끊겼으면(서버 재시작) 다시 연결해서 이 창으로 돌아온다.
        if (error instanceof ApiError && error.status === 401) {
          window.location.href = '/pair?to=printer';
          return;
        }
        setOffline(true);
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
