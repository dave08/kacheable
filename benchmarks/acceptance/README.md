# Cache performance acceptance

From the repository root, run the same workload against a release and the current working tree.

```sh
python3 benchmarks/compare-deadlines.py --baseline 0.3.0-alpha05
```

Use the project's Gradle JDK and a local Docker engine for the disposable Redis fixture. Use `--profile memory` to run without Docker, or `--profile redis` for the Redis workload alone. Keep the machine otherwise idle. The runner extracts the baseline in a temporary directory, uses the candidate's benchmark sources for both builds and prints the directory containing the raw Gradle logs. Benchmark sources are outside the regular test source sets. The comparison excludes the branch-specific Redis test session so both forks use the same session configuration.

The default alternates four runs in release, candidate, candidate, release order. Memory and Redis share a Gradle test JVM within a run. Each telemetry scenario gets a separate JVM. Each scenario warms up and reports the median of several rounds. The memory suite covers stored hits, scalar and eight-entry batch misses, a guarded batch with a legacy timeout, same-key joiners, queued distinct keys, and a loader that suspends for one millisecond. Redis runs check string and hash hits plus stored misses with distributed single-flight, with and without a concurrency group. The suite checks loader counts and counts both Lettuce commands and operations Redis executes inside scripts. It samples commands separately from timings.

The proposed default tolerance is 15% per scenario. A latency increase beyond that tolerance in every pair, or an increase in either Redis command count in any pair, fails the comparison (exit 1). Mixed latency results or unstable telemetry measurements require another run (exit 2). A clean comparison exits 0. Build errors and incomplete measurements also exit nonzero. Set `--max-slowdown` to an agreed latency budget. Use `--pairs 1` only for a quick smoke comparison.

A timing ratio measures elapsed time per completed public call under this workload. For batch calls that includes all eight entries. Contention cases measure time per completed caller across a wave. Production tail latency, process-wide allocations and multi-replica throughput require separate measurements.

For CPU and allocation diagnosis, record a separate test JVM with Java Flight Recorder.
Use a fresh output path. The acceptance comparison uses ordinary unprofiled forks.

```sh
./gradlew :kacheable-lettuce:test --rerun --tests '*DeadlineMemoryPerformanceSpec*' \
  --init-script benchmarks/performance.init.gradle -PperformanceSourceDir=benchmarks/acceptance \
  -PperformanceRecording=/tmp/kacheable-memory.jfr
```

Open the recording in JDK Mission Control to inspect execution and allocation samples.
The guarded-batch control uses the default disabled telemetry on both revisions so it
also runs against versions predating the optional adapters. Redis command counts are
collected outside the latency rounds. The comparator keeps
one dedicated loopback-only Docker Redis endpoint across all forks. It disables Redis persistence,
checks ownership before running commands, and uses a fresh key namespace for every fork.
An individually launched Redis benchmark still starts its own disposable fixture.
Raw Lettuce GET and HGET timings on the benchmark connection bracket each Redis timing round.
Those controls are reported for diagnosis, while the acceptance gate still compares measured
elapsed Kacheable latency and command counts without normalizing either.

For a same-host comparison that removes Docker port forwarding from the measurements,
pass a local Redis executable with a matching `redis-cli` installed alongside it.
The runner starts and stops its own loopback-only instance in a temporary directory.

```sh
python3 benchmarks/compare-deadlines.py --baseline 0.3.0-alpha05 --redis-server /path/to/redis-server
```

## Telemetry

`--profile telemetry` measures a stored hit and a stored miss for each of five configurations.

| Scenario prefix | Instrumentation |
| --- | --- |
| `disabled` | No cache observer |
| `micrometer` | Micrometer with a Prometheus registry |
| `otel-unrecorded` | OpenTelemetry without a recording span |
| `otel-recording` | OpenTelemetry events on an existing recording SDK span |
| `combined` | Micrometer and OpenTelemetry events together |

Each revision uses the same cache keys, SDKs, workload and default resilience. Misses
use distinct keys and clear storage before every round. The current [adapter factory](../telemetry/adapters/Adapters.kt)
installs one reusable observer binding alongside the OTel context before timing starts.
The [legacy binding](../telemetry/bindings/native/TelemetryRuntime.kt) supplies telemetry at cache construction.
Combined measurements from older runs that also included diagnostic recording are a different workload.

For a quick combined check on just the working tree, run

```sh
./gradlew :kacheable-lettuce:telemetryAcceptance --init-script benchmarks/performance.init.gradle \
  -PtelemetryWorkload=benchmarks/telemetry -PtelemetryScenarios=combined-hit,combined-miss
```

By default the comparator runs each of the ten scenarios in a fresh Java process with
a fixed 512 MiB heap and coroutine debugging off. This isolates JVM profiling from Redis,
the test runner and other adapters. For an additional stress comparison use
`--profile telemetry --mixed-telemetry` to run all scenarios in the same JVM per revision.
Treat this as a separate diagnostic because adapter order can affect compilation decisions.

Each round uses 15,000 calls, except the disabled hot-hit control which uses 100,000.
Warmup lasts 36 to 90 rounds. Every nine rounds the worker checks the previous two
nine-round windows. Their elapsed medians must differ by at most 10% of the latest median,
and the latest window's median absolute deviation must be at most 10% of that median.
Each worker then measures 15 new rounds once, checking the same limits against the last
warmup window. An exhausted warmup or unstable measurement produces `stable=false`.
The comparator reports `UNSTABLE` and leaves that scenario unscored. It never retries a
slow sample to get a passing result.

Recording cases start a fresh SDK span per round outside the timing interval with enough
event capacity for every operation. The worker verifies loader counts, operation totals,
recorded events and thread identity. It excludes network export, scrape time and request
scope setup. Logs include elapsed samples and medians, warmup count, and median calling-thread
CPU nanoseconds and allocated bytes per operation where supported. CPU and allocation figures
are diagnostic. The existing 15% elapsed-time tolerance applies to stable measurements.

Run `python3 -B benchmarks/test_compare_deadlines.py` to check the parser, gate and runner
options without Java or Docker.

For a baseline with both adapter modules, the default comparison includes telemetry.
The candidate supplies the factory for legacy modules, including revisions such as
`66411e9` that predate the benchmark sources. For a
release such as alpha05 that predates the adapters, the default command prints a notice and
runs the stored workloads. To measure an older application's adapters, point the comparator at
a trusted local directory of Kotlin sources containing those implementations and a small factory.
In package `kacheable`, supply `metrics(registry: MeterRegistry)`, `tracing()` and
`combined(memory: CacheTelemetry, metrics: CacheTelemetry, traces: CacheTelemetry)`, each
returning the legacy `CacheTelemetry` type. The legacy binding passes `NoopCacheTelemetry`
for the first argument. Omit that delegate when composing metrics and tracing.
Only the baseline compiles these sources. The candidate uses its own modules.

```sh
python3 benchmarks/compare-deadlines.py --baseline 0.3.0-alpha05 \
  --baseline-telemetry-source /path/to/reference-adapters
```

Add `--profile telemetry` to run just these ten cases without Redis. This profile fails if an
older baseline lacks a reference adapter. The Gradle init script adds the instrumentation
dependencies to benchmark tests only. Use the default full suite separately to verify detached
loaders, failures, timed-out loads, overlapping stages and bounded metric labels.
