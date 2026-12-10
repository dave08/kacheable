# Stored-cache performance acceptance

From the repository root, run the same workload against a release and the current working tree.

```sh
python3 benchmarks/compare-deadlines.py --baseline 0.3.0-alpha04
```

Use the project's Gradle JDK and a local Docker engine for the disposable Redis fixture. Use `--profile memory` to run without Docker, or `--profile redis` for the Redis workload alone. Keep the machine otherwise idle. The runner extracts the baseline in a temporary directory, uses the candidate's benchmark sources for both builds and prints the directory containing the raw Gradle logs. Benchmark sources are outside the regular test source sets. The comparison excludes the branch-specific Redis test session so both forks use the same session configuration.

The default runs four separate Gradle test JVMs in release, candidate, candidate, release order. Each scenario warms up and reports the median of several rounds. The memory suite covers stored hits, scalar and eight-entry batch misses, a guarded batch with telemetry and a legacy timeout, same-key joiners, queued distinct keys, and a loader that suspends for one millisecond. Redis runs check string and hash hits plus stored misses with distributed single-flight, with and without a concurrency group. The suite checks loader counts and counts both Lettuce commands and operations Redis executes inside scripts. It samples commands separately from timings.

The proposed default tolerance is 15% per scenario. A latency increase beyond that tolerance in every pair, or an increase in either Redis command count in any pair, fails the comparison (exit 1). Mixed latency results require another run (exit 2). A clean comparison exits 0. Build errors and incomplete measurements also exit nonzero. Set `--max-slowdown` to an agreed latency budget. Use `--pairs 1` only for a quick smoke comparison.

A timing ratio measures elapsed time per completed public call under this workload. For batch calls that includes all eight entries. Contention cases measure time per completed caller across a wave. Production tail latency, allocation rates and multi-replica throughput require separate measurements.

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
python3 benchmarks/compare-deadlines.py --baseline 0.3.0-alpha04 --redis-server /path/to/redis-server
```
