import test from "node:test";
import assert from "node:assert/strict";
import { analyzeCell, frameTick, startTick } from "./release-trace.mjs";

const cell = {id: "0,2,1", x: 0, y: 2, z: 1};
const at = (center, target, weight) => ({center, target, weight, b1: target, b2: 0});

function draw(relative, sweep = -1, complete = false) {
  return {relative, ms: relative * 40, interval: 40, tier: "FULL", tick: 10 * (relative + 2),
    phase: 0.6, packet: 7, received: 0, domainY: 0, domainZ: -1, complete,
    writes: sweep >= 0 ? 1 : 0, sweep};
}

test("decode the integer clock and start from the shared fractional uniform", () => {
  assert.equal(frameTick(1000.91 / 252, 0.91), 1000);
  assert.equal(startTick(1010, 0.91, (9 + 0.91) / 252), 1001);
});

test("an early retarget follows its resumed upload and its largest displayed step can follow later", () => {
  const w = 9.6 / 252;
  const frames = [draw(-1), draw(0), draw(1, 1), draw(2), draw(3, 6), draw(4), draw(5, -1, true)];
  const samples = [at(0,0,1), at(0,0,1), at(0,1,0), at(w,1,w),
    at(0.08,2,0), at(0.08 * (1 - w) + 2 * w,2,w), at(2,2,1)];
  const {rows, result} = analyzeCell(cell, samples, frames);
  assert.deepEqual(rows.map(r => [r.packet_received_draw, r.upload_draw, r.start_tick, r.observed_release]),
    [[0,1,31,"upload-tick"], [0,3,51,"upload-tick"]]);
  assert.equal(result.first_draw, 2);
  assert.equal(result.restarts, 1);
  assert.equal(result.peak_draw_writes, 0);
});

test("final-only receivers submitted on different draws start together at completion", () => {
  const w = 9.6 / 252;
  const frames = [draw(-1), draw(0, 6), draw(1, 6), draw(2, 6, true), draw(3, -1, true), draw(4, -1, true)];
  for (const upload of [0,1,2]) {
    const samples = frames.map(f => {
      if (f.relative < upload) return at(0,0,1);
      if (f.relative < 3) return at(0,1,0);
      return f.relative === 3 ? at(w,1,w) : at(1,1,1);
    });
    const {rows, result} = analyzeCell(cell, samples, frames);
    assert.deepEqual([rows[0].upload_draw, rows[0].first_possible_release_draw, rows[0].start_tick,
      rows[0].observed_release, result.first_draw], [upload,2,41,upload === 2 ? "upload-and-completion-tick" : "completion-tick",3]);
  }
});

test("a replaced endpoint with no visible sample has no inferred start", () => {
  const frames = [draw(-1), draw(0,1), draw(1,6), draw(2), draw(3,-1,true)];
  const w = 9.6 / 252;
  const {rows, result} = analyzeCell(cell, [at(0,0,1), at(0,1,0), at(0,2,0), at(2*w,2,w), at(2,2,1)], frames);
  assert.equal(rows[0].start_tick, null);
  assert.equal(rows[0].observed_release, "unobserved");
  assert.equal(result.first_draw, 2);
});
