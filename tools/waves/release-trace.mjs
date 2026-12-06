import { createReadStream } from "node:fs";
import { mkdir, mkdtemp, open, readFile, rename, rm, writeFile } from "node:fs/promises";
import { dirname, join } from "node:path";
import { createInterface } from "node:readline";
import { pathToFileURL } from "node:url";

const STEPS = 252;
const STAGES = { FAST: 4, FULL: 6 };
const fields = ["frame", "time_ns", "interval_ns", "quality", "worker_ns", "worker_sweeps", "upload_ns",
  "sweep", "domain_y", "domain_z", "cells", "radiance_writes", "bands", "complete",
  "x", "y", "z", "bound", "state", "center_y", "target_center_y", "bounce1_y", "bounce2_y",
  "transition_weight", "display_clock", "display_phase", "displayed_target_indirect_y"];

function tsv(records) {
  if (!records.length) return "";
  const keys = Object.keys(records[0]);
  return [keys.join("\t"), ...records.map(r => keys.map(k => r[k] ?? "").join("\t"))].join("\n") + "\n";
}

function parseTsv(raw) {
  const [header, ...lines] = raw.trimEnd().split(/\r?\n/);
  const keys = header.split("\t");
  return lines.map(line => Object.fromEntries(line.split("\t").map((value, i) => [keys[i], value])));
}

function key(x, y, z) { return [x, y, z].join(","); }

// Read the integer part from the separately recorded fractional phase. Rounding clock*252
// alone would move a start by one tick on frames in the latter half of the tick.
export function frameTick(clock, phase) { return Math.round(clock * STEPS - phase); }

export function startTick(tick, phase, weight) {
  if (!(weight > 0 && weight < 1)) throw new Error("A partial transition is required");
  return tick - Math.round(weight * STEPS - phase);
}

// Only endpoint or mask changes observable at the sampled upward face can establish a
// retarget. A byte-identical physical transfer is indistinguishable from no transfer.
function retargeted(previous, sample) {
  return previous && (sample.target !== previous.target || sample.b1 !== previous.b1 ||
    sample.b2 !== previous.b2 || sample.weight === 0 && previous.weight > 0);
}

export function analyzeCell(cell, samples, frames) {
  if (samples.length !== frames.length || samples.length < 3) throw new Error("Incomplete cell " + cell.id);
  const zero = frames.findIndex(f => f.relative === 0);
  if (zero < 1 || samples[zero - 1].center !== 0 || samples[zero - 1].target !== 0 || !(samples.at(-1).center > 0)) {
    throw new Error("Expected a dark-to-positive registered receiver " + cell.id);
  }
  if (!frames.at(-1).complete || samples.at(-1).weight !== 1) throw new Error("Unsettled receiver " + cell.id);
  const changes = [];
  const finalSweep = STAGES[frames[zero].tier];
  if (finalSweep === undefined) throw new Error("Unknown quality tier");
  let early = false;
  let peak = zero, peakStep = 0, first = -1, settle = zero, reverse = 0, overshoot = 0;
  const net = samples.at(-1).center;
  for (let i = zero; i < samples.length; i++) {
    const sample = samples[i], prior = samples[i - 1], f = frames[i];
    if (retargeted(prior, sample) && sample.weight === 0) {
      if (f.writes === 0 || f.sweep < 0 || f.packet === 0) throw new Error("Endpoint outside accepted packet");
      const isEarly = f.sweep < finalSweep;
      if (f.sweep > finalSweep || isEarly && early) throw new Error("Unexpected REOPEN sequence for " + cell.id);
      let rule = "warm-final";
      if (isEarly) rule = "early-row";
      else if (early) rule = "early-recipient-final-row";
      changes.push({ i, rule });
      early ||= isEarly;
    }
    const step = sample.center - prior.center;
    if (Math.abs(step) > Math.abs(peakStep)) { peak = i; peakStep = step; }
    if (first < 0 && sample.center > 0) first = i;
    if (Math.abs(sample.center - net) > 0.02 * net) settle = i + 1;
    reverse = Math.max(reverse, -step / net);
    overshoot = Math.max(overshoot, sample.center / net - 1);
  }
  const rows = changes.map(({i, rule}, n) => {
    const f = frames[i], s = samples[i];
    const stop = changes[n + 1]?.i ?? samples.length;
    let start = null, visible = null;
    for (let j = i; j < stop; j++) {
      if (samples[j].weight > 0 && samples[j].weight < 1) {
        start = startTick(frames[j].tick, frames[j].phase, samples[j].weight);
        visible = frames[j].relative;
        break;
      }
    }
    const possible = start === null ? [] : frames.slice(i, stop).filter(draw =>
      draw.relative <= visible && draw.tick + Number(draw.phase > 0) === start);
    if (start !== null && !possible.length) throw new Error("Unobserved release tick for " + cell.id);
    const uploadTick = f.tick + Number(f.phase > 0);
    let release = "unobserved";
    if (start !== null) {
      const onCompletion = possible.some(draw => draw.complete);
      if (start === uploadTick && onCompletion) release = "upload-and-completion-tick";
      else if (start === uploadTick) release = "upload-tick";
      else if (onCompletion) release = "completion-tick";
      else release = "delayed-tick";
    }
    return { x: cell.x, y: cell.y, z: cell.z, sweep: f.sweep, band_y: cell.y - f.domainY,
      band_z: cell.z - f.domainZ, packet: f.packet, packet_received_draw: f.received, upload_draw: f.relative,
      upload_ms: f.ms, upload_clock_tick: f.tick, upload_next_tick: uploadTick, start_tick: start,
      first_active_draw: visible, first_possible_release_draw: possible[0]?.relative,
      last_possible_release_draw: possible.at(-1)?.relative, observed_release: release, rule,
      center_y: s.center, target_y: s.target, bounce1_y: s.b1,
      bounce2_y: s.b2, weight: s.weight, outgoing_center_y: s.center - s.weight * s.target };
  });
  const positive = changes.find(({i}) => samples[i].target > 0);
  if (!positive || first < 0) throw new Error("Missing positive target for " + cell.id);
  return { rows, result: { x: cell.x, y: cell.y, z: cell.z, first_positive_sweep: frames[positive.i].sweep,
    first_positive_target_draw: frames[positive.i].relative, first_positive_rule: positive.rule,
    first_draw: frames[first].relative, first_ms: frames[first].ms, peak_draw: frames[peak].relative,
    peak_ms: frames[peak].ms, peak_draw_writes: frames[peak].writes,
    peak_draw_cell_retarget: changes.some(c => c.i === peak), peak_interval_ms: frames[peak].interval,
    settle_draw: frames[settle].relative, settle_ms: frames[settle].ms,
    restarts: changes.length - 1,
    endpoint_changes: rows.length, peak_step_net: Math.abs(peakStep) / net, reversal_net: reverse,
    overshoot_net: overshoot, settled_center_y: net } };
}

async function writeTrace(capture, event, selection, output) {
  const [rawCells, log, windows] = await Promise.all([readFile(selection, "utf8"),
    readFile(join(capture, "client.log"), "utf8"), readFile(join(capture, "windows.tsv"), "utf8")]);
  const cells = new Map();
  for (const r of parseTsv(rawCells)) {
    if (r.event !== event || r.classification !== "affected" || r.continuous !== "true") continue;
    const id = key(r.x, r.y, r.z);
    if (cells.has(id)) throw new Error("Duplicate receiver " + id);
    cells.set(id, {id, x: +r.x, y: +r.y, z: +r.z, samples: [],
      zeroPrimary: r.restored_primary_y != null && r.restored_primary_y.trim() !== "" && +r.restored_primary_y === 0});
  }
  if (!cells.size) throw new Error("No continuous affected receivers: " + event);
  const match = [...log.matchAll(/GI EDIT OBSERVED ([\w-]+)-frame-exact ns=(\d+) previous=(\d+)/g)]
    .filter(m => m[1] === event);
  if (match.length !== 1) throw new Error("Missing unique render observation: " + event);
  const stamp = BigInt(match[0][2]), previous = BigInt(match[0][3]);
  const marks = new Map(windows.trim().split(/\r?\n/).map(line => line.split("\t")));
  const end = BigInt(marks.get("settled-" + event));
  if (!(previous < stamp && stamp < end)) throw new Error("Disordered render window");

  const frames = [];
  const series = await open(join(output, "series.tsv"), "wx");
  let block = "draw\tms\tx\ty\tz\tclock_tick\tphase\tweight\tcenter_y\ttarget_y\tincoming_center_y\toutgoing_center_y\tincoming_indirect_center_y\toutgoing_indirect_center_y\tdisplayed_target_indirect_y\tbounce1_y\tbounce2_y\n";
  const input = createReadStream(join(capture, "atlas.csv"));
  const reader = createInterface({input, crlfDelay: Infinity});
  let columns, frame, firstId, packet = 0, received = null, wrap = 0, prevClock = null;
  try {
    for await (const line of reader) {
      if (!columns) {
        columns = Object.fromEntries(line.split(",").map((name, i) => [name, i]));
        for (const name of fields) if (!(name in columns)) throw new Error("Missing column " + name);
        continue;
      }
      const a = line.split(",");
      const v = name => a[columns[name]];
      const time = BigInt(v("time_ns"));
      if (time < previous) continue;
      if (time > end) break;
      const id = Number(v("frame"));
      if (!frame || frame.id !== id) {
        if (frame && id !== frame.id + 1) throw new Error("Missing draw after " + frame.id);
        if (time >= stamp && firstId === undefined) {
          firstId = id;
          for (const prior of frames) prior.relative = prior.id - firstId;
        }
        const relative = firstId === undefined ? -1 : id - firstId;
        if (relative >= 0 && Number(v("worker_ns")) >= 0) { packet++; received = relative; }
        const clock = Number(v("display_clock")), phase = Number(v("display_phase"));
        if (prevClock !== null && prevClock - clock > 512) wrap += 1024;
        prevClock = clock;
        frame = {id, relative, ms: Number(time - stamp) / 1e6, interval: Number(v("interval_ns")) / 1e6,
          tier: v("quality"), tick: frameTick(clock + wrap, phase), phase, packet, received,
          worker_ns: +v("worker_ns"), completed_sweeps: +v("worker_sweeps"), upload_ns: +v("upload_ns"),
          sweep: +v("sweep"), cells: +v("cells"), writes: +v("radiance_writes"), bands: +v("bands"),
          domainY: +v("domain_y"), domainZ: +v("domain_z"), complete: v("complete") === "true"};
        frames.push(frame);
      }
      const cell = cells.get(key(v("x"), v("y"), v("z")));
      if (!cell) continue;
      if (cell.samples.length !== frames.length - 1 || v("bound") !== "true" ||
        !["revoked", "valid"].includes(v("state"))) throw new Error("Discontinuous receiver " + cell.id);
      const scalar = name => {
        const raw = v(name);
        const value = Number(raw);
        if (!raw || !Number.isFinite(value)) throw new Error("Invalid " + name + " for " + cell.id);
        return value;
      };
      const sample = {center: scalar("center_y"), target: scalar("target_center_y"), weight: scalar("transition_weight"),
        b1: scalar("bounce1_y"), b2: scalar("bounce2_y")};
      const prior = cell.samples.at(-1);
      if (!prior) cell.historyWithoutBounce = sample.center === 0 && sample.target === 0;
      else if (retargeted(prior, sample) && sample.weight === 0) {
        // With zero incoming weight a black center certifies an empty outgoing
        // contribution, even when a superseded packed target had nonzero bounce.
        cell.historyWithoutBounce = sample.center === 0 ||
          (cell.historyWithoutBounce && prior.b1 === 0 && prior.b2 === 0);
      }
      cell.samples.push(sample);
      const incoming = sample.weight * sample.target;
      const outgoing = sample.center - incoming;
      // The history texel combines direct and indirect. An initially dark receiver can
      // certify a bounce-free predecessor; a fixture can independently certify zero primary.
      let outgoingIndirect = null;
      if (cell.historyWithoutBounce || sample.weight === 1) outgoingIndirect = 0;
      else if (cell.zeroPrimary) outgoingIndirect = outgoing;
      const values = [frame.relative, frame.ms, cell.x, cell.y, cell.z, frame.tick, frame.phase, sample.weight,
        sample.center, sample.target, incoming, outgoing, sample.weight * (sample.b1 + sample.b2), outgoingIndirect,
        v("displayed_target_indirect_y"), sample.b1, sample.b2];
      block += values.join("\t") + "\n";
      if (block.length >= 65536) {
        await series.writeFile(block);
        block = "";
      }
    }
    await series.writeFile(block);
  } finally {
    reader.close();
    input.destroy();
    await series.close();
  }
  if (frames.filter(f => f.relative < 0).length !== 1) throw new Error("Expected one pre-edit draw");
  const uploads = [], results = [];
  for (const cell of cells.values()) {
    const {rows, result} = analyzeCell(cell, cell.samples, frames);
    uploads.push(...rows);
    results.push(result);
  }
  await Promise.all([["draws", frames], ["uploads", uploads], ["cells", results]]
    .map(([name, data]) => writeFile(join(output, name + ".tsv"), tsv(data))));
}

export async function traceRelease(capture, event, selection, output) {
  await mkdir(dirname(output), {recursive: true});
  const temp = await mkdtemp(join(dirname(output), ".release-trace-"));
  try {
    await writeTrace(capture, event, selection, temp);
    await rename(temp, output);
  } finally {
    await rm(temp, {recursive: true, force: true});
  }
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  if (process.argv.length !== 6) throw new Error("Usage: node release-trace.mjs CAPTURE RESTORATION_EVENT INDIRECT_CELLS_TSV OUTPUT");
  await traceRelease(...process.argv.slice(2));
}
