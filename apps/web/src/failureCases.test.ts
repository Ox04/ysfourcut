// 96번: 운영 중 날 만한 오류 상황. 브라우저 없이 돌 수 있는 판단 로직만 여기서 확인한다.
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  ApiError,
  api,
  isConnectionLoss,
  isSessionLost,
  pairingRedirectUrl,
  REQUEST_TIMEOUT_MS,
  toApiError,
} from './api/client';
import { RECONNECT_COOLDOWN_MS, shouldReconnect } from './api/reconnect';
import { isIdleArmed } from './booth/useIdleTimeout';
import { stylizeErrorMessage } from './compose/useStylizedPhotos';
import { toOutcome } from './print/usePrintJob';
import { commandsToRun } from './remote/useRemoteBooth';

afterEach(() => vi.unstubAllGlobals());

describe('오류 분류: 호스트가 판정한 거절 vs 연결 끊김', () => {
  it('호스트의 구조화된 오류는 structured, 프록시가 만든 빈 500은 아니다', async () => {
    const host = await toApiError(
      new Response(JSON.stringify({ error: { code: 'PRINTER_BUSY', message: '다른 출력 중' } }), { status: 409 }),
    );
    expect(host.structured).toBe(true);
    expect(isConnectionLoss(host)).toBe(false);

    const proxy = await toApiError(new Response('', { status: 500 }));
    expect(proxy.structured).toBe(false);
    expect(isConnectionLoss(proxy)).toBe(true);
  });

  it('게이트웨이 오류·네트워크 오류·시간 초과는 연결 끊김이다', () => {
    expect(isConnectionLoss(new ApiError(502, { code: 'X', message: '' }))).toBe(true);
    expect(isConnectionLoss(new ApiError(504, { code: 'X', message: '' }))).toBe(true);
    expect(isConnectionLoss(new TypeError('Failed to fetch'))).toBe(true);
    expect(isConnectionLoss(new DOMException('timeout', 'TimeoutError'))).toBe(true);
  });

  it('출력: 연결이 끊기면 같은 작업 번호로 다시 묻고(유실), 호스트 거절만 실패로 본다', () => {
    expect(toOutcome(new ApiError(500, { code: 'INTERNAL_ERROR', message: '' }, false)).kind).toBe('lost');
    expect(toOutcome(new TypeError('Failed to fetch')).kind).toBe('lost');
    expect(toOutcome(new ApiError(409, { code: 'PRINTER_BUSY', message: '' })).kind).toBe('rejected');
    expect(toOutcome(new ApiError(401, { code: 'SESSION_INVALID', message: '' })).kind).toBe('rejected');
  });

  it('서버 재시작으로 세션이 사라진 경우만 다시 연결 대상이다', () => {
    expect(isSessionLost(new ApiError(401, { code: 'SESSION_INVALID', message: '' }))).toBe(true);
    expect(isSessionLost(new ApiError(401, { code: 'SESSION_REQUIRED', message: '' }))).toBe(true);
    expect(isSessionLost(new ApiError(403, { code: 'ORIGIN_NOT_ALLOWED', message: '' }))).toBe(false);
    expect(isSessionLost(new TypeError('x'))).toBe(false);
  });
});

describe('요청 제한 시간', () => {
  it('신호를 주지 않은 요청에도 제한 시간이 걸린다(호스트가 멈춰도 화면이 영원히 기다리지 않게)', async () => {
    let signal: AbortSignal | null | undefined;
    vi.stubGlobal(
      'fetch',
      vi.fn((_url: string, init: RequestInit) => {
        signal = init.signal;
        return Promise.resolve(new Response(JSON.stringify({ status: 'ok' }), { status: 200 }));
      }),
    );
    await api.health();
    expect(signal).toBeInstanceOf(AbortSignal);
    expect(REQUEST_TIMEOUT_MS).toBeLessThanOrEqual(30_000);
  });

  it('AI 변환 시간 초과는 손님이 할 일을 알려 준다', () => {
    expect(stylizeErrorMessage(new DOMException('t', 'TimeoutError'))).toContain('사진 그대로');
  });
});

describe('다시 연결', () => {
  it('개발 화면(5173)에서는 호스트(4317)의 /pair로, 돌아올 화면을 붙인다', () => {
    expect(pairingRedirectUrl('printer', true)).toBe('http://127.0.0.1:4317/pair?to=printer');
    expect(pairingRedirectUrl('remote', false)).toBe('/pair?to=remote');
    expect(pairingRedirectUrl(null, false)).toBe('/pair');
  });

  it('연결 자체가 실패해도 무한히 이동하지 않는다(15초에 한 번)', () => {
    const store = new Map<string, string>();
    const storage = { getItem: (k: string) => store.get(k) ?? null, setItem: (k: string, v: string) => void store.set(k, v) };
    expect(shouldReconnect(storage, 100_000)).toBe(true);
    expect(shouldReconnect(storage, 100_000 + RECONNECT_COOLDOWN_MS - 1)).toBe(false);
    expect(shouldReconnect(storage, 100_000 + RECONNECT_COOLDOWN_MS)).toBe(true);
  });
});

describe('리모컨 명령', () => {
  const cmd = (seq: number, command: 'start' | 'print' | 'retake') => ({ seq, command, arg: null });

  it('처음 붙었을 때는 쌓인 명령을 실행하지 않는다', () => {
    expect(commandsToRun(null, { last: 5, commands: [cmd(5, 'print')] })).toEqual([]);
  });

  it('서버를 다시 켜서 번호가 처음부터 시작하면 옛 번호를 기다리지 않고 새로 맞춘다', () => {
    expect(commandsToRun(50, { last: 2, commands: [cmd(1, 'start'), cmd(2, 'print')] })).toEqual([]);
  });

  it('한 번에 여러 개가 오면 마지막 것만 실행한다(다시 찍기 직후 옛 사진 출력 방지)', () => {
    expect(commandsToRun(3, { last: 5, commands: [cmd(4, 'retake'), cmd(5, 'print')] })).toEqual([cmd(5, 'print')]);
  });
});

describe('유휴 정리', () => {
  const base = { filled: 4, printPhase: 'idle', isCapturing: false, isPrinting: false, cleanupIdle: true, waiting: false };

  it('찍은 사진이 있고 아무 일도 없으면 켠다', () => {
    expect(isIdleArmed(base)).toBe(true);
  });

  it('AI 변환·합성을 기다리는 손님, 촬영·출력 중, 정리가 막혔을 때는 지우지 않는다', () => {
    expect(isIdleArmed({ ...base, waiting: true })).toBe(false);
    expect(isIdleArmed({ ...base, isCapturing: true })).toBe(false);
    expect(isIdleArmed({ ...base, isPrinting: true })).toBe(false);
    expect(isIdleArmed({ ...base, cleanupIdle: false })).toBe(false);
  });

  it('아무것도 안 찍었으면 켜지 않고, 출력 결과·실패 화면에서는 켠다', () => {
    expect(isIdleArmed({ ...base, filled: 0 })).toBe(false);
    expect(isIdleArmed({ ...base, filled: 0, printPhase: 'failed' })).toBe(true);
  });
});
