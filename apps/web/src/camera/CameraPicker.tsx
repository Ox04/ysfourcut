import { useEffect, useState } from 'react';
import { Button } from '../ui/Button';
import { TicketPanel } from '../ui/parts';
import { CAMERA_CHANGED, chooseCamera, savedCameraId, type CameraDevice } from './useCamera';

/** 장치 패널의 카메라 고르기. 웹캠을 여러 개 꽂았을 때 부스가 쓸 카메라를 정한다. */
export function CameraPicker({ disabled = false }: { disabled?: boolean }) {
  const [devices, setDevices] = useState<CameraDevice[]>([]);
  const [selected, setSelected] = useState<string | null>(savedCameraId);

  useEffect(() => {
    if (!navigator.mediaDevices?.enumerateDevices) return;
    const load = () =>
      void navigator.mediaDevices.enumerateDevices().then(
        (list) =>
          setDevices(
            list
              .filter((device) => device.kind === 'videoinput')
              .map((device, index) => ({ deviceId: device.deviceId, label: device.label || `카메라 ${index + 1}` })),
          ),
        () => setDevices([]),
      );
    const onChosen = () => setSelected(savedCameraId());
    load();
    // 카메라 권한을 받기 전에는 장치 번호·이름이 비어 있다. 권한이 생기면 목록이 채워지도록 가끔 다시 읽는다.
    const timer = window.setInterval(load, 5000);
    navigator.mediaDevices.addEventListener('devicechange', load);
    window.addEventListener(CAMERA_CHANGED, onChosen);
    return () => {
      window.clearInterval(timer);
      navigator.mediaDevices.removeEventListener('devicechange', load);
      window.removeEventListener(CAMERA_CHANGED, onChosen);
    };
  }, []);

  const missing = selected !== null && devices.length > 0 && !devices.some((d) => d.deviceId === selected);
  const options: { id: string | null; label: string }[] = [
    { id: null, label: '자동 (브라우저 기본 카메라)' },
    ...devices.filter((d) => d.deviceId).map((d) => ({ id: d.deviceId, label: d.label })),
  ];

  return (
    <TicketPanel title="카메라">
      <p className="device-panel__meta">
        웹캠을 여러 개 꽂았으면 부스가 쓸 카메라를 골라요. 시작 화면에서는 바로 바뀌고, 이 브라우저에 기억돼요.
        {missing && ' 고른 카메라가 지금 없어서 기본 카메라를 쓰고 있어요.'}
      </p>
      <ul className="device-panel__profiles">
        {options.map((option) => {
          const active = option.id === selected;
          return (
            <li key={option.id ?? 'auto'}>
              <Button
                size="md"
                disabled={disabled || active}
                onClick={() => {
                  chooseCamera(option.id);
                  setSelected(option.id);
                }}
              >
                {active ? '사용 중' : '사용하기'}
              </Button>{' '}
              {option.label}
            </li>
          );
        })}
      </ul>
      {devices.length === 0 && <p className="device-panel__meta">카메라를 찾지 못했어요. 연결을 확인해 주세요.</p>}
      {devices.length > 0 && devices.every((d) => !d.deviceId) && (
        <p className="device-panel__meta">카메라 권한을 허용하면 카메라 {devices.length}대가 목록에 보여요.</p>
      )}
    </TicketPanel>
  );
}
