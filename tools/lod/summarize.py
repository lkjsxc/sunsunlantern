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


root = Path(sys.argv[1])
report(root / "paired.log", True)
report(root / "direct.log", True)
report(root / "vanilla.log", False)
