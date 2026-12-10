# Suspending build deadlines and migration

Suspending cache misses and refreshes now have finite default budgets, including builds without
single-flight or admission limits. Configure shorter or longer budgets for the workloads that run
under each cache family.

```kotlin
defaultResilience = CacheResilienceConfig(
    executionTimeout = 1.minutes,
    coordinationTimeout = 30.seconds,
    cleanupTimeout = 5.seconds,
)
```

Each new field resolves independently: per-cache value, global value, library default. Null means
inherit. `Duration.INFINITE` explicitly disables execution or coordination deadlines. Cleanup must
be positive and finite. Existing fields such as `singleFlight`, `loadTimeout`, and stale policies
retain whole-object selection: a per-cache resilience object replaces the global values for those
old fields.

## Upgrading from alpha04

- Update core and Lettuce together and rebuild all consumers and adapters against the same version.
  The new fields change JVM constructor and `copy` signatures for `CacheResilienceConfig` and
  `CacheSeriesSnapshot`. Kotlin call sites using the existing arguments can retain them.
- Wire the three new duration fields into application configuration if the application binds cache
  policies itself. Keep any per-cache configuration object when it supplies one of the new budgets.
  A binder based on `java.time.Duration` needs a separate mapping to Kotlin's `Duration.INFINITE`
  if it exposes unlimited execution or coordination.
- Review any legacy `loadTimeout` alongside the new defaults. Clear it if you want independent
  coordination, execution and cleanup budgets.
- Rebuild custom implementations of the suspending `Kacheable` interface. Wrappers can delegate
  the new `invoke(LoadOnlyEntryRef, block)` overload to a supporting runtime. The interface's default
  implementation throws `UnsupportedOperationException` for load-only calls.
- Update exhaustive storage-kind mappings for `CacheStorageKind.LoadOnly` and handle
  `CacheDiagnosticStage.ResilienceFailure` where diagnostic event detail is consumed.

## Clock boundaries

| Policy | Starts/counts | Excludes |
| --- | --- | --- |
| `coordinationTimeout` | Cumulative local admission, local/Redis single-flight waiting, cache rechecks before ownership, lease acquisition and partition mutex acquisition | User building, publication, terminal cleanup |
| `executionTimeout` | Owned reads and building after admission/ownership; covers the callback, decoding/encoding, result predicates and publication | Queueing, joining another owner, Redis lease cleanup |
| `cleanupTimeout` | Cumulative token-aware lease-release attempts after owned work, partition access and local admission end | Building and admission |
| `queueTimeout` | Each admission queue wait, as before | Other coordination and owned execution |

The coordination allowance is not reset on each poll or on acquiring a permit. The execution
allowance is cumulative across owned reads and building within an attempt. Partition mutex waiting
uses the coordination budget. Cleanup has one remaining allowance for all leases, including
repeated partial ownership attempts. The first deadline reached determines the outcome.
`queueTimeout` rejects the load and an exhausted coordination budget times it out.
`maxQueuedLoads` still bounds queue size when configured. Waiting callers release local permits
before sleeping between unsuccessful Redis ownership attempts.

Catch `com.github.dave08.kacheable.CacheLoadTimeoutException` when a coordination or execution
budget expires and the caller receives the failure. Queue rejection uses `CacheLoadRejectedException`.
Caller cancellation and the legacy coroutine timer retain their cancellation exceptions.

Hot reads, explicitly enabled stale recovery reads, on-demand snapshot restoration, startup snapshot
restoration, snapshot flush, invalidation and other maintenance use their own lifecycles and
store/client command settings. Guarded partition generation or revision conflicts can start a
fresh coordinator attempt with new budgets under the configured retry policy. Timeout recovery
reads require `staleOnTimeout`. Ordinary selected refreshes can still recheck for a competing
publication after a non-timeout failure.

## Legacy loadTimeout

`loadTimeout` remains an additional timeout; explicitly unlimited execution does not disable it.
Its historic scope differs by path: None and admitted Local include admission and building;
unadmitted Local times its leader, while a joiner uses its coordination allowance. The custom
distributed compatibility SPI receives a wait timeout and separately invokes a timed owned load.
The core-controlled Redis lease path includes waiting, building and terminal cleanup under the
legacy timer.

**Migration change:** admission-aware Redis stores, including Lettuce, now always use that
core-controlled path, even without a local limiter. Previously the unadmitted scalar path used
separate distributed-wait and owned-load legacy timers. If independent phases are desired, clear
`loadTimeout` and configure the three new budgets. Keeping it can still shorten execution after a
long queue wait. Terminal cleanup may finish after this legacy timeout because it deliberately
runs in a bounded non-cancellable section. The legacy timer can therefore override a successful
build or an earlier failure while cleanup is in progress. This historical outer-cap behavior is
retained; clear the legacy timer to use only the independent phase budgets.

## Ownership and recovery

On completion or cooperative cancellation, Kacheable waits for owned work and its structured
children to end. It leaves the guarded partition critical section, returns local capacity, then
attempts Redis lease deletion with the remaining cleanup allowance. It never starts detached
cleanup jobs. Lease-release exceptions and the cleanup budget's own timeout are recorded separately
and do not replace a successful build or its original failure; the additional legacy timer remains
an outer cap as described above. A release exception stops the current release sequence; an
exception or cleanup timeout leaves any unvisited leases to expire.

An uncleared lease delays a rebuild of the same entry until expiry (or the caller's coordination
deadline); it does not retain local capacity for other entries. Already published values can be
read normally. Release remains token-aware: delayed deletion cannot remove a replacement owner's
lease. Ambiguous acquisition responses also rely on lease TTL because the client may never receive
the ownership token.

Leases remain finite and are clamped to at least one millisecond for Redis PX compatibility. The TTL
is the sum of execution, finite coordination and cleanup, capped by any finite legacy `loadTimeout`.
When the result remains infinite, including with unlimited execution and no finite legacy timeout,
the TTL is 30 seconds. Leases are not renewed, and ordinary publication is not fenced by the lease
token. This does not promise exactly-once or permanently exclusive distributed execution.
Guarded generation/revision checks and atomic publication ordering are preserved.

Kacheable checks cancellation after user loaders and immediately before publication. A loader
that catches cancellation and returns cannot cause Kacheable to start publishing that result.
Commands already sent to Redis cannot be recalled; cancellation is not transaction rollback.
Coroutine deadlines cannot forcibly stop blocking code, infinite CPU loops, detached application
jobs, or cleanup that suppresses cancellation indefinitely. Admission stays owned until structured
execution actually terminates. Standard Lettuce command expiry remains independent of coroutine
cancellation.

Custom stores implementing only `DistributedSingleFlightStore` keep their compatibility SPI.
They must honor the supplied wait timeout and bound their own cleanup. Kacheable accounts for
their pre-loader waiting before local admission, but cannot split or replace cleanup hidden inside
that method. Implement `AdmissionAwareDistributedSingleFlightStore` to let the core control all
lease acquisition and cleanup boundaries.

## Background and recursive loading

Explicit background misses/refreshes retain their configured background scope. They resolve their
own budgets when building starts and survive departure of the initiating client. Their execution
budget still starts after waiting. A foreground Local single-flight leader owns the load in its
caller coroutine. Other callers await it within their own coordination budgets.

Suspending misses cannot acquire an admission boundary already held by that loader or its
coroutine descendants. `RecursiveCacheLoadException` identifies the boundary. This is deliberately
rejected even with spare capacity, rather than allowing nesting that can deadlock under pressure.
Hits bypass admission, distinct Kacheable instances remain independent, and markers expire when
their permit releases. Normal stale/failure fallback policies may handle this exception.
Different-group cycles and same-key self-joins without an admission boundary are not diagnosed by
this guard; finite coordination still bounds cancellable waits. Give composite loaders separate
family admission from their resource-consuming leaf loaders; permits are never reused by children.

Blocking APIs retain their existing execution and queue behavior, including blocking bridges used
by selected and guarded entries. The new suspending budgets and coroutine recursion guard do not
apply to them. No worker pool or interruption mechanism is introduced.

## Telemetry

Existing loader Timeout/Cancelled/Failure results and wait gauges remain. The additive
`CacheResilienceObservation.resilienceFailure(stage, result)` event uses only bounded stages
Execution/Coordination/Cleanup and Timeout/Failure results. This optional interface leaves the
original `CacheObservation` contract unchanged. In-memory snapshots expose `resilienceFailures`;
custom adapters opt into the new interface to export it. Redis compatibility wait events retain
their original Joiner role even when the caller later executes the loader. See
[cache telemetry and tracing](telemetry-and-tracing.md) for adapter details.
