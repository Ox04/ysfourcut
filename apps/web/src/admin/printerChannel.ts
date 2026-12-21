// 가짜 프린터 창. 서버가 화면 출력(가상 렌더)을 끝낼 때마다 순번을 올리고, 창이 그걸 받아 간다.
export function openPrinterWindow() {
  window.open('/#printer', 'ysfourcut-printer', 'popup,width=460,height=940');
}
