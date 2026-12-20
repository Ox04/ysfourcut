// 합성 Worker와 주고받는 메시지. 사진 픽셀은 목표 dot 크기로 줄인 뒤에만 넘긴다.
// 원본 blob URL·촬영 정보는 Worker로 보내지 않는다.

import type { BleedModel, DitherMethod } from '@ysfourcut/imaging';

export type PhotoWorkerRequest = {
  revision: number;
  /** 사진 한 컷의 목표 dot 크기 */
  widthDots: number;
  heightDots: number;
  brightness: number;
  contrast: number;
  /** 실물 감열 번짐 모델. null이면 번짐 없는 일반 디더링 */
  bleed: BleedModel | null;
  /** 돌려서 인쇄하는 가로 배치. 번짐 디더링을 인쇄 방향(시계 방향 90°)에서 한다. */
  printedCw: boolean;
  method: DitherMethod;
  /** 네 컷의 RGBA 버퍼(길이 = width × height × 4). 전송으로 넘긴다. */
  photos: ArrayBuffer[];
};

export type PhotoWorkerResponse =
  | { revision: number; ok: true; bits: ArrayBuffer[] }
  | { revision: number; ok: false; code: string; message: string };
