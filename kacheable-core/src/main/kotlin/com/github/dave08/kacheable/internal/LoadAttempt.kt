package com.github.dave08.kacheable.internal

import com.github.dave08.kacheable.CacheResilienceConfig
import com.github.dave08.kacheable.CacheResilienceResult
import com.github.dave08.kacheable.CacheResilienceStage
import com.github.dave08.kacheable.Observer
import com.github.dave08.kacheable.store.DistributedLoadLease
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/** Budgets belong to one build attempt, never to a client that triggered detached background work. */
internal class LoadAttempt(
    private val resilience: CacheResilienceConfig,
    private val observation: Observer,
) {
    var remainingWait: Duration = checkNotNull(resilience.coordinationTimeout)
        private set
    private var remainingExecution: Duration = checkNotNull(resilience.executionTimeout)
    private var cleanupRemaining = checkNotNull(resilience.cleanupTimeout)

    val lockLease: Duration get() {
        val coordinationTimeout = checkNotNull(resilience.coordinationTimeout)
        val finiteCoordination = coordinationTimeout.takeIf { it.isFinite() } ?: Duration.ZERO
        val independentBudgets = checkNotNull(resilience.executionTimeout) + finiteCoordination + checkNotNull(resilience.cleanupTimeout)
        // The legacy cap can end an attempt before Redis returns its token. Do not leave a longer
        // lease behind on that path, even when the independent execution budget is unlimited.
        val capped = minOf(independentBudgets, resilience.loadTimeout ?: Duration.INFINITE)
        return (capped.takeIf { it.isFinite() } ?: 30.seconds).coerceAtLeast(1.milliseconds)
    }

    suspend fun <R> wait(block: suspend () -> R): R {
        if (remainingWait.isInfinite()) return activeCall(block)
        val started = TimeSource.Monotonic.markNow()
        try {
            return timed(remainingWait, CacheResilienceStage.Coordination, block)
        } finally {
            remainingWait -= started.elapsedNow()
        }
    }

    /** Immediate admission never suspends. Charge its time and retain the handoff cancellation check. */
    suspend fun <R : Any> tryWait(block: () -> R?): R? {
        val context = currentCoroutineContext()
        context.ensureActive()
        if (remainingWait.isInfinite()) return block().also { context.ensureActive() }
        if (remainingWait <= Duration.ZERO) expired(CacheResilienceStage.Coordination)
        val started = TimeSource.Monotonic.markNow()
        val result = try { block() } finally { remainingWait -= started.elapsedNow() }
        context.ensureActive()
        if (remainingWait <= Duration.ZERO) expired(CacheResilienceStage.Coordination)
        return result
    }

    /** A single owned slice has no subsequent work to charge its elapsed time against. */
    suspend fun <R> executeOnce(block: suspend () -> R): R =
        if (remainingExecution.isInfinite()) activeCall(block)
        else timed(remainingExecution, CacheResilienceStage.Execution, block)

    suspend fun <R> execute(block: suspend () -> R): R {
        if (remainingExecution.isInfinite()) return activeCall(block)
        val started = TimeSource.Monotonic.markNow()
        try {
            return timed(remainingExecution, CacheResilienceStage.Execution, block)
        } finally {
            remainingExecution -= started.elapsedNow()
        }
    }

    private suspend inline fun <R> activeCall(block: suspend () -> R): R {
        currentCoroutineContext().ensureActive()
        return block()
    }

    /** Compatibility stores own their polling loop; charge it before their loader callback. */
    suspend fun accountDistributedWait(elapsed: Duration) {
        currentCoroutineContext().ensureActive()
        if (remainingWait.isFinite()) {
            remainingWait -= elapsed
            if (remainingWait <= Duration.ZERO) expired(CacheResilienceStage.Coordination)
        }
    }

    /** Called only after owned execution, partition access and local admission have ended. */
    suspend fun cleanup(leases: Collection<DistributedLoadLease>) {
        if (leases.isEmpty()) return
        withContext(NonCancellable) {
            val started = TimeSource.Monotonic.markNow()
            try {
                withTimeout(cleanupRemaining) {
                    for (lease in leases) lease.release()
                }
            } catch (_: TimeoutCancellationException) {
                observation.event(resilienceFailure(CacheResilienceStage.Cleanup, CacheResilienceResult.Timeout))
            } catch (_: Exception) {
                observation.event(resilienceFailure(CacheResilienceStage.Cleanup, CacheResilienceResult.Failure))
            } finally {
                cleanupRemaining = (cleanupRemaining - started.elapsedNow()).coerceAtLeast(Duration.ZERO)
            }
        }
    }

    private suspend inline fun <R> timed(
        remaining: Duration,
        stage: CacheResilienceStage,
        crossinline block: suspend () -> R,
    ): R {
        currentCoroutineContext().ensureActive()
        if (remaining <= Duration.ZERO) expired(stage)
        // withTimeoutOrNull distinguishes our timer from a timeout thrown by the loader.
        // Preserve legitimate null results without allocating a wrapper on every success.
        val result = withTimeoutOrNull(remaining) { block() ?: NullResult }
        if (result == null) {
            currentCoroutineContext().ensureActive()
            expired(stage)
        }
        @Suppress("UNCHECKED_CAST")
        return (if (result === NullResult) null else result) as R
    }

    private fun expired(stage: CacheResilienceStage): Nothing {
        observation.event(resilienceFailure(stage, CacheResilienceResult.Timeout))
        throw CacheLoadTimeoutException("Cache ${stage.name.lowercase()} budget exhausted.")
    }

    private object NullResult
}
