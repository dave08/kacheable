package com.github.dave08

import com.github.dave08.kacheable.Observer
import com.github.dave08.kacheable.CacheExecution
import com.github.dave08.kacheable.LoadConcurrencyConfig
import com.github.dave08.kacheable.NoObservation
import de.infix.testBalloon.framework.core.testSuite
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex

val QueueBoundaryCancellationSpec by testSuite {
    for (grantAtBoundary in listOf(false, true)) {
        test("cancellation during timeout boundary claim reclaims ${if (grantAtBoundary) "granted" else "queued"} admission") {
            coroutineScope {
                val limiter = QueueBoundaryLimiter()
                limiter.acquire()
                val dispatcher = BoundaryDispatcher()
                val waiter = async(dispatcher, start = CoroutineStart.UNDISPATCHED) { limiter.acquire() }

                // Hold the private mutex so the expired queue wait must suspend at the boundary
                // claim. A controlled dispatcher identifies the timeout continuation exactly.
                limiter.mutex.lock()
                try {
                    dispatcher.runNext()
                    if (grantAtBoundary) limiter.releaseAndDrainWhileLocked()
                    waiter.cancel()
                    dispatcher.runNext()
                } finally {
                    limiter.mutex.unlock()
                }
                while (!waiter.isCompleted) dispatcher.runNext()
                waiter.join()

                assertEquals(0, limiter.queueSize, "Cancellation must remove the abandoned queue entry")
                assertEquals(if (grantAtBoundary) 0 else 1, limiter.activeLoads)
                if (!grantAtBoundary) limiter.release()

                // An available slot remains usable after the cancelled boundary claim.
                limiter.acquire()
                assertEquals(1, limiter.activeLoads)
                limiter.release()
                assertEquals(0, limiter.activeLoads)
            }
        }
    }
}

/** Reflection confines the regression to the otherwise unobservable mutex/timeout handoff. */
private class QueueBoundaryLimiter {
    private val type = Class.forName("com.github.dave08.kacheable.internal.CacheLoadCoordinator\$LoadLimiter")
    private val limiter = type.getDeclaredConstructor(String::class.java, LoadConcurrencyConfig::class.java)
        .apply { isAccessible = true }
        .newInstance("boundary-regression", LoadConcurrencyConfig(1, queueTimeout = 25.milliseconds))
    val mutex = field("mutex") as Mutex
    val queueSize: Int get() = (field("queue") as Collection<*>).size
    val activeLoads: Int get() = field("activeLoads") as Int

    suspend fun acquire(): Any = suspendCoroutineUninterceptedOrReturn { continuation ->
        type.getDeclaredMethod(
            "acquire", CacheExecution::class.java, Observer::class.java, Continuation::class.java,
        ).apply { isAccessible = true }
            .invoke(limiter, CacheExecution.Foreground, NoObservation, continuation)
    }

    suspend fun release(): Unit = suspendCoroutineUninterceptedOrReturn { continuation ->
        type.getDeclaredMethod("release", CacheExecution::class.java, Continuation::class.java)
            .apply { isAccessible = true }
            .invoke(limiter, CacheExecution.Foreground, continuation)
    }

    fun releaseAndDrainWhileLocked() {
        type.getDeclaredMethod("releaseGrant", CacheExecution::class.java)
            .apply { isAccessible = true }.invoke(limiter, CacheExecution.Foreground)
        type.getDeclaredMethod("drainQueue").apply { isAccessible = true }.invoke(limiter)
    }

    private fun field(name: String): Any = type.getDeclaredField(name).apply { isAccessible = true }.get(limiter)
}

private class BoundaryDispatcher : CoroutineDispatcher() {
    private val tasks = LinkedBlockingQueue<Runnable>()

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        tasks.add(block)
    }

    fun runNext() {
        checkNotNull(tasks.poll(5, TimeUnit.SECONDS)) { "Expected a timeout or cancellation continuation" }.run()
    }
}
