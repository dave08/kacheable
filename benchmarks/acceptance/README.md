# Cache performance acceptance

From the repository root, run the same workload against a release and the current working tree.

```sh
python3 benchmarks/compare-deadlines.py --baseline 0.3.0-alpha05
```

Use the project's Gradle JDK and a local Docker engine for the disposable Redis fixture. Use `--profile memory` to run without Docker, or `--profile redis` for the Redis workload alone. Keep the machine otherwise idle. The runner extracts the baseline in a temporary directory, uses the candidate's benchmark sources for both builds and prints the directory containing the raw Gradle logs. Benchmark sources are outside the regular test source sets. The comparison excludes the branch-specific Redis test session so both forks use the same session configuration.

The default runs four separate Gradle test JVMs in release, candidate, candidate, release order. Each scenario warms up and reports the median of several rounds. The memory suite covers stored hits, scalar and eight-entry batch misses, a guarded batch with telemetry and a legacy timeout, same-key joiners, queued distinct keys, and a loader that suspends for one millisecond. Redis runs check string and hash hits plus stored misses with distributed single-flight, with and without a concurrency group. The suite checks loader counts and counts both Lettuce commands and operations Redis executes inside scripts. It samples commands separately from timings.

The proposed default tolerance is 15% per scenario. A latency increase beyond that tolerance in every pair, or an increase in either Redis command count in any pair, fails the comparison (exit 1). Mixed latency results require another run (exit 2). A clean comparison exits 0. Build errors and incomplete measurements also exit nonzero. Set `--max-slowdown` to an agreed latency budget. Use `--pairs 1` only for a quick smoke comparison.

A timing ratio measures elapsed time per completed public call under this workload. For batch calls that includes all eight entries. Contention cases measure time per completed caller across a wave. Production tail latency, process-wide allocations and multi-replica throughput require separate measurements.

For CPU and allocation diagnosis, record a separate test JVM with Java Flight Recorder.
Use a fresh output path. The acceptance comparison uses ordinary unprofiled forks.

```sh
./gradlew :kacheable-lettuce:test --rerun --tests '*DeadlineMemoryPerformanceSpec*' \
  --init-script benchmarks/performance.init.gradle -PperformanceSourceDir=benchmarks/acceptance \
  -PperformanceRecording=/tmp/kacheable-memory.jfr
```

Open the recording in JDK Mission Control to inspect execution and allocation samples.
The guarded-batch scenario also exercises Kacheable's existing in-memory telemetry for
applications that enable it. Redis command counts are collected outside the latency rounds. The comparator keeps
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

`--profile telemetry` measures hits with instrumentation disabled, a Prometheus registry,
OpenTelemetry without a recording span, OpenTelemetry with a recording SDK span, and all three
destinations (in-memory, Micrometer and OpenTelemetry). The combined case also measures misses.
The same cache key definition, SDKs and workload run on both revisions. Each JVM warms up
for five rounds and records seven. Instrumented cases use 15,000 calls per round. The much
shorter disabled control uses 100,000 calls per round to match the stored hot-hit suite. Each round creates a
fresh recording span outside the timing interval with enough event capacity for every operation.
The runner verifies loader counts, operation totals and recorded span events. It excludes network
export, scrape time and request scope setup. The per-fork logs include median current-thread
allocation bytes per call on supported JVMs. Only latency and Redis command counts gate acceptance.

For a baseline with both adapter modules, the default comparison includes telemetry. For a
release such as alpha05 that predates the adapters, the default command prints a notice and
runs the stored workloads. To measure an older application's adapters, point the comparator at
a trusted local directory of Kotlin sources containing those implementations and a small factory.
The factory must supply the three functions in [Adapters.kt](../telemetry/adapters/Adapters.kt)
using the old implementations. Only the baseline compiles these sources. The candidate always
uses the modules in its own checkout. No application checkout is needed for future module-to-module
comparisons.

```sh
python3 benchmarks/compare-deadlines.py --baseline 0.3.0-alpha05 \
  --baseline-telemetry-source /path/to/reference-adapters
```

Add `--profile telemetry` to run just these six cases without Redis. This profile fails if an
older baseline lacks a reference adapter. The Gradle init script adds the instrumentation
dependencies to benchmark tests only. Use the default full suite separately to verify detached
loaders, failures, timed-out loads, overlapping stages and bounded metric labels.
