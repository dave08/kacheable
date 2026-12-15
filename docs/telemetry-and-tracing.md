# Cache telemetry and tracing

Kacheable exposes backend-neutral `CacheTelemetry` callbacks. An application adapter decides
whether to turn them into metrics, trace events, or spans. The library does not create an
OpenTelemetry SDK or export traces to Tempo.

## Optional adapters

The adapters and `CacheTelemetry.combine` are unreleased. For a source build, depend on
`project(":kacheable-micrometer")`, `project(":kacheable-opentelemetry")` or both.
Each module exposes the core API and its instrumentation API. The application supplies
the registry, tracing SDK, context propagation and exporters. Core requires none of them.

```kotlin
import com.github.dave08.kacheable.CacheTelemetry
import com.github.dave08.kacheable.InMemoryCacheTelemetry
import com.github.dave08.kacheable.Kacheable
import com.github.dave08.kacheable.micrometer.MicrometerCacheTelemetry
import com.github.dave08.kacheable.opentelemetry.OpenTelemetryCacheTelemetry

val telemetry = CacheTelemetry.combine(
    if (diagnosticsEnabled) InMemoryCacheTelemetry() else null,
    MicrometerCacheTelemetry(registry),
    OpenTelemetryCacheTelemetry(),
)
val cache = Kacheable(store, telemetry = telemetry)
```

Composition ignores nulls and `NoopCacheTelemetry`. Zero destinations return the no-op singleton,
one returns that same destination. With several destinations, each callback runs in order.
Failures in a destination are isolated, including during startup, maintenance and completion.
The first available operation ID and correlation ID are selected independently. Callbacks run
on the caller's thread, so keep them quick. Use one adapter instance per registry.

### Micrometer

Use a fixed set of cache names and concurrency groups. Meters are retained by label set for
the life of the adapter. Cache arguments, payloads and correlation IDs never become labels.
Operation metrics use `cache`, `storage` and `concurrency_group` plus the applicable stage labels.
Maintenance uses `cache`, `storage`, `operation` and `result`.

| Micrometer names under `kacheable.cache.` | Measurement |
| --- | --- |
| `operations`, `operation` | Caller outcome counter and duration |
| `loads`, `load`, `load.waits`, `load.wait` | Loader and wait counts and durations |
| `storage.reads`, `storage.read`, `storage.writes`, `storage.write` | Store counts and durations |
| `loads.active`, `load.waits.active` | Currently active stages |
| `load.observation.age`, `load.wait.observation.age` | Busy observation duration, an upper bound for overlapping stages |
| `partition.conflicts` | Conflicts by attempt and retry decision |
| `resilience.failures` | Failures by stage and result, including cleanup after success |
| `maintenance`, `maintenance.operation`, `maintenance.affected.entries` | Count, duration and affected entries |

Micrometer adds backend-specific units and suffixes. For example, Prometheus exposes
`kacheable_cache_operations_total` and `kacheable_cache_operation_seconds_count`.
Operation and load timers default to 1, 3, 5 and 10 second SLO buckets. Pass
`latencySlo = listOf(java.time.Duration.ofMillis(100))` for a custom boundary or
`latencySlo = emptyList()` to omit explicit buckets. Registry filters still apply.

### OpenTelemetry

The adapter emits `cache.operation`, `cache.wait`, `cache.load`, `cache.partition.conflict`
and `cache.resilience.failure` events only on the originating recording span. It skips
background loader completion and ignores unrelated or ended spans. No span is created
for an untraced call. Durations are in `cache.duration_ns`.

For high-volume reads, pass a `ContextKey` for an application-owned `CacheHitSummary`
to the adapter. Propagate that value with the span and flush it at the end of the scope.
A hit event is omitted only if the same summary is still active and `recordHit` returns
true. Other outcomes retain individual events.

## What the hooks explain

| Hook | Diagnostic question |
| --- | --- |
| `begin` / `complete` | Which cache operation ran, how long did it take, and did it hit, load, fail, or cancel? |
| `storageRead` | Was time spent on the initial read, a coordination recheck, sibling values, or key metadata? |
| `loadWaitStarted` / `loadWait` | Was the caller waiting for admission, local/Redis single-flight, or partition coordination? |
| `loaderStarted` / `loaderCompleted` | How long did application loading take, and did it succeed, fail, or time out? |
| `storageWrite` | Was a result stored, skipped (including a competing winner), or did publication fail? |
| `partitionConflict` | Which load attempt lost its generation/revision and will another attempt run? |
| `resilienceFailure` | Did an execution, coordination or cleanup budget expire, or did lease release fail? |
| `maintenance` | What happened during invalidation or snapshot work? |

Partition reads distinguish `Conflict` from `Absent` and `Failed`. A conflict callback reports
the one-based attempt number and `willRetry`; it does not expose key values or payloads.
The final operation result reports failure when the retry limit is exhausted.

Use `InMemoryCacheTelemetry` for bounded local diagnostics. Its events and counters include
partition waits, sibling reads, conflicts and `resilienceFailures` counts by stage and result.

## Connecting an application to Tempo

For applications that propagate OpenTelemetry context and export OTLP, choose an approach based on trace volume.

- Add cache events to the active request span. This keeps high-volume cache hits inexpensive;
  aggregate hits when recording an event per entry would overwhelm the trace.
- Create an operation span and attach stage timings as events. The adapter owns sampling,
  span lifecycle, and parent selection.

`CacheOperation` supplies the cache family, storage kind, concurrency group, parent cache
operation ID, and optional correlation ID. A cache operation ID or correlation string is not
an OpenTelemetry `SpanContext`. The application must propagate its actual tracing context
across coroutine and thread boundaries.

Kacheable preserves its own operation-parent relationship across nested suspending and blocking
calls. It does not install an adapter-created OpenTelemetry span as the current span while the
loader runs. Consequently, downstream database/Redis spans do not automatically become children
of such a cache span. They can remain children of the application's request span. Full cache-span
parenting would require a separate scoped tracing integration.

Background work may finish after a request span ends. An adapter should deliberately create or
link a background span, or skip that event; do not attach it to whichever unrelated span happens
to be current later.

## Adapting to this release

Existing adapters continue receiving the callbacks they implement. To expose the new behavior:

1. Handle `PartitionContext` and `PartitionMetadata` read attempts, `Conflict` and `Failed` read
   results, and the `PartitionCoordination` wait reason.
2. Override `partitionConflict(attempt, willRetry)` and forward it through any composite/fan-out
   adapter. Its default implementation does nothing, so an old composite silently drops it.
3. Record storage read/write stages if you need to distinguish cache I/O from repository time.
4. To receive resilience events, return a `CacheResilienceObservation` from `CacheTelemetry.begin`
   and forward `resilienceFailure(stage, result)` through any composite adapter. The stages are
   `Execution`, `Coordination` and `Cleanup`. Each can report `Timeout`. Lease-release errors
   can report `Cleanup` with `Failure`. The caller can still receive a successful load when cleanup fails.
5. Handle `CacheStorageKind.LoadOnly` when mapping operation storage kinds, including in exhaustive
   `when` expressions. Load-only calls can emit loader and wait events without emitting storage I/O.
6. Keep background behavior and nested operation linkage explicit in integration tests.

Use bounded metric dimensions such as cache family, storage, result, stage, and wait reason.
Do not use cache arguments, payloads, trace IDs, or operation IDs as metric labels. Telemetry
callbacks must be thread-safe, fast, and non-blocking. Kacheable isolates callback failures from
cache behavior, but an adapter can still add latency by doing synchronous work.

## Verification boundary

Library tests verify callback delivery, classifications, conflict attempts, partition waits,
and parent relationships. They do not prove a service exports those events, that its sampling
keeps the trace, or that Tempo ingests it. Validate those separately in the consuming service:
exercise a hit, miss, contended partition, and conflict; then inspect the exported trace and
compare event timing with the library's local counters.
