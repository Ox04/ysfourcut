// 서버를 다시 켜면 세션 쿠키가 무효가 된다. 사람이 없는 화면(프린터 창·리모컨·대기 중 부스)은 스스로 다시 연결한다.
import { pairingRedirectUrl } from './client';

const KEY = 'ysfourcut-reconnect-at';
/** 다시 연결을 이 시간 안에 또 하지 않는다(연결 자체가 실패할 때 무한 이동 방지). */
export const RECONNECT_COOLDOWN_MS = 15_000;

/** 지금 다시 연결해도 되는지. 마지막 시도 시각을 sessionStorage에 남긴다. */
export function shouldReconnect(storage: Pick<Storage, 'getItem' | 'setItem'>, now: number): boolean {
  const last = Number(storage.getItem(KEY) ?? 0);
  if (now - last < RECONNECT_COOLDOWN_MS) return false;
  storage.setItem(KEY, String(now));
  return true;
}

/** 다시 연결 페이지로 간다. 방금 시도했으면 false(화면에 '연결 끊김'을 보여 줄 것). */
export function reconnect(to: 'admin' | 'remote' | 'printer' | null): boolean {
  if (!shouldReconnect(window.sessionStorage, Date.now())) return false;
  window.location.href = pairingRedirectUrl(to, import.meta.env.DEV);
  return true;
}

export const RECONNECTED_MESSAGE = 'ysfourcut-reconnected';
let silent: Promise<boolean> | null = null;

/**
 * 페이지를 다시 열지 않고 세션만 새로 받는다(손님 사진이 메모리에 있는 부스용).
 * 숨은 iframe이 /pair → #reconnect&bootstrap=코드로 가서 교환하면 같은 쿠키를 쓰는 이 페이지도 다시 연결된다.
 */
export function silentReconnect(timeoutMs = 8000): Promise<boolean> {
  silent ??= new Promise<boolean>((resolve) => {
    const frame = document.createElement('iframe');
    frame.hidden = true;
    const finish = (ok: boolean) => {
      window.clearTimeout(timer);
      window.removeEventListener('message', onMessage);
      frame.remove();
      silent = null;
      resolve(ok);
    };
    const onMessage = (event: MessageEvent) => {
      if (event.source === frame.contentWindow && event.data === RECONNECTED_MESSAGE) finish(true);
    };
    const timer = window.setTimeout(() => finish(false), timeoutMs);
    window.addEventListener('message', onMessage);
    frame.src = pairingRedirectUrl('reconnect', import.meta.env.DEV);
    document.body.appendChild(frame);
  });
  return silent;
}
