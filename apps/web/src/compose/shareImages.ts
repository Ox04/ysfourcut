// 사진 저장(QR): 흑백 AI 그림(인쇄와 같은 합성 PNG)과 원본 사진(컬러 2×2)을 서버로 보낼 base64로 만든다.

async function blobToBase64(blob: Blob): Promise<string> {
  const bytes = new Uint8Array(await blob.arrayBuffer());
  let binary = '';
  for (let i = 0; i < bytes.length; i += 0x8000) binary += String.fromCharCode(...bytes.subarray(i, i + 0x8000));
  return btoa(binary);
}

/** 이미 있는 Blob URL(합성 PNG)을 그대로 보낸다. */
export async function urlToBase64(url: string): Promise<{ contentType: 'image/png' | 'image/jpeg'; dataBase64: string }> {
  const blob = await (await fetch(url)).blob();
  return { contentType: blob.type === 'image/jpeg' ? 'image/jpeg' : 'image/png', dataBase64: await blobToBase64(blob) };
}

/** 원본 사진들을 컬러 한 장으로. 4장이면 2×2, 1장이면 그대로. 한 칸 800×600(4:3 가운데 맞춤). */
export async function originalsJpegBase64(urls: readonly string[]): Promise<string> {
  const cellW = 800;
  const cellH = 600;
  const cols = urls.length > 1 ? 2 : 1;
  const rows = Math.ceil(urls.length / cols);
  const gap = urls.length > 1 ? 16 : 0;
  const canvas = document.createElement('canvas');
  canvas.width = cols * cellW + (cols + 1) * gap;
  canvas.height = rows * cellH + (rows + 1) * gap;
  const context = canvas.getContext('2d');
  if (!context) throw new Error('canvas');
  context.fillStyle = '#ffffff';
  context.fillRect(0, 0, canvas.width, canvas.height);
  for (const [i, url] of urls.entries()) {
    const image = new Image();
    image.src = url;
    await image.decode();
    const scale = Math.max(cellW / image.naturalWidth, cellH / image.naturalHeight);
    const sw = cellW / scale;
    const sh = cellH / scale;
    const x = gap + (i % cols) * (cellW + gap);
    const y = gap + Math.floor(i / cols) * (cellH + gap);
    context.drawImage(image, (image.naturalWidth - sw) / 2, (image.naturalHeight - sh) / 2, sw, sh, x, y, cellW, cellH);
  }
  const blob = await new Promise<Blob | null>((resolve) => canvas.toBlob(resolve, 'image/jpeg', 0.85));
  if (!blob) throw new Error('jpeg');
  return blobToBase64(blob);
}
