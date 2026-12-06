// Reduce the opt-in packed atlas recorder on the fixed-camera block-edit plans.
import { readFile, writeFile, mkdir } from "node:fs/promises";
import { join } from "node:path";
import { pathToFileURL } from "node:url";
import { readTrace } from "../wave-metrics.mjs";

const mean = (frame, cell) => frame.samples[cell * 4];
const center = (frame, cell) => frame.samples[cell * 4 + 1];
const inside = (v, a, b) => v >= a && v <= b;
const finite = Number.isFinite;

export function regionsOf(regions, [x,,z]) {
  return Object.entries(regions)
    .filter(([, [x0,z0,x1,z1]]) => inside(x,x0,x1) && inside(z,z0,z1))
    .map(([name]) => name);
}

const largest = xs => xs.length ? Math.max(...xs) : null;
function percentile(xs, q) {
  if (!xs.length) return null;
  const a = xs.toSorted((a,b) => a-b), n = (a.length - 1) * q, i = Math.floor(n);
  return a[i] + (n - i) * (a[Math.ceil(n)] - a[i]);
}

export function costs(frames) {
  const intervals = frames.map(f => f.interval).filter(v => v > 0);
  const worker = frames.map(f => f.worker).filter(v => v >= 0);
  if (frames.some(f => !Number.isInteger(f.radianceBytes) || !Number.isInteger(f.radianceWrites))) {
    throw new Error("Missing packed-atlas transfer counters");
  }
  return {frames:frames.length, frame_p50_ms:percentile(intervals,.5), frame_p95_ms:percentile(intervals,.95),
    frame_p99_ms:percentile(intervals,.99), worker_slices:worker.length, worker_p95_ms:percentile(worker,.95),
    worker_sum_ms:worker.reduce((a,b) => a+b,0), radiance_bytes:frames.reduce((a,f) => a + f.radianceBytes,0),
    radiance_writes:frames.reduce((a,f) => a + f.radianceWrites,0),
    max_radiance_bytes:largest(frames.map(f => f.radianceBytes)),
    max_mask_bytes:largest(frames.map(f => f.maskBytes)),
    over_cap_frames:frames.filter(f => f.radianceBytes > 60 * 1024 || f.maskBytes > 32 * 1024).length};
}

const abs = Math.abs;
export function cellResponse(before, frames, cell, command, confirmed) {
  const pre = mean(before,cell), final = mean(frames.at(-1),cell);
  const r = {pre, final, observed:0, continuous:true, classification:"unobserved", max_departure:null,
    max_relative_departure:null, went_black:null, first_change_cmd_ms:null, first_change_confirm_ms:null,
    within_2pct_final_cmd_ms:null, within_2pct_final_confirm_ms:null, max_step_net:null,
    reversal_count:null, max_reversal_net:null, overshoot_net:null,
    first_confirmed_black:null, stable_black_confirm_ms:null, endpoint_stable:false};
  const firstConfirmed = frames.find(f => f.time >= confirmed);
  const exactBlack = f => f.bound && mean(f,cell) === 0 && center(f,cell) === 0;
  const known = f => f.bound && finite(mean(f,cell)) && finite(center(f,cell));
  const values = frames.map(f => mean(f,cell));
  r.observed = frames.filter(known).length;
  r.continuous = known(before) && r.observed === frames.length &&
    frames.every((f,i) => f.id === (i ? frames[i-1] : before).id + 1);
  const firstConfirmedKnown = firstConfirmed && known(firstConfirmed);
  r.first_confirmed_black = firstConfirmedKnown ? exactBlack(firstConfirmed) : null;
  const post = frames.filter(f => f.time >= confirmed);
  r.post_confirm_unknown = post.filter(f => !known(f)).length;
  // A later unavailable sample interrupts proof of continuous black, even if the
  // first confirmed sample and the eventual stable endpoint were exactly zero.
  let blackSince = null, previousId = null;
  for (const f of post) {
    if (previousId !== null && f.id !== previousId+1) blackSince = null;
    if (exactBlack(f)) blackSince ??= f.time;
    else blackSince = null;
    previousId = f.id;
  }
  if (blackSince !== null) r.stable_black_confirm_ms = (blackSince-confirmed)*1000;
  if (!known(before) || !known(frames.at(-1))) return r;
  const delta = final - pre, net = abs(delta);
  r.classification = (pre === 0 ? final === 0 : net < .01 * abs(pre)) ? "unaffected" : "affected";
  const observed = frames.filter(known);
  r.max_departure = Math.max(...observed.map(f => abs(mean(f,cell)-pre)));
  r.max_relative_departure = pre > 0 ? r.max_departure / pre : null;
  // A single observed zero proves a blackout. A gap prevents certifying its absence.
  r.went_black = pre > 0 && observed.some(exactBlack) ? true : r.continuous ? false : null;
  const endTime = frames.at(-1).time;
  const lastDifferent = frames.findLastIndex(f => !known(f) || mean(f,cell) !== final);
  r.endpoint_stable = endTime - frames[lastDifferent+1].time >= .5;
  const changeIndex = frames.findIndex(f => known(f) && mean(f,cell) !== pre);
  const prefix = frames.slice(0,changeIndex+1);
  if (prefix.length && prefix.every((f,i) => known(f) && f.id === (i ? prefix[i-1] : before).id + 1)) {
    const change = frames[changeIndex];
    r.first_change_cmd_ms = (change.time-command)*1000;
    r.first_change_confirm_ms = (change.time-confirmed)*1000;
  }
  if (!net) return r;
  // A continuously observed terminal run certifies settlement after the last gap.
  let within = null;
  for (const [i,f] of frames.entries()) {
    if (i && f.id !== frames[i-1].id+1) within = null;
    if (known(f) && abs(mean(f,cell)-final) <= .02*abs(final)) within ??= f;
    else within = null;
  }
  if (within && r.endpoint_stable && endTime-within.time >= .5) {
    r.within_2pct_final_cmd_ms = (within.time-command)*1000;
    r.within_2pct_final_confirm_ms = (within.time-confirmed)*1000;
  }
  if (!r.continuous) return r;
  const direction = Math.sign(delta);
  let high = 0, previous = 0, step = 0, reversal = 0, reversals = 0, overshoot = 0;
  let retracing = false;
  for (const value of values) {
    const progress = (value-pre)*direction / net;
    step = Math.max(step, abs(progress-previous));
    high = Math.max(high,progress);
    reversal = Math.max(reversal,high-progress);
    overshoot = Math.max(overshoot,progress-1,-progress);
    if (progress < previous) {
      if (!retracing) reversals++;
      retracing = true;
    } else if (progress > previous) retracing = false;
    previous = progress;
  }
  Object.assign(r,{max_step_net:step, reversal_count:reversals, max_reversal_net:reversal, overshoot_net:overshoot});
  return r;
}

export function summarize(rows) {
  const retained = rows.filter(r => r.classification === "unaffected" && r.pre > 0);
  const updated = rows.filter(r => r.classification === "affected");
  const max = (xs,k) => largest(xs.map(r => r[k]).filter(finite));
  return {cells:rows.length, unavailable:rows.filter(r => !r.continuous).length,
    endpoints_unsettled:rows.filter(r => r.classification === "unsettled").length,
    unaffected:rows.filter(r => r.classification === "unaffected").length, unaffected_pre_lit:retained.length,
    unaffected_black:retained.filter(r => r.went_black === true).length,
    unaffected_black_unknown:retained.filter(r => r.went_black === null).length,
    unaffected_max_departure:max(retained,"max_relative_departure"),
    affected:updated.length, latest_first_change_cmd_ms:max(updated,"first_change_cmd_ms"),
    latest_settle_cmd_ms:max(updated,"within_2pct_final_cmd_ms"), unsettled_affected:updated.filter(r => r.within_2pct_final_cmd_ms === null).length,
    shape_observed:updated.filter(r => r.continuous).length, largest_step_net:max(updated,"max_step_net"), largest_reversal_net:max(updated,"max_reversal_net"),
    reversing_cells:updated.filter(r => r.reversal_count > 0).length, largest_overshoot_net:max(updated,"overshoot_net")};
}

export function markers(input, epoch) {
  const result = new Map();
  for (const line of input.trim().split(/\r?\n/)) {
    const [name,stamp] = line.split("\t");
    if (result.has(name)) throw new Error("Duplicate marker " + name);
    result.set(name,Number(BigInt(stamp) - epoch) / 1e9);
  }
  return result;
}

function tsv(rows) {
  const keys = Object.keys(rows[0]);
  return [keys,...rows.map(r => keys.map(k => r[k] == null || (typeof r[k] === "number" && !finite(r[k])) ? "" : r[k]))]
    .map(row => row.join("\t")).join("\n") + "\n";
}

async function main() {
  const [manifest,fixture,dir,out] = process.argv.slice(2);
  if (!manifest || !fixture || !dir || !out) {
    throw new Error("Usage: node edit-metrics.mjs FIXTURES_JSON FIXTURE CAPTURE NEW_OUTPUT_DIRECTORY");
  }
  const registry = JSON.parse(await readFile(manifest,"utf8"));
  const {events:editEvents,regions} = registry[fixture] ?? {};
  if (!editEvents?.length || !regions || !Object.keys(regions).length) throw new Error("Unknown or empty fixture " + fixture);
  const run = await readTrace(join(dir,"atlas.csv"));
  const grid = registry.grid;
  if (run.coords.length !== grid.width*grid.depth || run.coords.some(([x,y,z]) =>
    y !== grid.y || !inside(x,grid.x,grid.x+grid.width-1) || !inside(z,grid.z,grid.z+grid.depth-1))) {
    throw new Error("Trace coordinates do not match the registered fixture grid");
  }
  const marks = markers(await readFile(join(dir,"windows.tsv"),"utf8"),run.epoch);
  const times = (...names) => names.map(n => {
    if (!marks.has(n)) throw new Error("Missing marker " + n);
    return marks.get(n);
  });
  const window = (start,stop) => {
    const frames = run.frames.filter(f => f.time >= start && f.time < stop);
    if (!frames.length || run.frames.at(-1).time < stop || frames.some((f,i) => i && f.id !== frames[i-1].id+1)) {
      throw new Error("Incomplete frame window " + start + ".." + stop);
    }
    return frames;
  };
  const [noStart,noStop] = times("no-edit-start","no-edit-end");
  const noEdit = window(noStart,noStop);
  const cells = [], events = [], costsByEvent = [];
  for (const [index,event] of editEvents.entries()) {
    const next = editEvents[index+1];
    const [command,confirmed,settled,end] = times(event,event+"-confirmed","settled-"+event,next ? "pre-"+next : "end");
    if (!(command <= confirmed && confirmed < settled && settled < end)) throw new Error("Out-of-order markers for " + event);
    const before = run.frames.findLast(f => f.time < command);
    const frames = window(command,end);
    const first = frames.find(f => f.time >= confirmed);
    if (!before || !first) throw new Error("No pre-edit / confirmed frame for " + event);
    const rows = run.coords.map((coord,i) => ({event, x:coord[0], y:coord[1], z:coord[2], regions:regionsOf(regions,coord).join(","),
      ...cellResponse(before,frames,i,command,confirmed)}));
    const startPrior = run.frames.findLastIndex(f => f.time <= before.time-.5);
    const prior = startPrior < 0 ? [] : run.frames.slice(startPrior,run.frames.indexOf(before)+1);
    for (const [i,r] of rows.entries()) {
      r.pre_stable = prior.length > 1 && before.time-prior[0].time >= .5 &&
        prior.every(f => f.bound && mean(f,i) === r.pre);
      if (r.classification !== "unobserved" && (!r.pre_stable || !r.endpoint_stable)) r.classification = "unsettled";
    }
    cells.push(...rows);
    const dark = event === "aperture_close" || event === "lamp_remove";
    for (const group of ["all",...Object.keys(regions)]) {
      const selected = rows.filter(r => group === "all" || r.regions.split(",").includes(group));
      if (!selected.length) throw new Error("Registered region contains no grid samples: " + group);
      const verified = dark && ["closed_room","source_less_room"].includes(group);
      const settled = verified && selected.every(r => r.stable_black_confirm_ms !== null);
      events.push({event, group, ...summarize(selected),
        first_confirmed_frame:first.id, first_atlas_confirm_ms:(first.time-confirmed)*1000,
        closed_pre_lit:verified ? selected.filter(r => r.pre > 0).length : null,
        closed_with_observation_gap:verified ? selected.filter(r => r.post_confirm_unknown > 0).length : null,
        closed_first_black:verified ? selected.every(r => r.first_confirmed_black === true) : null,
        closed_stable_black_confirm_ms:settled ? largest(selected.map(r => r.stable_black_confirm_ms)) : null});
    }
    // Total activity uses each full marked edit. The paired cost rows use equal wall durations.
    const seconds = Math.min(end-command,noStop-noStart);
    for (const [kind,sample,start,stop] of [
      ["event_full",frames,command,end],
      ["event_matched",window(command,command+seconds),command,command+seconds],
      ["no_edit_matched",noEdit.filter(f => f.time < noStart+seconds),noStart,noStart+seconds],
    ]) costsByEvent.push({event,kind,seconds:stop-start,...costs(sample)});
  }
  await mkdir(out);
  for (const [name,rows] of [["cells",cells],["events",events],["cost",costsByEvent]]) {
    await writeFile(join(out,name+".tsv"),tsv(rows));
  }
}
if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  main().catch(e => { console.error(e.message); process.exitCode = 1; });
}
