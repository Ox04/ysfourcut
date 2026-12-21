import { api, fetchAdminArtifactUrl } from '../api/client';

// 가짜 프린터 창. 같은 브라우저의 부스·관리자 화면이 가상 출력 결과(서버 외관 PNG)를 이 채널로 보낸다.
export const PRINTER_CHANNEL = 'ysfourcut-printer';

/**
 * 관리자가 만든 출력(다시 합성·다시 출력)도 가짜 프린터 창에 띄운다.
 * 화면 출력(rendered)이 끝날 때까지 최대 30초 기다린다. 종이 출력·실패면 띄우지 않는다.
 */
export async function showAdminJobOnPrinter(clientJobId: string) {
  for (let i = 0; i < 60; i++) {
    await new Promise((resolve) => setTimeout(resolve, 500));
    const job = (await api.adminJobs().catch(() => [])).find((j) => j.clientJobId === clientJobId);
    if (!job || ['accepted', 'rendering', 'submitting'].includes(job.state)) continue;
    if (job.state !== 'rendered' || !job.artifacts.includes('appearance')) return;
    const url = await fetchAdminArtifactUrl(clientJobId, 'appearance').catch(() => null);
    if (url) {
      await sendToPrinterWindow(url);
      URL.revokeObjectURL(url);
    }
    return;
  }
}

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
