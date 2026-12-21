"""Quick checks for the acceptance runner, without starting Gradle or Redis."""

from contextlib import redirect_stdout
from importlib.util import module_from_spec, spec_from_file_location
from io import StringIO
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch


spec = spec_from_file_location("compare", Path(__file__).with_name("compare-deadlines.py"))
runner = module_from_spec(spec)
spec.loader.exec_module(runner)


class AcceptanceTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.log = Path(directory.name) / "fork.log"
        self.lines = [
            f"KACHEABLE_PERF telemetry-{scenario} ns_per_op=100 stable=true"
            for scenario in runner.TELEMETRY_SCENARIOS
        ]

    def read(self, lines):
        self.log.write_text("\n".join(lines))
        return runner.measurements(self.log, ["telemetry"])

    def test_missing_duplicate_or_unknown_stability_is_an_error(self):
        for lines in (self.lines[1:], self.lines * 2, [self.lines[0].replace("true", "?"), *self.lines[1:]]):
            with self.subTest(lines=lines), self.assertRaises(ValueError):
                self.read(lines)

    def test_unstable_in_either_revision_requires_a_repeat(self):
        stable = self.read(self.lines)
        unstable = self.read([self.lines[0].replace("true", "false"), *self.lines[1:]])
        for pair in ((stable, unstable), (unstable, stable)):
            with redirect_stdout(StringIO()) as report:
                self.assertEqual(runner.compare([(stable, stable), pair], 15), 2)
            self.assertIn("UNSTABLE", report.getvalue())
        stable["redis-hit"] = 100, (1, 1)
        unstable["redis-hit"] = 100, (1, 2)
        with redirect_stdout(StringIO()):
            self.assertEqual(runner.compare([(stable, unstable)], 15), 1)

    def test_stable_latency_still_uses_the_pair_threshold(self):
        base = self.read(self.lines)
        slower = self.read([line.replace("100", "116") for line in self.lines])
        with redirect_stdout(StringIO()):
            self.assertEqual(runner.compare([(base, base)], 15), 0)
            self.assertEqual(runner.compare([(base, slower), (base, base)], 15), 2)
            self.assertEqual(runner.compare([(base, slower)] * 2, 15), 1)

    def test_mixed_is_opt_in_and_telemetry_alone_skips_test_runner(self):
        for mixed in (False, True):
            with patch.object(runner.subprocess, "run") as run, patch.object(runner, "measurements"):
                with redirect_stdout(StringIO()):
                    runner.measure(Path("."), ["telemetry"], self.log, None, 1, mixed_telemetry=mixed)
            command = run.call_args.args[0]
            self.assertNotIn(":kacheable-lettuce:test", command)
            self.assertIn(":kacheable-lettuce:telemetryAcceptance", command)
            value = "mixed" if mixed else ",".join(runner.TELEMETRY_SCENARIOS)
            self.assertIn(f"-PtelemetryScenarios={value}", command)


if __name__ == "__main__":
    unittest.main()
