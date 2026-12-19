// 감열 번짐 모델과 그 모델을 아는 디더링. DOM에 의존하지 않는다.
//
// 실측(CPP-3000 번짐 시험지 스캔): 흰 점은 위·아래(종이 이송 방향) 검정 이웃 하나마다 vertical,
// 좌·우(헤드 방향) 검정 이웃 하나마다 horizontal만큼 어두워지고 1에서 멈춘다.
// 일반 오차 확산은 이 번짐을 모르고 체커 무늬를 만들어 중간 회색이 검정으로 뭉갠다.

export type BleedModel = {
  /** 위·아래 검정 이웃 하나당 흰 점이 얻는 어둡기(0~1) */
  vertical: number;
  /** 좌·우 검정 이웃 하나당 흰 점이 얻는 어둡기(0~1) */
  horizontal: number;
};

/** 종이에서 보일 어둡기(0 흰색 ~ 1 검정)를 비트(1 = 검정)로부터 예측한다. 미리보기용이다. */
export function simulateBleed(bits: Uint8Array, width: number, height: number, model: BleedModel): Float32Array {
  const out = new Float32Array(width * height);
  const at = (x: number, y: number) => (x < 0 || y < 0 || x >= width || y >= height ? 0 : bits[y * width + x]);

  for (let y = 0; y < height; y += 1) {
    for (let x = 0; x < width; x += 1) {
      const index = y * width + x;
      out[index] = bits[index]
        ? 1
        : Math.min(
            1,
            model.vertical * (at(x, y - 1) + at(x, y + 1)) + model.horizontal * (at(x - 1, y) + at(x + 1, y)),
          );
    }
  }

  return out;
}

/**
 * 번짐을 아는 Floyd–Steinberg(모델 기반 오차 확산). 점마다 검정·흰색 중 번진 결과가 원하는 어둡기에
 * 더 가까운 쪽을 고르고, 그 예측값과의 차이를 확산한다. 이웃 효과는 나중에 정해지는 점 쪽에서 한 번만 센다.
 * 같은 입력이면 항상 같은 결과다.
 */
export function ditherWithBleed(gray: Uint8Array, width: number, height: number, model: BleedModel): Uint8Array {
  // 원하는 어둡기(0~1)에 오차를 누적한다.
  const want = new Float32Array(gray.length);
  for (let index = 0; index < gray.length; index += 1) want[index] = (255 - gray[index]) / 255;

  const bits = new Uint8Array(width * height);
  /** 지금까지 예측한 각 점의 어둡기 */
  const printed = new Float32Array(width * height);

  for (let y = 0; y < height; y += 1) {
    for (let x = 0; x < width; x += 1) {
      const index = y * width + x;
      const up = y > 0 ? index - width : -1;
      const left = x > 0 ? index - 1 : -1;
      const upBlack = up >= 0 && bits[up] === 1;
      const leftBlack = left >= 0 && bits[left] === 1;

      // 흰색으로 두면: 이미 정한 위·왼쪽 검정에서 번져 온다.
      const asWhite = Math.min(1, (upBlack ? model.vertical : 0) + (leftBlack ? model.horizontal : 0));
      // 검정으로 찍으면: 자기 자신 + 위·왼쪽 흰 점을 더 어둡게 만든 만큼.
      const addUp = up >= 0 && !upBlack ? Math.min(1, printed[up] + model.vertical) - printed[up] : 0;
      const addLeft = left >= 0 && !leftBlack ? Math.min(1, printed[left] + model.horizontal) - printed[left] : 0;
      const asBlack = 1 + addUp + addLeft;

      const target = want[index];
      const black = Math.abs(target - asBlack) < Math.abs(target - asWhite);
      let error: number;
      if (black) {
        bits[index] = 1;
        printed[index] = 1;
        if (addUp) printed[up] += addUp;
        if (addLeft) printed[left] += addLeft;
        error = target - asBlack;
      } else {
        printed[index] = asWhite;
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
