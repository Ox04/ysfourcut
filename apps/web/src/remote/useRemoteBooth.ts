import { useEffect, useRef } from 'react';
import { api } from '../api/client';
import type { RemoteBoothState, RemoteCommandName } from '../api/contract';

// 94번: 노트북 부스가 리모컨(토스 프론트·PC 브라우저) 명령을 받고 자기 상태를 올린다.
// ponytail: 400ms 폴링. 부스 한 대·리모컨 몇 대면 충분하고, 늘면 SSE로 바꾼다.
const POLL_MS = 400;
const HEARTBEAT_MS = 2000;

export type RemoteHandlers = Partial<Record<RemoteCommandName, (arg: string | null) => void>>;

export function useRemoteBooth(state: RemoteBoothState, handlers: RemoteHandlers) {
  const handlersRef = useRef(handlers);
  useEffect(() => {
    handlersRef.current = handlers;
  });

  // 상태가 바뀔 때마다, 그리고 살아 있다는 표시로 2초마다 올린다.
  const json = JSON.stringify(state);
  useEffect(() => {
    const send = () => void api.remotePutState(JSON.parse(json) as RemoteBoothState).catch(() => undefined);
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
        const response = await api.remoteCommands(last ?? -1);
        if (last !== null) {
          for (const command of response.commands) handlersRef.current[command.command]?.(command.arg);
        }
        last = response.last;
      } catch {
        // 연결이 끊기면 다음 차례에 다시 묻는다.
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
