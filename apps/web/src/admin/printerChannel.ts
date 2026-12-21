// 가짜 프린터 창. 같은 브라우저의 부스·관리자 화면이 가상 출력 결과(서버 외관 PNG)를 이 채널로 보낸다.
export const PRINTER_CHANNEL = 'ysfourcut-printer';

export function openPrinterWindow() {
  window.open('/#printer', 'ysfourcut-printer', 'popup,width=460,height=940');
}

export async function sendToPrinterWindow(appearanceUrl: string) {
  try {
    const blob = await (await fetch(appearanceUrl)).blob();
    const channel = new BroadcastChannel(PRINTER_CHANNEL);
    channel.postMessage(blob);
    channel.close();
  } catch {
    // 창이 없거나 이미 지운 이미지면 조용히 넘어간다. 출력 결과 화면은 그대로다.
  }
}
