import { createReadStream } from "node:fs";
import { readFile } from "node:fs/promises";
import { createInterface } from "node:readline";
import { pathToFileURL } from "node:url";
import { parseArgs } from "node:util";

const EVENT_NAMES = new Set(["join", "sun_step", "lamp_place", "lamp_remove",
  "aperture_open", "aperture_close", "recenter", "daylight", "end"]);
const TOLERANCE = 0.02;
const CHANNELS = 4;
const MEAN = 0, CENTER = 1, INDIRECT = 2, COVERAGE = 3;

function quantile(values, q) {
  if (!values.length) return null;
  const sorted = [...values].sort((a, b) => a - b);
  const index = (sorted.length - 1) * q;
  return sorted[Math.floor(index)] + (sorted[Math.ceil(index)] - sorted[Math.floor(index)]) * (index % 1);
}

function ranks(values) {
  const sorted = values.map((value, i) => ({ value, i })).sort((a, b) => a.value - b.value);
  const result = new Array(values.length);
  for (let begin = 0; begin < sorted.length;) {
    let end = begin + 1;
    while (end < sorted.length && sorted[end].value === sorted[begin].value) end++;
    const rank = (begin + end - 1) / 2;
    for (let j = begin; j < end; j++) result[sorted[j].i] = rank;
    begin = end;
  }
  return result;
}

export function spearman(a, b) {
  if (a.length !== b.length) throw new Error("Unpaired ranks");
  if (a.length < 2) return null;
  const x = ranks(a), y = ranks(b), mid = (a.length - 1) / 2;
  let xx = 0, yy = 0, xy = 0;
  for (let i = 0; i < x.length; i++) {
    xx += (x[i] - mid) ** 2;
    yy += (y[i] - mid) ** 2;
    xy += (x[i] - mid) * (y[i] - mid);
  }
  return xx && yy ? xy / Math.sqrt(xx * yy) : null;
}

function number(raw, field, line) {
  const n = Number(raw);
  if (raw === undefined || raw === "" || !Number.isFinite(n)) {
    throw new Error("Missing or invalid " + field + " at line " + line);
  }
  return n;
}

// Native trace fields are numeric/enum tokens. Retain compact rows indexed by fixed world cell,
// so moving the toroidal domain cannot change a cell's identity.
export async function readTrace(path) {
  const reader = createInterface({ input: createReadStream(path), crlfDelay: Infinity });
  let col, frame, seen, epoch, line = 0;
  const frames = [], coords = [], indices = new Map(), qualities = new Set();
  for await (const row of reader) {
    line++;
    if (!row) continue;
    if (!col) {
      col = Object.fromEntries(row.split(",").map((key, i) => [key, i]));
      for (const key of ["frame", "time_ns", "interval_ns", "event", "quality", "bands", "sweep",
        "worker_ns", "upload_ns", "x", "y", "z", "state", "center_y", "mean_y", "bounce1_y", "bounce2_y", "coverage"]) {
        if (!(key in col)) throw new Error("Missing trace column " + key);
      }
      continue;
    }
    const fields = row.split(",");
    const val = key => fields[col[key]];
    const num = key => number(val(key), key, line);
    const id = num("frame");
    if (frame?.id !== id) {
      if (seen && seen.size !== coords.length) throw new Error("Incomplete grid on frame " + frame.id);
      const stamp = BigInt(val("time_ns"));
      epoch ??= stamp;
      const time = Number(stamp - epoch) / 1e9;
      if (frame && (id <= frame.id || time <= frame.time)) throw new Error("Non-monotonic frame at line " + line);
      if (frames.length === 1) frame.samples = Float64Array.from(frame.samples);
      const ms = key => val(key) === "" ? null : num(key) / 1e6;
      frame = {
        id, time, event: val("event"), quality: val("quality"),
        interval: ms("interval_ns"), worker: ms("worker_ns"), upload: ms("upload_ns"),
        bands: num("bands"), sweep: num("sweep"),
        bound: val("bound") === "true", complete: val("complete") === "true", sunChange: val("sun_change") === "true",
        geometryChange: val("geometry_change") === "true", recentered: val("recentered") === "true",
        emitterChange: val("emitter_change"),
        samples: frames.length ? new Float64Array(coords.length * CHANNELS) : [],
      };
      if ("radiance_bytes" in col) {
        frame.radianceBytes = num("radiance_bytes");
        frame.radianceWrites = num("radiance_writes");
        frame.maskBytes = num("mask_bytes");
      }
      if (frame.quality === "FAST" || frame.quality === "FULL") qualities.add(frame.quality);
      frames.push(frame);
      seen = new Set();
    }
    const key = [val("x"), val("y"), val("z")].join(",");
    let cell = indices.get(key);
    if (cell === undefined) {
      if (frames.length > 1) throw new Error("Grid moved at line " + line + ": " + key);
      cell = coords.length;
      coords.push([num("x"), num("y"), num("z")]);
      indices.set(key, cell);
    }
    if (seen.has(cell)) throw new Error("Duplicate cell at line " + line);
    seen.add(cell);
    const state = val("state");
    const known = state === "valid" || state === "revoked";
    if (!known && !["pending", "absent", "outside"].includes(state)) throw new Error("Unknown state: " + state);
    const n = cell * CHANNELS;
    frame.samples[n + MEAN] = known ? num("mean_y") : NaN;
    frame.samples[n + CENTER] = known ? num("center_y") : NaN;
    // The packed bounce layers describe the target even on its zero-weight launch frame.
    // Historical traces published that target immediately. New traces record its drawn share.
    frame.samples[n + INDIRECT] = known
      ? ("displayed_target_indirect_y" in col ? num("displayed_target_indirect_y") : num("bounce1_y") + num("bounce2_y"))
      : NaN;
    frame.samples[n + COVERAGE] = val("coverage") === "" ? 0 : num("coverage");
  }
  if (frames.length < 2 || !coords.length) throw new Error("Need at least two frames and one cell");
  if (seen.size !== coords.length) throw new Error("Incomplete final grid");
  if (qualities.size > 1) throw new Error("Use one quality per input run");
  return { frames, coords, epoch, quality: [...qualities][0] ?? "unknown" };
}

export function windowsFor(run, externalMarks) {
  const first = run.frames[0], last = run.frames.at(-1);
  const marks = externalMarks.filter(m => EVENT_NAMES.has(m.name));
  if (!marks.some(m => m.name === "join")) marks.push({ name: "join", time: first.time });
  marks.sort((a, b) => a.time - b.time);
  for (let i = 0; i < marks.length; i++) {
    if (i && marks[i].time === marks[i - 1].time) throw new Error("Coincident event markers");
    if (marks[i].time > last.time && marks[i].name !== "end") {
      throw new Error("Marker after final recorded frame: " + marks[i].name);
    }
  }
  let next = 0;
  const windows = [];
  for (let i = 0; i < marks.length; i++) {
    const mark = marks[i];
    if (mark.name === "end") break;
    while (next < run.frames.length && run.frames[next].time < mark.time) next++;
    const from = next;
    const stop = Math.min(marks[i + 1]?.time ?? Infinity, mark.name === "daylight" ? mark.time + 60 : Infinity);
    while (next < run.frames.length && run.frames[next].time < stop) next++;
    if (next === from) throw new Error("No recorded frames for " + mark.name);
    windows.push({ name: mark.name, start: mark.time, frames: run.frames.slice(from, next),
      before: run.frames[from - 1], stop, confirmed: externalMarks.find(m => m.name === mark.name + "-confirmed" && m.time >= mark.time && m.time < stop)?.time });
  }
  return windows;
}

function front(changes) {
  if (!changes.length) return { cells: 0, spread: null, rho: [null, null, null] };
  const ids = changes.map(c => c.id);
  return {
    cells: ids.length, spread: Math.max(...ids) - Math.min(...ids),
    rho: [0, 1, 2].map(axis => spearman(changes.map(c => c.coord[axis]), ids)),
  };
}

const finite = Number.isFinite;
function data(frame, cell, channel) { return frame?.samples[cell * CHANNELS + channel] ?? NaN; }

// An observation gap never supplies a black value or a one-frame step. The net-normalized
// metrics require a measured pre-event baseline and continuous samples through the endpoint.
function cellResponse(w, cell, plateau) {
  const base = data(w.before, cell, MEAN), end = data(w.frames.at(-1), cell, MEAN);
  const delta = Math.abs(end - base), tol = TOLERANCE * delta;
  const r = { base, end, delta, peakStep: 0, peakRate: 0, steps: 0, reversals: 0, dip: 0, excursion: 0,
    first: null, peakFrame: null, firstIndirect: null, activation: null, centerStill: 0,
    changedIntervals: 0, continuous: finite(base), settle: null, observed: 0, positiveWeight: 0 };
  let last = w.before, previous = base, previousCenter = data(last, cell, CENTER);
  let lowDistance = Math.abs(end - base), reversalStart = lowDistance;
  let plateauSince = null;
  for (const f of w.frames) {
    const v = data(f, cell, MEAN), center = data(f, cell, CENTER);
    const contiguous = last && f.id === last.id + 1 && finite(previous) && finite(v);
    if (finite(v)) {
      r.observed++;
      if (data(f, cell, COVERAGE) > 0) r.positiveWeight++;
      if (v > 0 && r.activation === null) r.activation = f;
      if (data(f, cell, INDIRECT) > 0 && r.firstIndirect === null) r.firstIndirect = f;
      if (finite(base)) {
        r.excursion = Math.max(r.excursion, Math.abs(v - base));
        if (r.first === null && v !== base) r.first = f;
      }
    }
    if (!contiguous) r.continuous = false;
    if (contiguous) {
      const step = Math.abs(v - previous);
      if (step > 0) {
        r.changedIntervals++;
        if (center === previousCenter) r.centerStill++;
        if (step > r.peakStep) { r.peakStep = step; r.peakFrame = f; }
        r.peakRate = Math.max(r.peakRate, step / (f.time - last.time));
        if (step > tol) r.steps++;
      }
      if (finite(end)) {
        const from = Math.abs(end - previous), to = Math.abs(end - v);
        if (to < from) {
          if (from - reversalStart > tol) r.reversals++;
          reversalStart = to;
        }
        lowDistance = Math.min(lowDistance, to);
        r.dip = Math.max(r.dip, to - lowDistance);
      }
    } else {
      lowDistance = reversalStart = Math.abs(end - v);
    }
    if (finite(v) && Math.abs(v - end) <= tol) plateauSince ??= f.time;
    else plateauSince = null;
    last = f; previous = v; previousCenter = center;
  }
  if (Math.abs(end - previous) - reversalStart > tol) r.reversals++;
  if (plateauSince !== null && w.frames.at(-1).time - plateauSince >= plateau) {
    r.settle = plateauSince - w.start;
  }
  return r;
}

function isBlack(frame, cells) {
  return cells.length > 0 && cells.every(cell => data(frame, cell, MEAN) === 0 && data(frame, cell, CENTER) === 0);
}


// Remove a time-weighted least-squares line. Report the peak-to-peak residual separately
// from the period estimate: a transient can have substantial amplitude and no stable period.
export function daylight(frames, cell) {
  const t = frames.map(f => f.time - frames[0].time);
  const y = frames.map(f => data(f, cell, MEAN));
  if (y.length < 5 || !y.every(finite) || frames.some((f, i) => i && f.id !== frames[i - 1].id + 1)) return null;
  const duration = t.at(-1);
  const weights = t.map((_, i) => ((t[i + 1] ?? duration) - (t[i - 1] ?? 0)) / (2 * duration));
  const mean = y.reduce((s, v, i) => s + weights[i] * v, 0);
  if (!(mean > 0)) return null;
  const center = t.reduce((s, v, i) => s + weights[i] * v, 0);
  let xx = 0, xy = 0;
  for (let i = 0; i < t.length; i++) {
    xx += weights[i] * (t[i] - center) ** 2;
    xy += weights[i] * (t[i] - center) * (y[i] - mean);
  }
  const slope = xy / xx;
  const residual = y.map((v, i) => v - mean - slope * (t[i] - center));
  const amplitude = (Math.max(...residual) - Math.min(...residual)) / 2;
  if (amplitude <= mean * 1e-12) return { amplitudeFraction: 0, period: null };
  // Compare successive cycles on a uniform time grid. Require two full cycles, at least
  // four samples per cycle, and a positive local correlation peak. No zero-filled gaps.
  const n = Math.min(t.length, 512);
  const uniform = new Float64Array(n), step = duration / (n - 1);
  let right = 1;
  for (let i = 0; i < n; i++) {
    const time = i * step;
    while (right < t.length - 1 && t[right] < time) right++;
    const w = (time - t[right - 1]) / (t[right] - t[right - 1]);
    uniform[i] = residual[right - 1] * (1 - w) + residual[right] * w;
  }
  const corr = [];
  for (let lag = 0; lag <= Math.floor((n - 1) / 2); lag++) {
    let a2 = 0, b2 = 0, ab = 0;
    for (let i = lag; i < n; i++) {
      const a = uniform[i - lag], b = uniform[i];
      ab += a * b; a2 += a * a; b2 += b * b;
    }
    corr.push(a2 && b2 ? ab / Math.sqrt(a2 * b2) : 0);
  }
  let period = null;
  for (let lag = 4; lag < corr.length - 1; lag++) {
    if (corr[lag] >= 0.65 && corr[lag] > corr[lag - 1] && corr[lag] >= corr[lag + 1]) {
      period = lag * step;
      break;
    }
  }
  return { amplitudeFraction: amplitude / mean, period };
}

function summarize(w, group, coords, plateau) {
  const cells = coords.map((c, i) => [c, i]).filter(([coord]) =>
    ["x", "y", "z"].every((axis, i) => !group[axis] || (coord[i] >= group[axis][0] && coord[i] <= group[axis][1])));
  if (!cells.length) throw new Error("Empty receiver cohort " + group.name);
  const changes = [], peaks = [], activations = [];
  const rates = [], steps = [], dips = [], settles = [], positives = [], firsts = [], weighted = [];
  const amplitudes = [], periods = [], unchangedNetExcursions = [], changedAfterFlat = [], fractions = [];
  const postSteps = [], postDips = [], postPeak = [];
  let worstMagnitude = null, worstNet = null, worstCell = null;
  let known = 0, continuous = 0, returning = 0, censored = 0, centerStill = 0, changedIntervals = 0;
  let reversals = 0, reversingCells = 0;
  let largestStep = null, reversalCell = null, dipMaximum = null, maxSteps = null;
  let firstSignal = null, minCoverage = null, maxCoverage = null;
  for (const [coord, id] of cells) {
    const r = cellResponse(w, id, plateau);
    if (w.name === "join") {
      const idx = w.frames.findIndex(f => finite(data(f, id, MEAN)));
      if (idx >= 0 && idx + 1 < w.frames.length) {
        const post = cellResponse({...w, before:w.frames[idx], frames:w.frames.slice(idx + 1)}, id, plateau);
        if (post.continuous && post.delta > 0) {
          postSteps.push(post.peakStep / post.delta); postDips.push(post.dip / post.delta);
          if (post.peakFrame) postPeak.push({coord, id:post.peakFrame.id});
        }
      }
    }
    if (r.observed) known++;
    if (r.continuous) continuous++;
    if (r.first) { changes.push({ coord, id: r.first.id }); firsts.push(r.first.time - w.start); }
    if (r.activation) activations.push({ coord, id: r.activation.id });
    if (r.firstIndirect) {
      positives.push(r.firstIndirect.time - w.start);
      if ((!w.before || data(w.before, id, INDIRECT) === 0) && (firstSignal === null || r.firstIndirect.time < firstSignal)) {
        firstSignal = r.firstIndirect.time;
      }
    }
    for (const f of w.frames) {
      if (finite(data(f, id, MEAN))) {
        const coverage = data(f, id, COVERAGE);
        minCoverage = minCoverage === null ? coverage : Math.min(minCoverage, coverage);
        maxCoverage = maxCoverage === null ? coverage : Math.max(maxCoverage, coverage);
      }
    }
    weighted.push(r.positiveWeight);
    changedIntervals += r.changedIntervals; centerStill += r.centerStill;
    if (r.continuous && r.delta === 0 && r.excursion > 0) {
      returning++;
      unchangedNetExcursions.push(r.excursion);
      if (r.base > 0) changedAfterFlat.push(r.excursion / r.base);
    }
    if (r.continuous && r.delta > 0) {
      const fraction = r.peakStep / r.delta, dip = r.dip / r.delta;
      fractions.push(fraction);
      if (largestStep === null || fraction > largestStep) {
        largestStep = fraction; worstMagnitude = r.peakStep; worstNet = r.delta; worstCell = coord;
      }
      if (dipMaximum === null || dip > dipMaximum) { dipMaximum = dip; reversalCell = coord; }
      if (maxSteps === null || r.steps > maxSteps) maxSteps = r.steps;
      if (r.peakFrame) peaks.push({ coord, id: r.peakFrame.id });
      steps.push(r.steps); dips.push(dip); rates.push(r.peakRate / r.delta);
      reversals += r.reversals; reversingCells += Number(r.reversals > 0);
      if (r.settle !== null) settles.push(r.settle); else censored++;
    }
    if (w.name === "daylight") {
      const pulse = daylight(w.frames, id);
      if (pulse) {
        amplitudes.push(pulse.amplitudeFraction);
        if (pulse.period !== null) periods.push(pulse.period);
      }
    }
  }
  const ids = cells.map(([, id]) => id);
  const postConfirm = w.frames.find(f => f.time >= w.confirmed);
  let blackFrom = null;
  for (let i = w.frames.length - 1; i >= 0 && isBlack(w.frames[i], ids); i--) {
    blackFrom = w.frames[i].time - w.start;
    if (i && w.frames[i].id !== w.frames[i - 1].id + 1) break;
  }
  return { group: group.name, cells: cells.length, observed: known, continuous,
    comparable: steps.length, first: front(changes), peak: front(peaks), positive: front(activations),
    earliestChangeSec: quantile(firsts, 0), firstPositiveIndirectSec: quantile(positives, 0),
    firstIndirectFromZeroSec: firstSignal === null ? null : firstSignal - w.start,
    largestStep, stepFractionMedian: quantile(fractions, .5), stepFractionP95: quantile(fractions, .95),
    worstStepLinearY: worstMagnitude, worstNetLinearY: worstNet, worstStepCell: worstCell,
    publishedJoinCells: postSteps.length, publishedJoinLargestStep: quantile(postSteps, 1),
    publishedJoinDip: quantile(postDips, 1), publishedJoinPeak: front(postPeak),
    largestRatePerSec: quantile(rates, 1), stepsMedian: quantile(steps, .5), stepsMax: maxSteps,
    reversingCells, reversals, deepestDip: dipMaximum, deepestDipCell: reversalCell,
    returning, largestReturningExcursion: quantile(unchangedNetExcursions, 1),
    largestReturningFractionOfInitial: quantile(changedAfterFlat, 1),
    latestSettleSec: quantile(settles, 1), unconfirmedSettle: censored,
    centerStillChanges: centerStill, changedIntervals,
    minCoverage, maxCoverage, positiveWeightSamples: weighted.reduce((a, b) => a + b, 0),
    finalBlackSec: blackFrom,
    blackDelayFromConfirmationSec: blackFrom === null || !postConfirm ? null : Math.max(0, w.start + blackFrom - w.confirmed),
    firstPostConfirmationBlack: postConfirm ? isBlack(postConfirm, ids) : null,
    initiallyBlack: w.before ? isBlack(w.before, ids) : null,
    pulseCells: amplitudes.length, pulseAmplitudeMedian: quantile(amplitudes, .5),
    pulseAmplitudeMax: quantile(amplitudes, 1), periodCells: periods.length,
    periodMedianSec: quantile(periods, .5), periodMinSec: quantile(periods, 0), periodMaxSec: quantile(periods, 1) };
}

export function analyze(run, marks, groups = [], plateau = 0.5) {
  const cohorts = [{ name: "grid" }, ...groups];
  if (!groups.every(g => typeof g.name === "string" && g.name && ["x","y","z"].every(axis =>
    !g[axis] || (Array.isArray(g[axis]) && g[axis].length === 2 && g[axis].every(Number.isSafeInteger) && g[axis][0] <= g[axis][1])))) {
    throw new Error("Invalid cohort; use a name and inclusive integer x, y, z ranges");
  }
  if (new Set(cohorts.map(c => c.name)).size !== cohorts.length) throw new Error("Duplicate cohort names");
  return windowsFor(run, marks).map(w => {
    const frames = w.frames;
    const counted = key => frames.map(f => f[key]).filter(x => x > 0);
    const firstUpload = frames.find(f => f.bands > 0);
    const complete = firstUpload && frames.find(f => f.time >= firstUpload.time && f.complete);
    const sunChanges = frames.filter(f => f.sunChange);
    const changeIntervals = sunChanges.slice(1).map((f,i) => f.time - sunChanges[i].time);
    const intervals = counted("interval"), work = counted("worker"), uploads = counted("upload");
    return { event: w.name, startFrame: frames[0].id, frames: frames.length,
      sampledSec: frames.at(-1).time - frames[0].time, boundFrames: frames.filter(f => f.bound).length,
      missingFrames: frames.at(-1).id - frames[0].id + 1 - frames.length,
      gridDimensions: [0, 1, 2].map(axis => new Set(run.coords.map(c => c[axis])).size),
      solver: { firstUploadSec: firstUpload ? firstUpload.time - w.start : null,
        firstCompleteAfterUploadSec: complete ? complete.time - w.start : null,
        sunChanges: sunChanges.length, medianSunChangeIntervalSec: quantile(changeIntervals, .5),
        geometryChanges: frames.filter(f => f.geometryChange).length,
        recenters: frames.filter(f => f.recentered).length,
        emitterChanges: frames.filter(f => f.emitterChange && f.emitterChange !== "NONE").length },
      costs: { frameP50ms: quantile(intervals, .5), frameP95ms: quantile(intervals, .95), frameP99ms: quantile(intervals, .99),
        workerSlices: work.length, workerP95ms: quantile(work, .95), uploads: uploads.length,
        uploadP95ms: quantile(uploads, .95), bandsMax: Math.max(...frames.map(f => f.bands)),
        ...(frames[0].radianceBytes === undefined ? {} : {
          radianceBytesMax: Math.max(...frames.map(f => f.radianceBytes)),
          radianceBytesTotal: frames.reduce((sum, f) => sum + f.radianceBytes, 0),
          radianceWritesMax: Math.max(...frames.map(f => f.radianceWrites)),
          maskBytesMax: Math.max(...frames.map(f => f.maskBytes)),
          overCapFrames: frames.filter(f => f.radianceBytes > 60 * 1024 || f.maskBytes > 32 * 1024).length,
        }),
        sweeps: [...new Set(frames.filter(f => f.bands).map(f => f.sweep))].sort((a,b) => a-b) },
      cohorts: cohorts.map(group => summarize(w, group, run.coords, plateau)) };
  });
}

function format(x) {
  if (x === null) return "—";
  if (typeof x !== "number") return x;
  if (Number.isInteger(x)) return String(x);
  return x.toPrecision(4);
}

function table(title, headers, rows) {
  return [title, "", "| " + headers.join(" | ") + " |", "| " + headers.map(() => "---").join(" | ") + " |",
    ...rows.map(r => "| " + r.map(format).join(" | ") + " |")].join("\n");
}

function markdown(result) {
  const tables = [], rows = result.events.flatMap(e => e.cohorts.map(c => ({ event: e.event, c })));
  tables.push("# Wave trace, " + result.quality + "\n\nInput " + result.trace + ".");
  tables.push(table("## Frames and submission cost", ["Event","First frame","Frames","Sampled s","Bound frames","Missing","Grid X/Y/Z",
    "Frame p50/p95/p99 ms","Worker p95 ms (n)","Upload p95 ms (n)","Max bands/frame","Sweeps on uploading frames"],
  result.events.map(e => [e.event,e.startFrame,e.frames,e.sampledSec,e.boundFrames,e.missingFrames,e.gridDimensions.join("/"),
    [e.costs.frameP50ms,e.costs.frameP95ms,e.costs.frameP99ms].map(format).join("/"),
    format(e.costs.workerP95ms)+" ("+e.costs.workerSlices+")",format(e.costs.uploadP95ms)+" ("+e.costs.uploads+")",
    e.costs.bandsMax,e.costs.sweeps.join(",") || "—"])));
  if (result.events.some(e => e.costs.radianceBytesMax !== undefined)) {
    tables.push(table("## Texture transfers", ["Event","Peak radiance B/frame","Total radiance B",
      "Peak radiance calls/frame","Peak mask B/frame","Frames exceeding byte limits"],
      result.events.map(e => [e.event,e.costs.radianceBytesMax,e.costs.radianceBytesTotal,
        e.costs.radianceWritesMax,e.costs.maskBytesMax,e.costs.overCapFrames])));
  }
  tables.push(table("## Source and worker events", ["Event","First upload s","First complete after upload s","Sun key changes",
    "Median sun key interval s","Geometry changes","Recenters","Emitter changes"],
    result.events.map(e => [e.event,e.solver.firstUploadSec,e.solver.firstCompleteAfterUploadSec,e.solver.sunChanges,
      e.solver.medianSunChangeIntervalSec,e.solver.geometryChanges,e.solver.recenters,e.solver.emitterChanges])));
  tables.push(table("## Spatial fronts", ["Event","Cohort","Observed / grid","Continuous","Changed","First Δ spread (frames)","ρ x/y/z",
    "Largest Δ spread","ρ x/y/z at largest Δ","First positive spread","ρ x/y/z at first positive"],
  rows.map(({ event, c }) => [event,c.group,c.observed+"/"+c.cells,c.continuous,c.first.cells,c.first.spread,
    c.first.rho.map(format).join("/"),c.peak.spread,c.peak.rho.map(format).join("/"),c.positive.spread,c.positive.rho.map(format).join("/")])));
  tables.push(table("## Finite changes and latency", ["Event","Cohort","Net-change cells","Max step / |net|","Max share/s","Steps >2% median/max",
    "Reversals (cells)","Worst dip / |net|","First Δ s","First positive bounce s from zero/join","Latest settled s (unconfirmed cells)","Final black s","Black delay from confirmation s","First post-confirmation frame black"],
  rows.map(({ event, c }) => [event,c.group,c.comparable,c.largestStep,c.largestRatePerSec,
    [c.stepsMedian,c.stepsMax].map(format).join("/"),c.reversals+" ("+c.reversingCells+")",c.deepestDip,c.earliestChangeSec,
    c.firstIndirectFromZeroSec,format(c.latestSettleSec)+" ("+c.unconfirmedSettle+")",c.finalBlackSec,c.blackDelayFromConfirmationSec,c.firstPostConfirmationBlack])));
  tables.push(table("## Step magnitude", ["Event","Cohort","Median / p95 normalized peak step","Largest normalized step cell (x,y,z)",
    "Its largest step (linear Y)","Its absolute net change (linear Y)"],
    rows.map(({event, c}) => [event,c.group,[c.stepFractionMedian,c.stepFractionP95].map(format).join("/"),
      c.worstStepCell?.join(",") ?? "—",c.worstStepLinearY,c.worstNetLinearY])));
  if (rows.some(r => r.event === "join")) {
    tables.push(table("## Join after each cell first has a measurable atlas value", ["Cohort","Cells with continuous net change","Max step / |net|",
      "Deepest dip / |net|","Peak spread (frames)","ρ x/y/z at peak"],
      rows.filter(r => r.event === "join").map(({c}) => [c.group,c.publishedJoinCells,c.publishedJoinLargestStep,
        c.publishedJoinDip,c.publishedJoinPeak.spread,c.publishedJoinPeak.rho.map(format).join("/")])));
  }
  tables.push(table("## Coverage and returning transients", ["Event","Cohort","Min/max atlas weight","Δ with center fixed / total changed intervals",
    "Cells returning to baseline","Max returning excursion (linear Y)","Max returning excursion / initial Y"],
  rows.map(({ event, c }) => [event,c.group,[c.minCoverage,c.maxCoverage].map(format).join("/"),
    c.centerStillChanges+"/"+c.changedIntervals,c.returning,c.largestReturningExcursion,c.largestReturningFractionOfInitial])));
  if (rows.some(r => r.event === "daylight")) {
    tables.push(table("## Daylight oscillation", ["Cohort","Usable cells","Amplitude / mean median/max","Cells with resolved period","Period median s","Period min/max s"],
      rows.filter(r => r.event === "daylight").map(({c}) => [c.group,c.pulseCells,
        [c.pulseAmplitudeMedian,c.pulseAmplitudeMax].map(format).join("/"),c.periodCells,c.periodMedianSec,
        [c.periodMinSec,c.periodMaxSec].map(format).join("/")])));
  }
  tables.push("Definitions and evidence limits are in tools/wave-metrics.md. Empty entries are unmeasured or undefined.");
  return tables.join("\n\n") + "\n";
}

async function main() {
  const {values, positionals} = parseArgs({allowPositionals: true, options: {
    windows: {type:"string"}, cohorts: {type:"string"}, json: {type:"boolean"}, plateau: {type:"string",default:"0.5"},
  }});
  if (positionals.length !== 1) throw new Error("Usage: node tools/wave-metrics.mjs [--windows proof/windows.tsv] [--cohorts cohorts.json] [--plateau seconds] [--json] trace.csv");
  const plateau = Number(values.plateau);
  if (!finite(plateau) || plateau < 0) throw new Error("Plateau must be nonnegative seconds");
  const trace = positionals[0], run = await readTrace(trace);
  const marks = run.frames.filter(f => f.event && EVENT_NAMES.has(f.event)).map(f => ({ name: f.event, time: f.time }));
  if (values.windows) {
    const external = (await readFile(values.windows,"utf8")).trim().split(/\r?\n/).filter(Boolean).map(line => {
      const [name, ns] = line.split("\t");
      return {name, time: Number(BigInt(ns) - run.epoch) / 1e9};
    });
    for (const mark of external.filter(m => EVENT_NAMES.has(m.name) || m.name.endsWith("-confirmed"))) {
      if (mark.name === "join") {
        const i = marks.findIndex(m => m.name === "join");
        if (i !== -1) marks.splice(i, 1);
      }
      marks.push(mark);
    }
  }
  const groups = values.cohorts ? JSON.parse(await readFile(values.cohorts,"utf8")) : [];
  const result = {trace, quality:run.quality, plateauSec:plateau, events:analyze(run, marks, groups, plateau)};
  process.stdout.write(values.json ? JSON.stringify(result, null, 2)+"\n" : markdown(result));
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  main().catch(error => { console.error(error.message); process.exitCode = 1; });
}
