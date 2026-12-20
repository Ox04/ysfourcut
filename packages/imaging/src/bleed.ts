// 감열 번짐 모델과 그 모델을 아는 디더링. DOM에 의존하지 않는다.
//
// 실측(CPP-3000 번짐 시험지 + 단계표 2장, 51칸): 흰 점은 주변 검정에서 "열"을 받고, 열이 문턱을 넘어야
// 어두워진다. 이웃 하나로는 거의 안 번지고, 위·아래(종이 이송 방향)로 몰리면 완전히 메워진다.
//   열 = 위·아래 1칸 검정 × 1 + 좌·우 × horizontal + 위·아래 2칸 × vertical2 + 대각 × diagonal
//   어둡기 = clamp((열 - threshold) / span, 0, 1)
// 일반 오차 확산은 이 번짐을 모르고 체커 무늬를 만들어 중간 회색이 검정으로 뭉갠다.

export type BleedModel = {
  /** 좌·우 1칸 검정의 열(위·아래 1칸 = 1 기준) */
  horizontal: number;
  /** 위·아래 2칸 검정의 열 */
  vertical2: number;
  /** 대각 검정의 열 */
  diagonal: number;
  /** 이 열부터 어두워진다 */
  threshold: number;
  /** 문턱에서 완전한 검정까지의 열 폭 */
  span: number;
};

/** CPP-3000 실측 맞춤값(51칸 평균 오차 0.042). */
export const MEASURED_BLEED: BleedModel = {
  horizontal: 0.333,
  vertical2: 0.334,
  diagonal: 0.142,
  threshold: 1,
  span: 1.332,
};

function darkness(heat: number, model: BleedModel): number {
  return Math.min(1, Math.max(0, (heat - model.threshold) / model.span));
}

/** 종이에서 보일 어둡기(0 흰색 ~ 1 검정)를 비트(1 = 검정)로부터 예측한다. 미리보기용이다. */
export function simulateBleed(bits: Uint8Array, width: number, height: number, model: BleedModel): Float32Array {
  const out = new Float32Array(width * height);
  const at = (x: number, y: number) => (x < 0 || y < 0 || x >= width || y >= height ? 0 : bits[y * width + x]);

  for (let y = 0; y < height; y += 1) {
    for (let x = 0; x < width; x += 1) {
      const index = y * width + x;
      if (bits[index]) {
        out[index] = 1;
        continue;
      }
      const heat =
        at(x, y - 1) +
        at(x, y + 1) +
        model.horizontal * (at(x - 1, y) + at(x + 1, y)) +
        model.vertical2 * (at(x, y - 2) + at(x, y + 2)) +
        model.diagonal * (at(x - 1, y - 1) + at(x + 1, y - 1) + at(x - 1, y + 1) + at(x + 1, y + 1));
      out[index] = darkness(heat, model);
    }
  }

  return out;
}

/**
 * 번짐을 아는 Floyd–Steinberg(모델 기반 오차 확산). 점마다 검정·흰색 중 번진 결과가 원하는 어둡기에
 * 더 가까운 쪽을 고르고, 그 예측값과의 차이를 확산한다. 두 점 사이의 열은 나중에 정해지는 점 쪽에서 한 번만 센다
 * (이미 정한 이웃: 위 1·2칸, 왼쪽, 위 대각). 같은 입력이면 항상 같은 결과다.
 */
export function ditherWithBleed(gray: Uint8Array, width: number, height: number, model: BleedModel): Uint8Array {
  const want = new Float32Array(gray.length);
  for (let index = 0; index < gray.length; index += 1) want[index] = (255 - gray[index]) / 255;

  const bits = new Uint8Array(width * height);
  /** 흰 점이 지금까지 받은 열 */
  const heat = new Float32Array(width * height);
  const offsets: [number, number, number][] = [
    [0, -1, 1],
    [0, -2, model.vertical2],
    [-1, 0, model.horizontal],
    [-1, -1, model.diagonal],
    [1, -1, model.diagonal],
  ];
  const neighbors: [number, number][] = [];

  for (let y = 0; y < height; y += 1) {
    for (let x = 0; x < width; x += 1) {
      const index = y * width + x;

      neighbors.length = 0;
      for (const [dx, dy, weight] of offsets) {
        const nx = x + dx;
        const ny = y + dy;
        if (nx >= 0 && ny >= 0 && nx < width) neighbors.push([ny * width + nx, weight]);
      }

      // 흰색으로 두면: 이미 정한 검정 이웃에서 열을 받는다.
      let received = 0;
      // 검정으로 찍으면: 자기 자신 + 이미 정한 흰 이웃을 더 어둡게 만든 만큼.
      let asBlack = 1;
      for (const [n, weight] of neighbors) {
        if (bits[n]) received += weight;
        else asBlack += darkness(heat[n] + weight, model) - darkness(heat[n], model);
      }
      const asWhite = darkness(received, model);

      const target = want[index];
      let error: number;
      if (Math.abs(target - asBlack) < Math.abs(target - asWhite)) {
        bits[index] = 1;
        for (const [n, weight] of neighbors) if (!bits[n]) heat[n] += weight;
        error = target - asBlack;
      } else {
        heat[index] = received;
        error = target - asWhite;
      }

      if (x + 1 < width) want[index + 1] += (error * 7) / 16;
      if (y + 1 < height) {
        if (x > 0) want[index + width - 1] += (error * 3) / 16;
        want[index + width] += (error * 5) / 16;
        if (x + 1 < width) want[index + width + 1] += error / 16;
      }
    }
  }

  return bits;
}

/**
 * 돌려서 인쇄할 사진(가로 배치)용. 번짐 모델의 세로축은 종이 이송 방향이므로
 * 시계 방향 90°로 돌린 인쇄 방향에서 디더링한 뒤 원래(보는) 방향으로 되돌린다.
 * 결과를 rotatePageCw로 돌리면 인쇄 방향에서 디더링한 것과 같다.
 */
export function ditherWithBleedRotatedCw(
  gray: Uint8Array,
  width: number,
  height: number,
  model: BleedModel,
): Uint8Array {
  const printed = new Uint8Array(width * height);
  for (let y = 0; y < height; y += 1) {
    for (let x = 0; x < width; x += 1) printed[x * height + (height - 1 - y)] = gray[y * width + x];
  }
  const bits = ditherWithBleed(printed, height, width, model);
  const out = new Uint8Array(width * height);
  for (let y = 0; y < height; y += 1) {
    for (let x = 0; x < width; x += 1) out[y * width + x] = bits[x * height + (height - 1 - y)];
  }
  return out;
}
