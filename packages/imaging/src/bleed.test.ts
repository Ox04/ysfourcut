import { describe, expect, it } from 'vitest';
import { ditherFloydSteinberg } from './dither';
import { ditherWithBleed, simulateBleed, type BleedModel } from './bleed';

const MODEL: BleedModel = { vertical: 0.65, horizontal: 0.1 };
const mean = (values: Float32Array) => values.reduce((sum, value) => sum + value, 0) / values.length;

describe('simulateBleed', () => {
  it('fills a white row sandwiched between black rows (measured on paper)', () => {
    // 3×3: 가운데 행만 흰색
    const bits = Uint8Array.from([1, 1, 1, 0, 0, 0, 1, 1, 1]);
    const out = simulateBleed(bits, 3, 3, MODEL);
    expect(out[4]).toBe(1);
    expect(out[0]).toBe(1);
  });
});

describe('ditherWithBleed', () => {
  it('prints the requested midtone where plain error diffusion goes nearly black', () => {
    const size = 48;
    const gray = new Uint8Array(size * size).fill(128); // 약 50%
    const plain = mean(simulateBleed(ditherFloydSteinberg(gray, size, size), size, size, MODEL));
    const aware = mean(simulateBleed(ditherWithBleed(gray, size, size, MODEL), size, size, MODEL));
    expect(plain).toBeGreaterThan(0.9);
    expect(Math.abs(aware - 0.5)).toBeLessThan(0.05);
  });

  it('keeps pure white and pure black', () => {
    expect(Array.from(ditherWithBleed(new Uint8Array(16).fill(255), 4, 4, MODEL)).every((v) => v === 0)).toBe(true);
    expect(Array.from(ditherWithBleed(new Uint8Array(16).fill(0), 4, 4, MODEL)).every((v) => v === 1)).toBe(true);
  });
});
