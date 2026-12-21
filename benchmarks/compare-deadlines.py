#!/usr/bin/env python3
"""Compare the working tree with a release tag using identical cache workloads."""
import argparse
from contextlib import contextmanager, nullcontext
import math
import os
from pathlib import Path
import re
import socket
import subprocess
import sys
import tempfile
import time
import uuid

ROOT = Path(__file__).resolve().parents[1]
SUITES = {
    "memory": "DeadlineMemoryPerformanceSpec",
    "redis": "DeadlineRedisPerformanceSpec",
}
TELEMETRY_SCENARIOS = tuple(
    f"{mode}-{path}"
    for path in ("hit", "miss")
    for mode in ("disabled", "micrometer", "otel-unrecorded", "otel-recording", "combined")
)
PROFILES = [*SUITES, "telemetry"]
REDIS_PORT_ENV = "KACHEABLE_PERFORMANCE_REDIS_PORT"
REDIS_MARKER_ENV = "KACHEABLE_PERFORMANCE_REDIS_MARKER"
REDIS_RUN_ENV = "KACHEABLE_PERFORMANCE_REDIS_RUN"
REDIS_MARKER_KEY = "__kacheable:performance-container"


@contextmanager
def shared_redis():
    marker = uuid.uuid4().hex
    container = subprocess.check_output(
        [
            "docker", "run", "--detach", "--rm", "--publish", "127.0.0.1::6379",
            "redis:7-alpine", "redis-server", "--save", "", "--appendonly", "no",
        ],
        text=True,
    ).strip()
    try:
        published = subprocess.check_output(["docker", "port", container, "6379/tcp"], text=True).strip()
        address = re.fullmatch(r"127\.0\.0\.1:(\d+)", published)
        if address is None:
            raise RuntimeError(f"Unexpected loopback Redis endpoint: {published!r}")
        deadline = time.monotonic() + 15
        while time.monotonic() < deadline:
            try:
                ping = subprocess.run(
                    ["docker", "exec", container, "redis-cli", "PING"],
                    capture_output=True, text=True, timeout=3,
                )
                if ping.returncode == 0 and ping.stdout.strip() == "PONG":
                    break
            except subprocess.TimeoutExpired:
                pass
            time.sleep(0.2)
        else:
            raise RuntimeError("Disposable benchmark Redis did not become ready")
        result = subprocess.check_output(
            ["docker", "exec", container, "redis-cli", "SET", REDIS_MARKER_KEY, marker], text=True,
        ).strip()
        if result != "OK":
            raise RuntimeError("Could not mark ownership of the disposable benchmark Redis")
        print(f"Shared disposable Redis endpoint {published}", flush=True)
        yield address.group(1), marker
    finally:
        subprocess.run(["docker", "rm", "--force", container], stdout=subprocess.DEVNULL, check=True)


@contextmanager
def native_redis(server_path):
    # Use the private Unix socket for setup. An unrelated process on the selected TCP
    # port cannot receive setup commands or pass the benchmark's ownership check.
    server = Path(server_path).resolve(strict=True)
    cli = server.with_name("redis-cli").resolve(strict=True)
    marker = uuid.uuid4().hex
    with tempfile.TemporaryDirectory(prefix="kc-redis-") as directory:
        control = Path(directory) / "r.sock"
        with socket.socket() as reservation:
            reservation.bind(("127.0.0.1", 0))
            port = str(reservation.getsockname()[1])
        process = subprocess.Popen([
            str(server), "--bind", "127.0.0.1", "--port", port,
            "--unixsocket", str(control), "--unixsocketperm", "700",
            "--save", "", "--appendonly", "no", "--dir", directory,
        ], stdout=subprocess.DEVNULL)
        try:
            deadline = time.monotonic() + 15
            while not control.exists():
                if process.poll() is not None or time.monotonic() >= deadline:
                    raise RuntimeError("Disposable native Redis did not become ready")
                time.sleep(0.1)
            reply = subprocess.check_output([
                str(cli), "-s", str(control), "SET", REDIS_MARKER_KEY, marker,
            ], text=True)
            if reply.strip() != "OK":
                raise RuntimeError("Could not mark ownership of the native Redis fixture")
            print(f"Shared native Redis endpoint 127.0.0.1:{port}", flush=True)
            yield port, marker
        finally:
            process.terminate()
            process.wait(timeout=10)


def benchmark_environment(redis, sequence):
    environment = os.environ.copy()
    for key in (REDIS_PORT_ENV, REDIS_MARKER_ENV, REDIS_RUN_ENV):
        environment.pop(key, None)
    if redis is not None:
        port, marker = redis
        environment.update({
            REDIS_PORT_ENV: port, REDIS_MARKER_ENV: marker, REDIS_RUN_ENV: str(sequence),
        })
    return environment


def measure(checkout, profiles, log, redis, sequence, reference_adapters=None, mixed_telemetry=False):
    command = [
        "./gradlew", "--no-build-cache",
        "--console=plain", "--init-script", str(ROOT / "benchmarks/performance.init.gradle"),
        f"-PperformanceSourceDir={ROOT / 'benchmarks/acceptance'}", "-PperformanceAcceptanceSession=true",
    ]
    tests = [SUITES[profile] for profile in profiles if profile != "telemetry"]
    if tests:
        command.extend([":kacheable-lettuce:test", "--rerun"])
        for suite in tests:
            command.extend(["--tests", f"*{suite}*"])
    if "telemetry" in profiles:
        scenarios = "mixed" if mixed_telemetry else ",".join(TELEMETRY_SCENARIOS)
        command.extend([
            ":kacheable-lettuce:telemetryAcceptance", f"-PtelemetryScenarios={scenarios}",
            f"-PtelemetryWorkload={ROOT / 'benchmarks/telemetry'}",
        ])
        if reference_adapters:
            command.append(f"-PtelemetryReference={reference_adapters}")
    print(f"Measuring {checkout.name}, log {log}", flush=True)
    with log.open("w") as output:
        subprocess.run(
            command, cwd=checkout, env=benchmark_environment(redis, sequence),
            stdout=output, stderr=subprocess.STDOUT, check=True,
        )
    if redis is not None:
        controls = [
            line.strip() for line in log.read_text().splitlines()
            if line.strip().startswith("KACHEABLE_REDIS_RAW ")
        ]
        if len(controls) != 2:
            raise ValueError(f"Missing raw Redis controls in {log}")
        for control in controls:
            print(f"{log.stem} {control}", flush=True)
    return measurements(log, profiles)


def measurements(log, profiles):
    rows = {}
    for line in log.read_text().splitlines():
        match = re.match(r"\s*KACHEABLE_PERF\s+(\S+)\s+(.+)", line)
        if not match:
            continue
        name, fields = match.groups()
        values = dict(field.split("=", 1) for field in fields.split() if "=" in field)
        latency = float(values["ns_per_op"])
        commands = ()
        if name.startswith("redis-"):
            commands = (float(values["commands_per_op"]), float(values["server_commands_per_op"]))
        if name in rows or not math.isfinite(latency) or latency <= 0:
            raise ValueError(f"Invalid or duplicate measurement {name} in {log}")
        if any(not math.isfinite(count) or count < 0 for count in commands):
            raise ValueError(f"Invalid command count for {name} in {log}")
        if name.startswith("telemetry-"):
            if values.get("stable") not in ("true", "false"):
                raise ValueError(f"Missing or invalid stability result for {name} in {log}")
            if values["stable"] == "false":
                latency = None
        rows[name] = latency, commands
    if "telemetry" in profiles:
        expected = {"telemetry-" + scenario for scenario in TELEMETRY_SCENARIOS}
        if expected != {name for name in rows if name.startswith("telemetry-")}:
            raise ValueError(f"Unexpected or missing telemetry measurements in {log}")
    for profile in profiles:
        if not any(name.startswith(profile + "-") for name in rows):
            raise ValueError(f"Missing {profile} measurements in {log}")
    return rows


def compare(pairs, max_slowdown):
    names = pairs[0][0].keys()
    if any(rows.keys() != names for pair in pairs for rows in pair):
        raise ValueError("The measured scenarios differ between runs")
    exit_status = 0
    for name in sorted(names):
        if any(rows[name][0] is None for pair in pairs for rows in pair):
            print(f"{name:45} UNSTABLE (repeat comparison)")
            if exit_status == 0:
                exit_status = 2
            continue
        ratios = [candidate[name][0] / baseline[name][0] for baseline, candidate in pairs]
        increased_commands = any(
            new > old for baseline, candidate in pairs
            for old, new in zip(baseline[name][1], candidate[name][1])
        )
        slow = [ratio > 1 + max_slowdown / 100 for ratio in ratios]
        if all(slow) or increased_commands:
            status = "FAIL (extra Redis commands)" if increased_commands else "FAIL"
            exit_status = 1
        elif any(slow):
            status = "VARIABLE"
            if exit_status == 0:
                exit_status = 2
        else:
            status = "PASS"
        formatted_ratios = " ".join(f"{ratio:.2f}x" for ratio in ratios)
        print(f"{name:45} {formatted_ratios}  {status}")
    return exit_status


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--baseline", default="0.3.0-alpha05", help="local release tag or commit")
    parser.add_argument("--profile", choices=[*PROFILES, "all"], default="all")
    parser.add_argument("--mixed-telemetry", action="store_true",
                        help="diagnostic mode running all telemetry scenarios in one JVM per revision")
    parser.add_argument("--baseline-telemetry-source", type=Path, metavar="DIR",
                        help="Kotlin adapter fixture for baselines predating the optional modules")
    parser.add_argument("--pairs", type=int, default=2, help="alternate baseline/candidate order between pairs")
    parser.add_argument("--max-slowdown", type=float, default=15, help="percent slower in every pair")
    parser.add_argument("--redis-server", metavar="PATH",
                        help="start this local redis-server with its sibling redis-cli for all comparison forks")
    args = parser.parse_args()
    if args.pairs < 1 or not math.isfinite(args.max_slowdown) or args.max_slowdown < 0:
        parser.error("pairs must be positive and max-slowdown must be finite and nonnegative")
    profiles = list(PROFILES) if args.profile == "all" else [args.profile]
    if args.mixed_telemetry and "telemetry" not in profiles:
        parser.error("Use --mixed-telemetry with --profile telemetry or all")
    revision = subprocess.check_output(
        ["git", "rev-parse", "--verify", "--end-of-options", args.baseline + "^{commit}"],
        cwd=ROOT, text=True,
    ).strip()
    logs = Path(tempfile.mkdtemp(prefix="kacheable-performance-results-"))
    print(f"Baseline {revision} vs working tree {ROOT}\nLogs {logs}", flush=True)
    pairs = []
    with tempfile.TemporaryDirectory(prefix="kacheable-baseline-") as temp:
        baseline = Path(temp)
        archive = baseline / "baseline.tar"
        subprocess.run(["git", "archive", "-o", str(archive), revision], cwd=ROOT, check=True)
        subprocess.run(["tar", "-xf", str(archive)], cwd=baseline, check=True)
        archive.unlink()
        reference = args.baseline_telemetry_source
        if reference:
            reference = reference.resolve(strict=True)
            if not reference.is_dir() or "telemetry" not in profiles:
                parser.error("Use --baseline-telemetry-source DIR with --profile telemetry or all")
        elif "telemetry" in profiles and not all(
            (baseline / module).is_dir() for module in ("kacheable-micrometer", "kacheable-opentelemetry")
        ):
            if args.profile == "telemetry":
                parser.error("This baseline needs --baseline-telemetry-source DIR to supply its adapters")
            print("Baseline predates adapters. Running stored workloads only. "
                  "Supply --baseline-telemetry-source DIR for the telemetry comparison.", flush=True)
            profiles.remove("telemetry")
        redis_context = nullcontext()
        if "redis" in profiles:
            redis_context = native_redis(args.redis_server) if args.redis_server else shared_redis()
        with redis_context as redis:
            for index in range(args.pairs):
                order = [("baseline", baseline), ("candidate", ROOT)]
                if index % 2:
                    order.reverse()
                rows = {
                    role: measure(
                        path, profiles, logs / f"{index + 1}-{role}.log", redis, index * 2 + position,
                        reference if role == "baseline" else None, args.mixed_telemetry,
                    )
                    for position, (role, path) in enumerate(order)
                }
                pairs.append((rows["baseline"], rows["candidate"]))
    return compare(pairs, args.max_slowdown)


if __name__ == "__main__":
    sys.exit(main())
