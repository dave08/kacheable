# Cache telemetry and tracing

Create the cache with `Kacheable(store)`. Observation is off until a binding is
installed. A framework's HTTP span alone does not turn it on.

## Optional adapters

| Goal | Dependency | Binding |
| --- | --- | --- |
| Metrics | `:kacheable-micrometer` | `metrics.binding` |
| Events on an existing span | `:kacheable-opentelemetry` | `OpenTelemetryCacheTelemetry().binding` |
| Cache child spans | `:kacheable-opentelemetry` | `OpenTelemetryCacheTelemetry(tracer).binding` |
| Both | Both adapters | `OpenTelemetryCacheTelemetry(decorate = metrics::wrap).binding` |

Each adapter depends on core and its own SDK APIs. Neither requires the other at
runtime. Construct the adapters once. The decorator wraps the root observer once
and wraps each tracing scope as it opens so that both record the same invocation.
There is no registry of observers. Adding two bindings to a coroutine context
would replace the first because they have the same key.

## Binding a request

```kotlin
import com.github.dave08.kacheable.invoke
import com.github.dave08.kacheable.micrometer.MicrometerCacheTelemetry
import com.github.dave08.kacheable.opentelemetry.OpenTelemetryCacheTelemetry
import io.opentelemetry.context.Context
import io.opentelemetry.extension.kotlin.asContextElement
import kotlinx.coroutines.withContext

// Application setup
val metrics = MicrometerCacheTelemetry(registry)
val telemetry = OpenTelemetryCacheTelemetry(decorate = metrics::wrap)

// In a suspending request handler after HTTP tracing has installed the server span
withContext(Context.current().asContextElement() + telemetry.binding) {
    cache(albumKey(id)) { albums.load(id) }
}
```

If the framework already propagates the correct OpenTelemetry context on each
resumption, add only `telemetry.binding`. Resolve the parent inside the request.
The application owns the HTTP span and its lifetime. A non-HTTP job can use the
same binding. Metrics continue when there is no valid parent or sampling is off.

### Calling instrumented Java libraries

For coroutine calls, `asContextElement()` installs the Java context on resumption
and restores it after suspension. Passing a tracer makes the cache operation
current for its full duration, including a warm decode. A nested cache operation
or instrumented Java call then sees that operation as its parent. In event mode,
Java calls keep the current application span.

For a synchronous entry point, use the blocking binding on the calling thread.

```kotlin
import com.github.dave08.kacheable.blocking.invoke

telemetry.blocking {
    blockingCache(albumKey(id)) { albums.loadBlocking(id) }
}
```

For metrics alone, use `withBlockingObservation(metrics.binding) { … }`. A
coroutine binding alone does not install this thread-local binding. Wrap calls
to the blocking API explicitly when mixing both APIs. The cache bridges its own
blocking-to-suspending calls using the binding's telemetry context.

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
| `load.observation.age`, `load.wait.observation.age` | Age of the oldest active load or wait |
| `partition.conflicts` | Conflicts by attempt and retry decision |
| `resilience.failures` | Failures by stage and result, including cleanup after success |
| `maintenance`, `maintenance.operation` | Count and duration by maintenance outcome |

Micrometer adds backend-specific units and suffixes. For example, Prometheus exposes
`kacheable_cache_operations_total` and `kacheable_cache_operation_seconds_count`.
Operation and load timers default to 1, 3, 5 and 10 second SLO buckets. Pass
`latencySlo = listOf(java.time.Duration.ofMillis(100))` for a custom boundary or
`latencySlo = emptyList()` to omit explicit buckets. Registry filters still apply.

### OpenTelemetry

In event mode the adapter borrows the active recording span. It emits
`cache.operation`, `cache.load`, `cache.wait`, `cache.partition.conflict` and
`cache.resilience.failure` only while the owning span is current and recording.
For high hit rates, pass a `ContextKey<CacheHitSummary>` as `hitSummaryKey`
and install a thread-safe summary in the request's OpenTelemetry context.
Returning `true` from `recordHit` consumes that hit event. The application
flushes its summary. Metrics still count every hit.

With a tracer and a valid parent, operations create `cache.operation` child
spans. Loads and waits remain events on their owner. The adapter ends only its
own spans. The built-in backends export bounded cache metadata and outcomes.
They omit entry keys, arguments, payloads and exception details.

### Detached work

Core schedules refreshes and background misses on the configured worker scope.
A `CacheStep.Background` scope starts when the worker enters its body. Queue
delay and cancellation before entry produce no worker span. The foreground
fallback still counts as one operation. The background load records separately.

With child spans, the new `cache.background` span uses the initiating operation's
`SpanContext`, even if the caller already finished. The tracing adapter installs
a fresh context without request baggage and reinstalls the combined binding for
nested cache calls. Event mode omits detached traces. Both modes preserve
worker cancellation, dispatcher and metrics.

Startup restore and periodic snapshot flush run independently of requests.
To record them, install a binding on the application scope passed to the cache,
for example `backgroundScope = appScope + metrics.binding`. On-demand chunk
restores use the calling coroutine's binding.

## Reading cache events

A typical miss opens a `CacheOperationDescriptor` scope, reports
`CacheEvent.ReadCompleted`, runs a `CacheStep.Load`, reports
`CacheEvent.WriteCompleted` and records `CacheOutcome.Loaded`. A physical
read can still fail to decode. Only a usable returned value is a `CachedValue`.
An exception or cancellation overrides any previously recorded outcome.

Storage events carry monotonic elapsed nanoseconds. A write skipped before I/O
reports zero. A conditional write that loses a race reports the time spent in
the store. Micrometer times its own scopes with the registry clock. OpenTelemetry
uses SDK span timestamps and monotonic durations for events.

Redis lease waits sum the polling intervals. Stores that manage their own
single-flight loop report elapsed time until handoff or return. The active
wait ends when the caller acquires ownership, before its loader runs.

Snapshots report a `CacheMaintenanceResult` within the maintenance span. A
successful restore from either slot counts as success. A missing snapshot is
skipped. An unrecovered read error or missing chunk listed in a manifest
counts as a failure. Cancellation stops recovery immediately.

## Implementing the observer SPI

Install an `ObservationBinding(observer)` in a coroutine or use
`withBlockingObservation(binding)` on a thread. Only install trusted observers.

- `span` and `blockingSpan` invoke the body once with the child observer
  unless cancellation prevents entry.
  Preserve the result, failure, cancellation and dispatcher. Never retry a body
  after a recorder failure.
- `event` receives typed cache facts synchronously. Keep it fast and isolate
  failures in the recorder. Avoid retaining successful cache values.
- A scope that receives `CacheStep.Background` can outlive its initiating
  operation. Keep cancellation linked to the worker. A scoped child job is
  valid. Retain only the parent information needed to start the work.

## Migrating from 0.3.0-alpha05

Update every Kacheable module to `0.3.0-alpha06` and rebuild all consumers.
The JVM signatures of both `Kacheable` and `BlockingKacheable` factories changed.
See [installation](../README.md#installation) for the optional dependencies.

Remove `telemetry` and `correlationProvider` from cache construction and
install a binding around the relevant requests or jobs. Replace aggregate
snapshots with Micrometer queries and use the application's tracing context
for request correlation. Remove uses of `withCacheCorrelation`.

The production `InMemoryCacheTelemetry` recorder and its report, reset and
snapshot APIs are gone. Exported traces can be sampled and event limits can
truncate them. Applications relying on an unsampled local history or a
correlation-specific management endpoint must migrate those consumers before
upgrading. Core's test recorder is private to its tests.
