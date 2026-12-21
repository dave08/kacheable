package com.github.dave08.kacheable

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException

data class CacheOperationDescriptor(
    val cacheName: String,
    val storage: CacheStorageKind,
    val loadConcurrencyGroup: String? = null,
) : SpanDescriptor

enum class CacheStorageKind {
    String,
    HashMap,
    Set,
    LoadOnly,
}

enum class CacheReadAttempt {
    Hot,
    AfterSnapshot,
    SingleFlightRecheck,
    PartitionContext,
    PartitionMetadata,
}

enum class CacheReadResult {
    Present,
    Absent,
    Conflict,
    Failed,
}

enum class CacheWaitReason {
    ConcurrencyLimit,
    LocalSingleFlight,
    RedisSingleFlight,
    PartitionCoordination,
}

enum class CacheLoadRole {
    Leader,
    Joiner,
}

enum class CacheLoadTrigger {
    Miss,
    Refresh,
}

enum class CacheExecution {
    Foreground,
    Background,
}

enum class CacheLoadResult {
    Success,
    Timeout,
    Failure,
    Cancelled,
}

/** The bounded runtime stage where a resilience failure occurred. */
enum class CacheResilienceStage {
    Execution,
    Coordination,
    Cleanup,
}

enum class CacheResilienceResult {
    Timeout,
    Failure,
}

enum class CacheWriteResult {
    Stored,
    Skipped,
    Failed,
}

enum class CacheMaintenanceOperation {
    InvalidateEntry,
    InvalidatePart,
    InvalidateAll,
    SnapshotRestore,
    SnapshotFlush,
}

enum class CacheMaintenanceResult {
    Success,
    Skipped,
    Failed,
}

/**
 * Final caller-visible result of one cache invocation.
 *
 * [CachedValue] is recorded only after a present physical value has produced a usable returned
 * value. Decoding or another future transformation may therefore turn a physical read hit into
 * [Loaded] or [Failed] without changing the meaning of these outcomes.
 */
enum class CacheOutcome : Event {
    CachedValue,
    Loaded,
    Refreshed,
    BackgroundFallback,
    FailureFallback,
    Stale,
    Failed,
    Cancelled,
}

/** Cancellation or failure after a cache decision takes precedence over that decision. */
fun CacheOutcome?.completedWith(failure: Throwable?): CacheOutcome? = when (failure) {
    null -> this
    is CancellationException -> CacheOutcome.Cancelled
    else -> CacheOutcome.Failed
}

/** A successful batch call can still omit some of the requested entries. */
fun CacheStep.Load.result(failure: Throwable?, incomplete: Boolean): CacheLoadResult = when (failure) {
    is TimeoutCancellationException, is CacheLoadTimeoutException -> CacheLoadResult.Timeout
    is CancellationException -> CacheLoadResult.Cancelled
    null -> if (incomplete) CacheLoadResult.Failure else CacheLoadResult.Success
    else -> CacheLoadResult.Failure
}

sealed interface CacheEvent : Event {
    data class WaitStarted(
        val reason: CacheWaitReason,
        val role: CacheLoadRole,
    ) : CacheEvent

    data class ReadCompleted(
        val attempt: CacheReadAttempt,
        val result: CacheReadResult,
        val durationNanos: Long,
    ) : CacheEvent

    data class WaitCompleted(
        val reason: CacheWaitReason,
        val role: CacheLoadRole,
        val durationNanos: Long,
    ) : CacheEvent

    data class PartitionConflict(val attempt: Int, val willRetry: Boolean) : CacheEvent

    data class ResilienceFailure(
        val stage: CacheResilienceStage,
        val result: CacheResilienceResult,
    ) : CacheEvent

    data class WriteCompleted(
        val result: CacheWriteResult,
        val durationNanos: Long,
    ) : CacheEvent

    data class Maintenance(
        val cacheName: String,
        val storage: CacheStorageKind,
        val operation: CacheMaintenanceOperation,
        val result: CacheMaintenanceResult,
        val durationNanos: Long,
        val affectedEntries: Long? = null,
    ) : CacheEvent
}

internal fun CacheStorage.toTelemetryKind(): CacheStorageKind = when (this) {
    CacheStorage.String -> CacheStorageKind.String
    CacheStorage.HashMap -> CacheStorageKind.HashMap
    CacheStorage.Set -> CacheStorageKind.Set
}
