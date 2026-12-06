// Synthetic analysis tests. Values in these tests are not Minecraft measurements.
import assert from "node:assert/strict";
import { mkdtemp, rm, writeFile } from "node:fs/promises";
import { join } from "node:path";
import test from "node:test";
import { analyze, daylight, readTrace, spearman, windowsFor } from "./wave-metrics.mjs";

function trace(coords, count, signal, dt = 1) {
  const frames = Array.from({length:count}, (_, i) => ({
    id: i+1, time: i*dt, event: i ? "" : "join", quality: "FULL", interval: i ? 1000*dt : 0,
    worker: i%2 ? .5 : -1, upload: i%2 ? .25 : -1, bands: i%2, sweep: i%2 ? 1 : -1,
    samples: Float64Array.from(coords.flatMap((coord,j) => {
      const value = signal(i,coord,j);
      return Array.isArray(value) ? value : [value,value,value,1];
    })),
  }));
  return {coords,frames,quality:"FULL"};
}

const close = (actual, expected, tolerance=1e-10) =>
  assert.ok(Math.abs(actual - expected) <= tolerance, actual + " differs from " + expected);
const one = [[0,0,0]];

test("tied ranks, flat coordinates, exact frame spread and step size in a 16x16 raster front", () => {
  const coords = Array.from({length:256}, (_, i) => [i%16,64,Math.floor(i/16)]);
  const run = trace(coords,25,(i,[x,y,z]) => Math.max(0,Math.min(1,(i-z)/4)), .2);
  const events = analyze(run,[{name:"sun_step",time:.2}],[],.5);
  const {cohorts:[r],costs} = events[1];
  assert.equal(r.comparable,256);
  assert.equal(r.first.spread,15);
  assert.deepEqual(r.first.rho,[0,null,1]);
  assert.deepEqual(r.peak.rho,[0,null,1]);
  close(r.largestStep,.25);
  close(r.largestRatePerSec,1.25);
  assert.equal(r.stepsMedian,4);
  assert.equal(r.reversals,0);
  close(r.earliestChangeSec,0);
  close(r.latestSettleSec,3.6);
  assert.equal(r.unconfirmedSettle,0);
  assert.equal(costs.workerSlices,12);
  close(costs.workerP95ms,.5);
  close(costs.frameP95ms,200);
  assert.equal(spearman([2,2,2],[1,2,3]),null);
  assert.equal(costs.radianceBytesMax, undefined); // Old recordings lack these counters.
  for (const f of run.frames) {
    f.radianceBytes = f.id === 5 ? 61441 : 0;
    f.radianceWrites = f.id === 5 ? 12 : 0;
    f.maskBytes = f.id === 5 ? 32768 : 0;
  }
  const measured = analyze(run,[{name:"sun_step",time:.2}])[1].costs;
  assert.equal(measured.radianceBytesMax,61441);
  assert.equal(measured.radianceBytesTotal,61441);
  assert.equal(measured.radianceWritesMax,12);
  assert.equal(measured.maskBytesMax,32768);
  assert.equal(measured.overCapFrames,1);
});

test("reversal episodes, zero-net transients, neighbors changing without a center change", () => {
  const seq = [[1,2,1.5,1.45,1.75,2,2,2],[1,1.5,1.45,1,1,1,1,1]];
  const run = trace([[0,0,0],[1,0,0]],8,(i,c,j) => [seq[j][i],1,seq[j][i],1]);
  const {cohorts:[r]} = analyze(run,[{name:"lamp_place",time:1}])[1];
  assert.equal(r.reversingCells,1); assert.equal(r.reversals,1);
  close(r.deepestDip,.55);
  assert.equal(r.comparable,1);
  assert.equal(r.returning,1); close(r.largestReturningFractionOfInitial,.5);
  assert.equal(r.centerStillChanges,r.changedIntervals);
});

test("missing values and dropped frames cannot establish a step, a stable plateau or a black crop", () => {
  const run = trace([[0,0,0],[1,0,0]],5,(i,c,j) => j && i>=2 ? NaN : i===1 ? 1 : 0);
  run.frames[3].id++; run.frames[4].id++;
  const {cohorts:[all,only],missingFrames} = analyze(run,[{name:"aperture_close",time:2},
    {name:"aperture_close-confirmed",time:2.2}],[{name:"left",x:[0,0]}])[1];
  assert.equal(missingFrames,1); assert.equal(all.comparable,0); assert.equal(all.finalBlackSec,null);
  assert.equal(only.finalBlackSec,1); assert.equal(only.firstPostConfirmationBlack,true);
  close(only.blackDelayFromConfirmationSec,.8);
  const missing = trace(one,5,i => [0,NaN,.5,1,1][i]);
  const {cohorts:[c]} = analyze(missing,[{name:"lamp_place",time:1}])[1];
  assert.equal(c.comparable,0); assert.equal(c.largestStep,null);
  close(c.earliestChangeSec,1);
});

test("a short final hold is reported as unconfirmed and no pre-join zero is invented", () => {
  const run = trace(one,4,i=>[0,.1,.8,1][i],.2);
  const [join,event] = analyze(run,[{name:"sun_step",time:.2}]);
  assert.equal(join.cohorts[0].first.cells,0);
  assert.equal(event.cohorts[0].latestSettleSec,null);
  assert.equal(event.cohorts[0].unconfirmedSettle,1);
});

test("60 second daylight window measures a six-second residual pulse on a drifting baseline", () => {
  const count = 1301;
  const run = trace(one,count,i => 2 + .002*i/20 + .04*Math.cos(2*Math.PI*i/120),.05);
  const window = windowsFor(run,[{name:"daylight",time:.5},{name:"end",time:64}])[1];
  close(window.frames.at(-1).time-window.frames[0].time,59.95);
  const pulse = daylight(window.frames,0);
  close(pulse.amplitudeFraction,.04/2.06,.001);
  close(pulse.period,6,.15);
  const drift = trace(one,301,i=>.5+.001*i,.2);
  assert.deepEqual(daylight(drift.frames,0),{amplitudeFraction:0,period:null});
  assert.equal(daylight(trace(one,20,()=>0).frames,0),null);
});

test("parse recorder CSV including unavailable receivers, absolute timestamps and shuffled world rows", async () => {
  const dir = await mkdtemp(".wave-metrics-test-");
  try {
    const header = "frame,time_ns,interval_ns,event,quality,bands,sweep,worker_ns,upload_ns,x,y,z,state,center_y,mean_y,bounce1_y,bounce2_y,coverage";
    const body = [header,
      "1,99999999999999992,0,join,FAST,0,-1,-1,-1,10,4,9,pending,,,,,0",
      "1,99999999999999992,0,join,FAST,0,-1,-1,-1,11,4,9,outside,,,,,0",
      "2,100000000000000007,15,,FAST,1,0,3,4,11,4,9,valid,0.51,0.5,0.04,0.31,0.8",
      "2,100000000000000007,15,,FAST,1,0,3,4,10,4,9,revoked,0,0,0,0,1"];
    const file = join(dir,"trace.csv");
    await writeFile(file,body.join("\n"));
    const run = await readTrace(file);
    assert.deepEqual(run.coords,[[10,4,9],[11,4,9]]);
    close(run.frames[1].time,15e-9,1e-17);
    assert.ok(Number.isNaN(run.frames[0].samples[0]));
    close(run.frames[1].samples[4],.5);
    close(run.frames[1].samples[6],.35);
    const faded = [header + ",displayed_target_indirect_y",
      "1,0,0,join,FAST,1,1,3,4,10,4,9,valid,0,0,0.04,0.31,0,0",
      "2,100000000,100000000,,FAST,0,-1,-1,-1,10,4,9,valid,.05,.05,.04,.31,.1,.035",
      "3,200000000,100000000,,FAST,0,-1,-1,-1,10,4,9,valid,.1,.1,.04,.31,.2,.07"];
    await writeFile(file, faded.join("\n"));
    const blended = await readTrace(file);
    close(blended.frames[0].samples[2], 0);
    close(blended.frames[1].samples[2], .035);
    await writeFile(file,body.slice(0,-1).join("\n"));
    await assert.rejects(readTrace(file),/Incomplete final grid/);
  } finally { await rm(dir,{recursive:true,force:true}); }
});
