"""Summarise metric rows from the benchmark JVMs. Refuse mismatched trials."""
import csv
import sys
from pathlib import Path
from statistics import median


def trials(path):
    with path.open() as log:
        for row in csv.DictReader(line for line in log if line.startswith("trial,")):
            yield {k: (v if k == "arm" else int(v)) for k, v in row.items() if k != "trial"}


def report(path, paired):
    rows = list(trials(path))
    arms = ["dh", "own"] if paired else ["own"]
    print(path.name)
    print("radius arm inventoryFull matchedFull initialFull valid/requested movingValid/movingRequested"
          " inventoryPeakBytes matchedPeakBytes wallMs initialMs laterMs cpuMs allocatedMiB installMs")
    for radius in (24, 64):
        matched = {}
        for arm in arms:
            data = {r["pair"]: r for r in rows if r["distance"] == radius and r["arm"] == arm}
            raw = data[0]
            audit = data[-1 if paired else 0]
            timed = [data[i] for i in range(1, max(data) + 1)]
            matched[arm] = timed
            for row in timed:
                for field in ("poses", "steps", "entered", "full", "initialFull", "validTicks",
                              "requestedTicks", "movingValidTicks", "movingRequestedTicks"):
                    if row[field] != audit[field] or (paired and row[field] != matched["dh"][0][field]):
                        raise ValueError(f"Unmatched {field} in {row}")

            def middle(key, unit=1e6):
                return round(median(r[key] for r in timed) / unit, 3)

            print(radius, arm, raw["full"], audit["full"], audit["initialFull"],
                  f'{raw["validTicks"]}/{raw["requestedTicks"]}',
                  f'{raw["movingValidTicks"]}/{raw["movingRequestedTicks"]}',
                  raw["peakPayloadBytes"], audit["peakPayloadBytes"], middle("wallNs"), middle("initialNs"),
                  round(median(r["wallNs"] - r["initialNs"] for r in timed) / 1e6, 3),
                  middle("cpuNs"), middle("allocatedBytes", 2**20), middle("installNs"))
        if paired:
            for field in ("wallNs", "cpuNs", "allocatedBytes"):
                ratios = [a[field] / b[field] for a, b in zip(matched["own"], matched["dh"], strict=True)]
                print(f"{radius} own/DH {field} n={len(ratios)} median={median(ratios):.4f}"
                      f" min={min(ratios):.4f} max={max(ratios):.4f} lower={sum(q < 1 for q in ratios)}")


CATEGORIES = ("bothComplete", "bothIncomplete", "dhOnlyComplete", "dhOnlyIncomplete", "ownOnly", "neither")
STAGES = ("EnteredEligible", "EnteredAttempted", "EnteredCaptured", "EnteredKnown",
          "RetainedEligible", "RetainedKnown", "UnexpectedKnown")
JOINED_COUNTS = ("requested", *CATEGORIES, *(a + k for a in ("dh", "own") for k in STAGES))
JOINED_HEADER = ["eligibility", "distance", "tick", "ticks", "flying", *JOINED_COUNTS]


def require(ok, reason):
    if not ok:
        raise ValueError(reason)


def joined_totals(rows, steps, audits, radius):
    """Check the per-step partition against the unmodified inventory step/trial rows."""
    selected = [r for r in rows if r["distance"] == radius]
    ticks = {r["tick"] for r in selected}
    require(len(ticks) == len(selected) == audits["dh", 0]["steps"], "missing/duplicate joined steps")
    for arm in ("dh", "own"):
        require(ticks == {t for d, a, t in steps if d == radius and a == arm}, "joined step keys differ")
    for r in selected:
        require(0 <= r["flying"] <= r["ticks"] and r["ticks"] > 0, "invalid weights")
        require(all(r[k] >= 0 for k in CATEGORIES), "negative eligibility category")
        require(sum(r[k] for k in CATEGORIES) == r["requested"], "eligibility partition differs")
        expected = {"dh": sum(r[k] for k in CATEGORIES[:4]),
                    "own": r["bothComplete"] + r["bothIncomplete"] + r["ownOnly"]}
        for arm in ("dh", "own"):
            ee, ea, ec, ek, re, rk, uk = (r[arm + k] for k in STAGES)
            require(0 <= ec <= ea <= ee and 0 <= ek <= ee and 0 <= rk <= re and uk >= 0,
                    "invalid stage counts")
            require(ee + re == expected[arm], "arm eligibility differs from join")
            step = steps[radius, arm, r["tick"]]
            require(step == (r["ticks"], r["flying"], ek + rk + uk, r["requested"]),
                    "joined step differs from inventory")
    result = {}
    for weight, valid, requested in (("ticks", "validTicks", "requestedTicks"),
                                     ("flying", "movingValidTicks", "movingRequestedTicks")):
        total = {k: sum(r[k] * r[weight] for r in selected) for k in JOINED_COUNTS}
        for arm in ("dh", "own"):
            known = sum(total[arm + k] for k in ("EnteredKnown", "RetainedKnown", "UnexpectedKnown"))
            eligible = total[arm + "EnteredEligible"] + total[arm + "RetainedEligible"]
            require(known == audits[arm, 0][valid] and total["requested"] == audits[arm, 0][requested],
                    "weighted join differs from inventory trial")
            require(total["bothComplete"] == audits[arm, -1][valid] and
                    total["requested"] == audits[arm, -1][requested], "strict matched coverage differs")
            total[arm + "Known"] = known
            total[arm + "Eligible"] = eligible
            total[arm + "Residual"] = known - eligible
        exclusive = total["dhOnlyComplete"] + total["dhOnlyIncomplete"] - total["ownOnly"]
        net = total["dhKnown"] - total["ownKnown"]
        require(net == exclusive + total["dhResidual"] - total["ownResidual"], "net decomposition differs")
        total["net"] = net
        total["exclusiveNet"] = exclusive
        result[weight] = total
    return result


def joined_report(path):
    with path.open() as log:
        reader = csv.reader(line for line in log if line.startswith("eligibility,"))
        require(next(reader, None) == JOINED_HEADER,
                f"{path}: missing or malformed joined eligibility header. Check for a [STDOUT] prefix "
                "and verify that Replay and summarize.py use the same columns. "
                f"Expected {','.join(JOINED_HEADER)}")
        rows = []
        for row in reader:
            require(row != JOINED_HEADER, f"{path}: duplicate joined eligibility header. Use a single replay log.")
            rows.append(dict(zip(JOINED_HEADER[1:], map(int, row[1:]), strict=True)))
    require(rows, f"{path}: joined header without data")
    steps = {}
    with path.open() as log:
        for line in log:
            if line.startswith("step,"):
                _, radius, arm, tick, ticks, flying, _, known, requested = line.strip().split(",")
                key = (int(radius), arm, int(tick))
                require(key not in steps, "duplicate inventory step")
                steps[key] = tuple(map(int, (ticks, flying, known, requested)))
    raw = list(trials(path))
    require({r["distance"] for r in rows} == {24, 64}, "unexpected joined radii")
    for radius in (24, 64):
        audits = {(r["arm"], r["pair"]): r for r in raw if r["distance"] == radius and r["pair"] in (0, -1)}
        for weight, total in joined_totals(rows, steps, audits, radius).items():
            print(f"{path.name} R{radius} {weight} eligibility " + " ".join(f"{k}={v}" for k, v in total.items()))


if __name__ == "__main__":
    root = Path(sys.argv[1])
    report(root / "paired.log", True)
    report(root / "direct.log", True)
    report(root / "vanilla.log", False)
    joined_report(root / "paired.log")
    joined_report(root / "direct.log")
