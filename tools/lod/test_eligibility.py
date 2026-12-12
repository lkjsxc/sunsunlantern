"""Synthetic joined rows constrained by the published aggregate marginals, not a reconstructed flight."""
import contextlib
import csv
import io
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from summarize import CATEGORIES, JOINED_HEADER, STAGES, joined_report, joined_totals


class EligibilityTest(unittest.TestCase):
    # N, D, V, C, K; copied from the previous aggregate-only audit.
    HISTORICAL = {
        24: ((737248, 235968, 187892, 192848, 114208), (3651040, 1020120, 865334, 880424, 555082)),
        64: ((1584864, 249000, 250562, 199072, 117016), (7894752, 1262040, 1263542, 1042594, 634372)),
    }

    @staticmethod
    def partition(marginal, maximum):
        n, d, v, c, k = marginal
        x = min(d - c, v - k) if maximum else max(0, d - c + v - n)
        return (k, x, c - k, d - c - x, v - k - x, n - d - v + k + x)

    def fixture(self, radius, maximum):
        moving, full = self.HISTORICAL[radius]
        stationary = tuple(f - m for f, m in zip(full, moving, strict=True))
        rows, steps = [], {}
        tick = 0
        # Nonuniform weights; divmod makes exact aggregate witnesses. These are
        # synthetic counts, not the real receiver cardinalities or step durations.
        for marginal, duration, flying in ((moving, 602, True), (stationary, 2412, False)):
            partition = self.partition(marginal, maximum)
            for i, weight in enumerate((duration - 1, 1)):
                counts = [divmod(x, duration - 1)[i] for x in partition]
                row = dict(zip(CATEGORIES, counts, strict=True))
                row.update(distance=radius, tick=tick, ticks=weight, flying=weight if flying else 0,
                           requested=sum(counts))
                for arm, eligible in (("dh", sum(counts[:4])), ("own", counts[0] + counts[1] + counts[4])):
                    row.update({arm + k: v for k, v in zip(STAGES, (eligible, eligible, eligible, eligible, 0, 0, 0), strict=True)})
                    steps[radius, arm, tick] = (weight, row["flying"], eligible, row["requested"])
                rows.append(row)
                tick += weight
        audits = {}
        for arm, index in (("dh", 1), ("own", 2)):
            for pair in (0, -1):
                ix = index if pair == 0 else 4
                audits[arm, pair] = dict(steps=len(rows), validTicks=full[ix], movingValidTicks=moving[ix],
                                         requestedTicks=full[0], movingRequestedTicks=moving[0])
        return rows, steps, audits

    def test_historical_marginal_witnesses(self):
        for radius, net, maximum_x in ((24, 48076, 43120), (64, -1562, 49928)):
            for maximum in (False, True):
                with self.subTest(radius=radius, maximum=maximum):
                    rows, steps, audits = self.fixture(radius, maximum)
                    totals = joined_totals(rows, steps, audits, radius)
                    self.assertEqual(totals["flying"]["net"], net)
                    self.assertEqual(totals["flying"]["exclusiveNet"], net)
                    self.assertEqual(totals["flying"]["bothIncomplete"], maximum_x if maximum else 0)
                    self.assertEqual(totals["flying"]["dhResidual"], 0)
                    self.assertEqual(totals["flying"]["ownResidual"], 0)
                    self.assertEqual(totals["ticks"]["net"], 154786 if radius == 24 else -1502)

    def test_csv_roundtrip_and_header_only(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "synthetic.log"
            fields = ("distance", "tick", "ticks", "flying", "requested", *CATEGORIES,
                      *(a + k for a in ("dh", "own") for k in STAGES))
            with path.open("w") as log:
                writer = csv.writer(log)
                writer.writerow(("eligibility", *fields))
                writer.writerow(("trial", "distance", "arm", "pair", "steps", "validTicks", "requestedTicks",
                                 "movingValidTicks", "movingRequestedTicks"))
                for radius in (24, 64):
                    rows, steps, audits = self.fixture(radius, True)
                    for r in rows:
                        writer.writerow(("eligibility", *(r[k] for k in fields)))
                    for (d, a, t), (ticks, flying, known, requested) in steps.items():
                        writer.writerow(("step", d, a, t, ticks, flying, 0, known, requested))
                    for (arm, pair), audit in audits.items():
                        writer.writerow(("trial", radius, arm, pair, *(audit[k] for k in
                            ("steps", "validTicks", "requestedTicks", "movingValidTicks", "movingRequestedTicks"))))
            output = io.StringIO()
            with contextlib.redirect_stdout(output):
                joined_report(path)
            self.assertIn("R24 flying eligibility", output.getvalue())
            self.assertIn("bothIncomplete=43120", output.getvalue())
            self.assertIn("bothIncomplete=49928", output.getvalue())
            path.write_text("eligibility," + ",".join(fields) + "\n")
            with self.assertRaisesRegex(ValueError, "header without data"):
                joined_report(path)

    def test_bad_joined_header(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "broken.log"
            header = ",".join(JOINED_HEADER) + "\n"
            row = "eligibility," + ",".join("0" for _ in JOINED_HEADER[1:]) + "\n"
            for log in ("", row, "[STDOUT]: " + header + row, "eligibility,distance,tick\n" + row,
                        header.replace("bothComplete,bothIncomplete", "bothIncomplete,bothComplete") + row):
                with self.subTest(log=log):
                    path.write_text(log)
                    with self.assertRaisesRegex(ValueError, r"broken.log: missing or malformed .*header.*STDOUT"):
                        joined_report(path)
            path.write_text(header + header + row)
            with self.assertRaisesRegex(ValueError, "duplicate joined eligibility header"):
                joined_report(path)

    def test_bootstrapped_log(self):
        tools = Path(__file__).resolve().parent
        classpath = tools.parents[1] / "build/lod/classpath"
        if not classpath.exists():
            self.skipTest("Run the offline 26.3 lodClasspath task first (tools/lod/README.md)")
        cp = classpath.read_text()
        with tempfile.TemporaryDirectory() as tmp:
            subprocess.run(["javac", "-proc:none", "-cp", cp, "-d", tmp, *tools.glob("*.java")], check=True)
            path = Path(tmp) / "bootstrap.log"
            with path.open("w") as log:
                subprocess.run(["java", "--enable-native-access=ALL-UNNAMED", "-cp", tmp + os.pathsep + cp,
                                "io.github.lkjsxc.sunsunlantern.shadow.EligibilityLogTest"],
                               cwd=tmp, stdout=log, check=True)
            output = io.StringIO()
            with contextlib.redirect_stdout(output):
                joined_report(path)
            for radius in (24, 64):
                self.assertIn(f"R{radius} flying eligibility requested=4 bothComplete=2 bothIncomplete=2",
                              output.getvalue())

    def test_reject_corrupted_join(self):
        rows, steps, audits = self.fixture(24, False)
        rows[0]["neither"] += 1
        with self.assertRaisesRegex(ValueError, "partition"):
            joined_totals(rows, steps, audits, 24)
        rows, steps, audits = self.fixture(24, False)
        rows[0]["dhEnteredKnown"] -= 1
        with self.assertRaisesRegex(ValueError, "inventory"):
            joined_totals(rows, steps, audits, 24)

    def test_residual_not_misattributed_to_exclusive_inputs(self):
        rows, steps, audits = self.fixture(24, False)
        row = rows[0]
        row["dhEnteredCaptured"] -= 1
        row["dhEnteredKnown"] -= 1
        k = (24, "dh", row["tick"])
        t, f, known, n = steps[k]
        steps[k] = (t, f, known - 1, n)
        audits["dh", 0]["validTicks"] -= t
        audits["dh", 0]["movingValidTicks"] -= f
        total = joined_totals(rows, steps, audits, 24)["flying"]
        self.assertEqual(total["exclusiveNet"], 48076)
        self.assertEqual(total["dhResidual"], -f)
        self.assertEqual(total["net"], 48076 - f)


if __name__ == "__main__":
    unittest.main()
