package com.github.dave08

import com.github.dave08.kacheable.CacheEvent
import com.github.dave08.kacheable.CacheLoadRole
import com.github.dave08.kacheable.CacheResilienceConfig
import com.github.dave08.kacheable.CacheWaitReason
import com.github.dave08.kacheable.Kacheable
import com.github.dave08.kacheable.SingleFlightMode
import com.github.dave08.kacheable.cache
import com.github.dave08.kacheable.store.AdmissionAwareDistributedSingleFlightStore
import com.github.dave08.kacheable.store.DistributedLoadLease
import com.github.dave08.kacheable.store.DistributedSingleFlightStore
import com.github.dave08.kacheable.store.InMemoryKacheableStore
import com.github.dave08.kacheable.store.KacheableStore
import de.infix.testBalloon.framework.core.testSuite
import kotlinx.coroutines.CancellationException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration

val RedisFallbackWaitTelemetrySpec by testSuite {
    val resilience = CacheResilienceConfig(singleFlight = SingleFlightMode.Redis)
    for (leased in listOf(false, true)) {
        val path = if (leased) "lease promotion" else "callback handoff"
        test("Redis $path ends the wait before loading and only once") {
            val telemetry = CacheRecorder()
            val store = if (leased) PollingStore() else CallbackDistributedStore()
            val cache = Kacheable(store, defaultResilience = resilience)

            val value = withTestSpan(telemetry) {
                cache.cache("redis-wait", 1) {
                    telemetry.assertSingleCompletedWait()
                    "value"
                }
            }
            assertEquals("value", value)
            telemetry.assertSingleCompletedWait()
        }

        test("Redis $path closes the wait on cancellation before ownership") {
            val telemetry = CacheRecorder()
            val cancel = { throw CancellationException("cancel wait") }
            val store = if (leased) PollingStore(cancel) else CallbackDistributedStore(cancel)
            val cache = Kacheable(store, defaultResilience = resilience)

            assertFailsWith<CancellationException> {
                withTestSpan(telemetry) { cache.cache<String>("redis-wait", 1) { error("No ownership") } }
            }
            telemetry.assertSingleCompletedWait()
        }
    }
}

private fun CacheRecorder.assertSingleCompletedWait() {
    val started = events.filterIsInstance<CacheEvent.WaitStarted>().single()
    val completed = events.filterIsInstance<CacheEvent.WaitCompleted>().single()
    assertEquals(CacheWaitReason.RedisSingleFlight, started.reason)
    assertEquals(CacheLoadRole.Joiner, started.role)
    assertEquals(started.reason, completed.reason)
    assertEquals(started.role, completed.role)
}

private class CallbackDistributedStore(
    private val beforeHandoff: () -> Unit = {},
) : KacheableStore by InMemoryKacheableStore(), DistributedSingleFlightStore {
    override suspend fun <R> runWithDistributedSingleFlight(
        key: String,
        lockLease: Duration,
        waitTimeout: Duration,
        pollInterval: Duration,
        readCached: suspend () -> R?,
        loadAndSave: suspend () -> R,
    ): R {
        beforeHandoff()
        return readCached() ?: loadAndSave()
    }
}

private class PollingStore(
    private val beforeHandoff: () -> Unit = {},
) : KacheableStore by InMemoryKacheableStore(), AdmissionAwareDistributedSingleFlightStore {
    private var attempts = 0

    override suspend fun tryAcquireDistributedLoadLease(key: String, lockLease: Duration): DistributedLoadLease? {
        if (++attempts <= 2) return null
        beforeHandoff()
        return object : DistributedLoadLease {
            override suspend fun release() = Unit
        }
    }

    override suspend fun <R> runWithDistributedSingleFlight(
        key: String, lockLease: Duration, waitTimeout: Duration, pollInterval: Duration,
        readCached: suspend () -> R?, loadAndSave: suspend () -> R,
    ): R = error("Expected lease acquisition")
}
