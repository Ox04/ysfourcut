import { useEffect, useState } from 'react';
import { PRINTER_CHANNEL } from './printerChannel';

export function PrinterWindow() {
  const [receipt, setReceipt] = useState<{ id: number; url: string } | null>(null);
  const [count, setCount] = useState(0);

  useEffect(() => {
    document.title = 'YS Fourcut 프린터';
    const channel = new BroadcastChannel(PRINTER_CHANNEL);
    channel.onmessage = (event: MessageEvent<unknown>) => {
      if (!(event.data instanceof Blob)) return;
      const url = URL.createObjectURL(event.data);
      setReceipt({ id: Date.now(), url });
      setCount((n) => n + 1);
    };
    return () => channel.close();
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
          <p className="printer__idle">출력을 기다리는 중…</p>
        )}
      </div>
      <p className="printer__count">이번 창에서 {count}장 출력</p>
    </main>
  );
}
