import { useEffect, useRef } from 'react';
import { api, isSessionLost } from '../api/client';
import type { RemoteBoothState, RemoteCommandName } from '../api/contract';

// 94번: 노트북 부스가 리모컨(토스 프론트·PC 브라우저) 명령을 받고 자기 상태를 올린다.
// ponytail: 400ms 폴링. 부스 한 대·리모컨 몇 대면 충분하고, 늘면 SSE로 바꾼다.
const POLL_MS = 400;
const HEARTBEAT_MS = 2000;

export type RemoteHandlers = Partial<Record<RemoteCommandName, (arg: string | null) => void>>;

type Command = { seq: number; command: RemoteCommandName; arg: string | null };

/**
 * 이번에 받은 명령 중 실행할 것. 처음 물을 때·서버를 다시 켜서 번호가 처음부터 시작했을 때는 아무것도
 * 실행하지 않는다(꺼져 있던 동안 눌린 명령). 한 번에 여러 개가 오면 마지막 것만 실행한다(같은 화면 상태로
 * 여러 명령을 돌리면 '다시 찍기' 직후 '출력'이 옛 사진을 보내는 식의 사고가 난다).
 */
export function commandsToRun(
  previousLast: number | null,
  response: { last: number; commands: Command[] },
): Command[] {
  if (previousLast === null || response.last < previousLast) return [];
  const last = response.commands.at(-1);
  return last ? [last] : [];
}

export function useRemoteBooth(state: RemoteBoothState, handlers: RemoteHandlers, onSessionLost?: () => void) {
  const handlersRef = useRef(handlers);
  const lostRef = useRef(onSessionLost);
  useEffect(() => {
    handlersRef.current = handlers;
    lostRef.current = onSessionLost;
  });

  // 상태가 바뀔 때마다, 그리고 살아 있다는 표시로 2초마다 올린다.
  const json = JSON.stringify(state);
  useEffect(() => {
    const send = () =>
      void api.remotePutState(JSON.parse(json) as RemoteBoothState).catch((e: unknown) => {
        if (isSessionLost(e)) lostRef.current?.();
      });
    send();
    const timer = window.setInterval(send, HEARTBEAT_MS);
    return () => window.clearInterval(timer);
  }, [json]);

  useEffect(() => {
    let last: number | null = null;
    let stopped = false;
    let timer = 0;
    const poll = async () => {
      try {
        // 처음에는 지금 번호만 받는다. 부스가 꺼져 있던 동안 눌린 명령은 실행하지 않는다.
        const response = await api.remoteCommands(last === null || last < 0 ? -1 : last);
        for (const command of commandsToRun(last, response)) handlersRef.current[command.command]?.(command.arg);
        last = response.last;
      } catch (e) {
        // 연결이 끊기면 다음 차례에 다시 묻는다. 세션이 사라졌으면 부스에 알린다.
        if (isSessionLost(e)) lostRef.current?.();
      }
      if (!stopped) timer = window.setTimeout(() => void poll(), POLL_MS);
    };
    void poll();
    return () => {
      stopped = true;
      window.clearTimeout(timer);
    };
  }, []);
}
