// 93번: AI 그림체. 컷 사진을 호스트(/api/stylize)로 보내 OpenAI가 그린 흑백 일러스트를 받는다.
// 결과는 브라우저 메모리의 blob URL로만 두고, 같은 사진·그림체는 다시 보내지 않는다(비용).
import { useEffect, useRef, useState } from 'react';
import { ApiError, api } from '../api/client';
import { describeError, type FlowTag } from '../api/contract';

export type StylizeStatus = 'idle' | 'working' | 'done' | 'error';

/** 사진을 4:3 · 긴 변 1024px JPEG로 줄여 base64로 만든다(요청 상한 1MB 안). */
export async function photoToJpegBase64(imageUrl: string, maxWidth = 1024): Promise<string> {
  const image = new Image();
  image.src = imageUrl;
  await image.decode();
  const width = Math.min(maxWidth, image.naturalWidth);
  const height = Math.round((width * 3) / 4);
  const canvas = document.createElement('canvas');
  canvas.width = width;
  canvas.height = height;
  const context = canvas.getContext('2d');
  if (!context) throw new Error('canvas');
  // 4:3 가운데 맞춤(cover).
  const scale = Math.max(width / image.naturalWidth, height / image.naturalHeight);
  const sw = width / scale;
  const sh = height / scale;
  context.drawImage(image, (image.naturalWidth - sw) / 2, (image.naturalHeight - sh) / 2, sw, sh, 0, 0, width, height);
  const blob = await new Promise<Blob | null>((resolve) => canvas.toBlob(resolve, 'image/jpeg', 0.85));
  if (!blob) throw new Error('jpeg');
  const bytes = new Uint8Array(await blob.arrayBuffer());
  let binary = '';
  for (let i = 0; i < bytes.length; i += 0x8000) binary += String.fromCharCode(...bytes.subarray(i, i + 0x8000));
  return btoa(binary);
}

export async function stylizePhoto(imageUrl: string, styleId: string, signal?: AbortSignal, flow?: FlowTag): Promise<string> {
  const response = await api.stylize(styleId, await photoToJpegBase64(imageUrl), signal, flow);
  const bytes = Uint8Array.from(atob(response.imageBase64), (c) => c.charCodeAt(0));
  return URL.createObjectURL(new Blob([bytes], { type: response.mimeType }));
}

/** 한 번의 변환을 기다리는 최대 시간(호스트의 OpenAI 제한 180초 + 여유). */
export const STYLIZE_TIMEOUT_MS = 200_000;

export function stylizeErrorMessage(error: unknown): string {
  if (error instanceof ApiError) return describeError(error.detail);
  if (error instanceof DOMException && error.name === 'TimeoutError') {
    return '그림 변환이 너무 오래 걸려 멈췄어요. "사진 그대로"로 출력하거나 다시 시도해 주세요.';
  }
  return '그림으로 바꾸지 못했어요. 잠시 뒤 다시 시도해 주세요.';
}

/**
 * styleId가 null이면 원본 URL을 그대로 돌려준다. 아니면 모든 컷을 동시에 변환하고,
 * 다 끝나야 변환된 URL 목록을 돌려준다(일부만 바뀐 네컷을 만들지 않는다).
 */
export function useStylizedPhotos(photoUrls: (string | null)[], styleId: string | null, retry: number, flowId?: string) {
  const cache = useRef(new Map<string, string>());
  const key = photoUrls.join('|');
  const requestKey = `${styleId}|${retry}|${key}`;
  const active = styleId !== null && photoUrls.length > 0 && photoUrls.every((url) => url !== null);
  const [result, setResult] = useState<{ requestKey: string; urls: string[] | null; message: string | null } | null>(
    null,
  );

  useEffect(() => {
    if (!active) return;
    const controller = new AbortController();
    // 호스트가 멈춰도 손님이 영원히 기다리지 않게(호스트의 OpenAI 제한 180초 + 여유).
    const signal = AbortSignal.any([controller.signal, AbortSignal.timeout(STYLIZE_TIMEOUT_MS)]);
    void Promise.all(
      photoUrls.map(async (url, index) => {
        const cacheKey = `${styleId}|${url}`;
        const hit = cache.current.get(cacheKey);
        if (hit) return hit;
        const styled = await stylizePhoto(url as string, styleId as string, signal, flowId ? { flowId, cut: index + 1 } : undefined);
        cache.current.set(cacheKey, styled);
        return styled;
      }),
    ).then(
      (urls) => !controller.signal.aborted && setResult({ requestKey, urls, message: null }),
      (error) =>
        !controller.signal.aborted && setResult({ requestKey, urls: null, message: stylizeErrorMessage(error) }),
    );
    return () => controller.abort();
    // eslint-disable-next-line react-hooks/exhaustive-deps -- requestKey가 사진·그림체·재시도를 대신한다.
  }, [requestKey, active]);

  const status: StylizeStatus = !active
    ? 'idle'
    : result?.requestKey !== requestKey
      ? 'working'
      : result.urls
        ? 'done'
        : 'error';
  useReleaseStale(cache, photoUrls);
  return {
    status,
    urls: status === 'done' && result?.urls ? result.urls : photoUrls,
    message: status === 'error' ? (result?.message ?? null) : null,
  };
}

function useReleaseStale(cache: { current: Map<string, string> }, photoUrls: (string | null)[]) {
  const key = photoUrls.join('|');
  // 다시 찍은 컷의 예전 변환 결과는 메모리에서 지운다.
  useEffect(() => {
    for (const [cacheKey, url] of cache.current) {
      if (!photoUrls.includes(cacheKey.slice(cacheKey.indexOf('|') + 1))) {
        URL.revokeObjectURL(url);
        cache.current.delete(cacheKey);
      }
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [key]);

  useEffect(() => {
    const entries = cache.current;
    return () => {
      for (const url of entries.values()) URL.revokeObjectURL(url);
      entries.clear();
    };
  }, [cache]);
}
