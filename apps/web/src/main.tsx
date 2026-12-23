import { StrictMode, Suspense, lazy } from 'react';
import './styles/tokens.css';
import './styles/base.css';
import './styles/booth.css';
import './styles/print-font.css';
import { createRoot } from 'react-dom/client';
import App from './App';
import { api, opsLog, takeBootstrapCodeFromLocation } from './api/client';
import { RECONNECTED_MESSAGE } from './api/reconnect';
import { PrinterWindow } from './admin/PrinterWindow';

// 95번: 화면에서 잡히지 않은 오류를 관리자 운영 로그로 보낸다.
window.addEventListener('error', (event) =>
  opsLog('error', 'screen', `화면 오류: ${event.message}`, `${event.filename}:${event.lineno}`),
);
window.addEventListener('unhandledrejection', (event) =>
  opsLog('error', 'screen', `처리하지 않은 실패: ${String((event.reason as Error)?.message ?? event.reason)}`),
);

const rootElement = document.getElementById('root');
if (!rootElement) {
  throw new Error('root element not found');
}

// 디자인 시스템 v2 데모(개발 전용). DEV가 false로 접히면 청크 자체가 빌드에서 빠진다.
const designDemo = import.meta.env.DEV && window.location.hash === '#design';
const DesignSystemDemo = import.meta.env.DEV
  ? lazy(() => import('./ds/DesignSystemDemo'))
  : null;

// 부스가 숨은 iframe으로 세션만 새로 받는 길(silentReconnect). 화면은 그리지 않는다.
if (window.location.hash.startsWith('#reconnect')) {
  const code = takeBootstrapCodeFromLocation(window.location, window.history);
  void (code ? api.bootstrap(code) : Promise.reject(new Error('no code'))).then(
    () => window.parent.postMessage(RECONNECTED_MESSAGE, window.location.origin),
    () => undefined,
  );
} else createRoot(rootElement).render(
  <StrictMode>
    {designDemo && DesignSystemDemo ? (
      <Suspense fallback={null}>
        <DesignSystemDemo />
      </Suspense>
    ) : window.location.hash.startsWith('#printer') ? (
      <PrinterWindow />
    ) : (
      <App />
    )}
  </StrictMode>,
);
