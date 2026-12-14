import csv
import struct
import tempfile
import unittest
from pathlib import Path

from shadow_draw import report


# One draw with a nested pass. The two clocks have unrelated origins.
DRAW = "+shadowDraw +pass/opaque/C=RGBA8 -pass -shadowDraw"
LEVEL = f"frameStart +game +level {DRAW} -level -game +blit -blit"
IDLE = LEVEL.replace(DRAW, "")
FLAGS = "skipped unavailable overflow aborted reset noAcquire noBlit pendingTail badTick".split()


class ShadowDrawTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.hosts = []
        self.gpu = bytearray()
        self.labels = {}

    def host(self, frame, elapsed=100_000, phase="ground", mode="detailed", chosen=1, **flags):
        self.hosts.append([frame, frame * 100_000_000, 50_000_000, phase, mode, chosen, elapsed,
                           *(flags.get(k, 0) for k in FLAGS)])

    def sample(self, frame, names=LEVEL, step=1000, stamps=None, issue=None, binds=0):
        for index, name in enumerate(names.split()):
            ns = (issue or frame) * 100_000_000 + index * 10_000
            tick = (stamps or {}).get(index, 12_000 + index * step)
            key = self.labels.setdefault(name, len(self.labels))
            counters = [0] * 12
            counters[8] = binds if index >= 3 else 0
            self.gpu.extend(struct.pack(">qqQi12i", frame, ns, tick, key, *counters))

    def run_probe(self, backend="Vulkan", period=500, host_calls=None):
        (self.root / "status.txt").write_text(
            f"backend={backend} period={period} validBits=48 closed=true overflow=false errors=0 frames={len(self.hosts)}\n")
        (self.root / "labels.tsv").write_text("".join(f"{i}\t{name}\n" for name, i in self.labels.items()))
        (self.root / "gpu.bin").write_bytes(self.gpu)
        with (self.root / "frames.tsv").open("w") as f:
            writer = csv.writer(f, delimiter="\t")
            fields = ["frame", "ns", "wallNs", "phase", "mode", "chosen", "shadowDraw", *FLAGS]
            if host_calls is None:
                writer.writerow(fields)
                writer.writerows(self.hosts)
            else:
                writer.writerow([*fields, "shadowDrawCalls"])
                writer.writerows([*row, n] for row, n in zip(self.hosts, host_calls, strict=True))
        out = self.root / "out"
        report(self.root, out)

        def rows(file):
            with (out / file).open() as f:
                return list(csv.DictReader(f, delimiter="\t"))

        return rows("shadow-frames.tsv"), rows("shadow-summary.tsv")

    def test_delayed_groups_join_issue_frame_and_use_inclusive_ticks(self):
        self.host(1)
        self.host(2, elapsed=9_000_000)  # No retired group
        self.host(3, elapsed=300_000)
        self.sample(3, step=3000, binds=2)
        self.sample(1)
        rows, (summary,) = self.run_probe()
        self.assertEqual(["ready", "missingFrame", "ready"], [r["status"] for r in rows])
        self.assertEqual(["0", "NA", "2"], [r["nearBind"] for r in rows])
        self.assertEqual(["0.1", "9.0", "0.3"], [r["hostMs"] for r in rows])
        self.assertEqual(["1.5", "NA", "4.5"], [r["gpuMs"] for r in rows])
        self.assertEqual("level", rows[0]["envelope"])
        self.assertEqual("2.5", rows[0]["envelopeMs"])
        self.assertEqual("0.6", rows[0]["gpuShare"])
        self.assertEqual("2", summary["ready"])
        self.assertEqual("1", summary["unavailable"])
        self.assertAlmostEqual(0.2, float(summary["hostMsP50"]))
        self.assertAlmostEqual(4.35, float(summary["gpuMsP95"]))
        self.assertAlmostEqual(4.47, float(summary["gpuMsP99"]))

    def test_delayed_draws_exclude_gaps_and_frame_ids_restart_each_launch(self):
        self.host(1, 500_000, mode="close")
        self.host(2, 0, phase="flight", chosen=0)
        self.host(3)
        self.host(4, 0, phase="ridge")
        self.sample(3, stamps={i: 15_000 for i in range(3, 7)})
        markers = "frameStart +game +level +shadowDraw -shadowDraw +shadowDraw -shadowDraw -level -game +blit -blit"
        spans = (0, 0, 0, 2, 3, 5, 7, 10, 20, 21, 22)
        self.sample(1, markers, stamps={i: t * 1_000_000 for i, t in enumerate(spans)})
        self.sample(4, IDLE)
        (a, b, c, d), _ = self.run_probe(period=1)
        self.assertEqual(("ground", "close", "0.5", "3.0", "0.3"),
                         tuple(a[k] for k in ("phase", "mode", "hostMs", "gpuMs", "gpuShare")))
        self.assertEqual("0.0", c["gpuMs"])
        self.assertEqual(("inactive", "notChosen"), (b["status"], b["queryState"]))
        self.assertEqual(("inactive", "complete"), (d["status"], d["queryState"]))

        self.hosts.clear()
        self.gpu.clear()
        self.host(1, 200_000, phase="flight")
        self.sample(1, stamps={3: 14_000, 4: 15_000, 5: 17_000, 6: 18_000})
        (second,), _ = self.run_probe(period=1000)
        self.assertEqual(("flight", "4.0"), (second["phase"], second["gpuMs"]))

    def test_explicit_host_call_can_time_zero(self):
        self.host(1, 0)
        self.host(2, 0)
        self.sample(1)
        self.sample(2)
        (active, conflict), (summary,) = self.run_probe(host_calls=[1, 0])
        self.assertEqual(("ready", "0.0", "1.5"), (active["status"], active["hostMs"], active["gpuMs"]))
        self.assertEqual("conflict", conflict["status"])
        self.assertEqual("0.0", summary["hostMsP50"])

    def test_explicit_counts_must_match_complete_draw_scopes(self):
        twice = LEVEL.replace(DRAW, f"{DRAW} {DRAW}")
        self.host(1, 8_000_000)
        self.sample(1)
        self.host(2, 9_000_000)
        self.sample(2, twice, step=3000)
        self.host(3)
        self.sample(3)
        self.host(4, 300_000)
        self.sample(4, twice)
        rows, (summary,) = self.run_probe(host_calls=[2, 1, 1, 2])
        self.assertEqual(["countMismatch", "countMismatch", "ready", "ready"], [r["status"] for r in rows])
        self.assertTrue(all(r["queryState"] == "complete" for r in rows))
        self.assertEqual([("2", "1"), ("1", "2"), ("1", "1"), ("2", "2")],
                         [(r["hostCalls"], r["calls"]) for r in rows])
        self.assertEqual(["8.0", "9.0", "0.1", "0.3"], [r["hostMs"] for r in rows])
        self.assertEqual(["NA", "NA", "1.5", "3.0"], [r["gpuMs"] for r in rows])
        self.assertTrue(all(r["gpuShare"] == "NA" for r in rows[:2]))
        self.assertEqual(["4", "2", "2"], [summary[k] for k in ("active", "ready", "unavailable")])
        self.assertEqual(("0.2", "2.25"), (summary["hostMsP50"], summary["gpuMsP50"]))

    def test_only_draw_modes_have_a_gpu_invocation_count(self):
        self.host(1, mode="coarse")
        self.sample(1, IDLE)
        self.host(2, mode="unmarked", chosen=0)
        self.host(3, mode="close")
        self.sample(3, IDLE)
        self.host(4, mode="close")
        self.sample(4, LEVEL.replace(DRAW, f"{DRAW} {DRAW}"))
        rows, _ = self.run_probe(host_calls=[2, 2, 1, "NA"])
        self.assertEqual(["coarse", "unmarked", "missingScope", "ready"], [r["status"] for r in rows])
        self.assertEqual(["NA", "NA", "0", "2"], [r["calls"] for r in rows])
        self.assertEqual(["2", "2", "1", "NA"], [r["hostCalls"] for r in rows])

    def test_inactive_missing_conflicting_and_unavailable_are_never_timed(self):
        self.host(1, elapsed=0)
        self.sample(1, IDLE, binds=2)
        self.host(2, elapsed="NA")
        self.sample(2)
        self.host(3, elapsed=0)
        self.sample(3)
        self.host(4)
        self.sample(4, IDLE)
        self.host(5, chosen=0, skipped=1, unavailable=1)
        self.host(6, pendingTail=1)
        self.host(7, badTick=1)
        self.sample(7)
        self.host(8, mode="coarse")
        self.sample(8, IDLE)
        self.host(9, mode="unmarked", chosen=0)
        rows, summaries = self.run_probe()
        self.assertEqual(["inactive", "missingHost", "conflict", "missingScope", "unavailable",
                          "pendingTail", "badTick", "coarse", "unmarked"], [r["status"] for r in rows])
        self.assertEqual("2", rows[0]["nearBind"])
        self.assertTrue(all(r["gpuMs"] == r["gpuShare"] == "NA" for r in rows))
        self.assertTrue(all(r["ready"] == "0" and r["gpuMsP50"] == r["hostMsP95"] == "NA" for r in summaries))
        detailed, = [r for r in summaries if r["mode"] == "detailed"]
        self.assertEqual(["1", "1", "1", "4"], [detailed[k] for k in ("inactive", "missingHost", "conflict", "active")])

    def test_common_envelope_and_repeated_draws(self):
        self.host(1)
        self.sample(1, LEVEL.replace("-game", f"{DRAW} -game"))
        self.host(2)
        self.sample(2, IDLE.replace("+blit", f"{DRAW} +blit"))
        (game, frame), _ = self.run_probe()
        self.assertEqual(("2", "3.0", "game"), (game["calls"], game["gpuMs"], game["envelope"]))
        self.assertAlmostEqual(6 / 11, float(game["gpuShare"]))
        self.assertEqual("frameToBlit", frame["envelope"])
        self.assertAlmostEqual(3 / 10, float(frame["gpuShare"]))

    def test_unmarked_window_has_coverage_only_and_modes_stay_separate(self):
        for frame, mode, phase in ((1, "close", "ground"), (2, "detailed", "ground"), (3, "close", "outside")):
            self.host(frame, mode=mode, phase=phase)
            self.sample(frame, LEVEL.replace("blit", "glBlit"), step=1000 * frame)
        rows, summaries = self.run_probe(backend="OpenGL")
        self.assertTrue(all(r["status"] == "ready" for r in rows))
        self.assertEqual(["1.5", "3.0", "NA"], [r["gpuMsP50"] for r in summaries])
        self.assertEqual("1", summaries[2]["ready"])

    def test_invalid_timestamp_nesting_and_issue_window(self):
        for frame in range(1, 8):
            self.host(frame)
        self.sample(1, stamps={4: 1})
        self.sample(2, stamps={10: 1 << 48})
        self.sample(3, LEVEL.replace("-pass", "-shadowDraw"))
        self.sample(4, LEVEL.replace("-blit", ""))
        self.sample(5, issue=1)
        self.sample(6, LEVEL.replace(DRAW, "+shadowDraw +shadowDraw -shadowDraw -shadowDraw"))
        self.sample(7, stamps={i: 15_000 for i in range(3, 7)})  # True zero with both endpoints
        rows, (summary,) = self.run_probe()
        self.assertEqual(["invalid"] * 6 + ["ready"], [r["status"] for r in rows])
        self.assertEqual("0.0", summary["gpuMsP50"])

    def test_valid_draw_survives_zero_level_and_incomplete_second_draw_does_not(self):
        self.host(1)
        self.sample(1, stamps={i: 14_000 for i in range(2, 8)})
        self.host(2)
        self.sample(2, LEVEL.replace("-level", "+shadowDraw -level"))
        self.host(3)
        self.sample(3, IDLE.replace("-game", "+shadowDraw -shadowDraw -game"),
                    stamps={i: t * 1_000_000 for i, t in enumerate((0, 0, 0, 10, 12, 14, 20, 21, 22))})
        (zero, incomplete, outside), (summary,) = self.run_probe(period=1)
        self.assertEqual(("game", "0.0"), (zero["envelope"], zero["gpuShare"]))
        self.assertEqual(("invalid", "NA"), (incomplete["status"], incomplete["gpuMs"]))
        self.assertEqual(("game", "2.0", "0.1"), (outside["envelope"], outside["gpuMs"], outside["gpuShare"]))
        self.assertEqual("2", summary["ready"])

    def test_zero_tick_blit_is_complete_but_missing_blit_is_invalid(self):
        for frame in range(1, 4):
            self.host(frame)
        self.sample(1, stamps={10: 21_000})
        self.sample(2, LEVEL.replace("-blit", ""))
        self.sample(3, LEVEL.replace("+blit -blit", ""))
        (zero, open_blit, missing), (summary,) = self.run_probe()
        self.assertEqual(("complete", "ready", "0.1", "1.5", "level", "2.5", "0.6"),
                         tuple(zero[k] for k in ("queryState", "status", "hostMs", "gpuMs",
                                                 "envelope", "envelopeMs", "gpuShare")))
        self.assertEqual(("invalid", "invalid"), (open_blit["status"], missing["status"]))
        self.assertEqual(("1", "2"), (summary["ready"], summary["unavailable"]))

    def test_zero_tick_frame_retains_draw_without_a_share(self):
        self.host(1)
        self.sample(1, step=0)
        self.host(2)
        self.sample(2, stamps={i: 13_000 for i in range(1, 9)})
        (zero, wider), (summary,) = self.run_probe()
        self.assertEqual(("ready", "0.0", "frameToBlit", "0.0", "NA"),
                         tuple(zero[k] for k in ("status", "gpuMs", "envelope", "envelopeMs", "gpuShare")))
        self.assertEqual(("frameToBlit", "5.0", "0.0"),
                         (wider["envelope"], wider["envelopeMs"], wider["gpuShare"]))
        self.assertEqual(("2", "0.0"), (summary["ready"], summary["gpuMsP50"]))

    def test_rejects_ambiguous_join_or_bad_calibration(self):
        self.host(1)
        self.sample(2)
        with self.assertRaisesRegex(ValueError, "without a host"):
            self.run_probe()
        self.host(2)
        with self.assertRaisesRegex(ValueError, "period"):
            self.run_probe(period="nan")
        self.host(2)
        with self.assertRaisesRegex(ValueError, "Repeated host"):
            self.run_probe()
        self.sample(1)
        self.sample(2)
        with self.assertRaisesRegex(ValueError, "Repeated GPU"):
            self.run_probe()
