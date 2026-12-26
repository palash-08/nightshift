import { test, expect } from "@playwright/test";
import { Turns, wave } from "../src/turns";

const blank = new Float32Array(320);
const speech = new Float32Array(320).fill(0.1);

test("a single click and low playback leakage do not start a turn", () => {
  const turns = new Turns(16000);
  expect(turns.push(speech, false)).toBeUndefined();
  for (let i = 0; i < 100; i++) {
    expect(turns.push(new Float32Array(320).fill(0.025), true)).toBeUndefined();
  }
  expect(turns.frames.length).toBe(12);
});

test("the voice detector keeps the start of speech and ends on a pause", async () => {
  const turns = new Turns(16000);
  for (let i = 0; i < 25; i++) turns.push(blank, false);
  for (let i = 0; i < 3; i++) expect(turns.push(speech, true)).toBeUndefined();
  expect(turns.push(speech, true)).toBe("start");
  for (let i = 0; i < 31; i++) expect(turns.push(blank, false)).toBeUndefined();
  const frames = turns.push(blank, false);
  expect(frames.length).toBe(44);
  expect(turns.started).toBe(false);
  const clip = wave(frames, 16000);
  const view = new DataView(await clip.arrayBuffer());
  expect(clip.type).toBe("audio/wav");
  expect(view.getUint32(24, true)).toBe(16000);
  expect(view.getUint32(40, true)).toBe(clip.size - 44);
  expect(view.getInt16(44 + 8 * 320 * 2, true)).toBeGreaterThan(0);
});

test("discard oversized messages without submitting a partial request", () => {
  const turns = new Turns(48000);
  for (let i = 1; i < turns.limit; i++) turns.push(speech, false);
  expect(turns.push(speech, false)).toBe("too-long");
  expect(turns.frames).toHaveLength(0);
});
