package com.github.dave08

import com.github.dave08.kacheable.Observer
import com.github.dave08.kacheable.CacheExecution
import com.github.dave08.kacheable.CacheResilienceConfig
import com.github.dave08.kacheable.CacheStep
import com.github.dave08.kacheable.LoadConcurrencyConfig
import com.github.dave08.kacheable.LoadConcurrencySettings
import com.github.dave08.kacheable.SpanBody
import com.github.dave08.kacheable.SpanDescriptor
import com.github.dave08.kacheable.NoObservation
import com.github.dave08.kacheable.internal.BlockingLoadConcurrencyCoordinator
import com.github.dave08.kacheable.internal.CacheLoadCoordinator
import com.github.dave08.kacheable.store.InMemoryKacheableStore
import de.infix.testBalloon.framework.core.testSuite
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeout

private class WaitSinkFailure : RuntimeException()

private fun brokenWait(failAtStart: Boolean, onStart: () -> Unit = {}): Observer = object : Observer by NoObservation {

    private fun begin(descriptor: SpanDescriptor) {
        check(descriptor is CacheStep.Wait)
        onStart()
        if (failAtStart) throw WaitSinkFailure()
    }

    override suspend fun <T> span(descriptor: SpanDescriptor, block: SpanBody<T>): T {
        begin(descriptor)
        block(this)
        throw WaitSinkFailure()
    }

    override fun <T> blockingSpan(descriptor: SpanDescriptor, block: (Observer) -> T): T {
        begin(descriptor)
        block(this)
        throw WaitSinkFailure()
    }
}

val WaitSpanHandoffSpec by testSuite {
    for (partition in listOf(false, true)) {
        val resource = if (partition) "partition lock" else "load permit"
        for (failAtStart in listOf(true, false)) {
            val callback = if (failAtStart) "start" else "end"
            test("a throwing wait span $callback releases the $resource to the next waiter") {
                withTimeout(5.seconds) {
                    val settings = LoadConcurrencySettings(default = if (partition) null else LoadConcurrencyConfig(1))
                    val coordinator = CacheLoadCoordinator(CacheResilienceConfig(), settings)
                    val store = InMemoryKacheableStore()
                    suspend fun load(observation: Observer, block: suspend () -> Unit) = coordinator.load(
                        cacheName = "handoff",
                        entryKey = "entry",
                        store = store,
                        config = null,
                        observation = observation,
                        loadConcurrencyGroup = null,
                        execution = CacheExecution.Foreground,
                        readCached = { null },
                        loadAndSave = { _, _ -> block() },
                        coordinationKey = if (partition) "partition" else null,
                    )

                    val release = CompletableDeferred<Unit>()
                    val owner = async(start = CoroutineStart.UNDISPATCHED) { load(NoObservation) { release.await() } }
                    val broken = async(start = CoroutineStart.UNDISPATCHED) {
                        assertFailsWith<WaitSinkFailure> {
                            load(brokenWait(failAtStart)) { error("failed waiter reached the loader") }
                        }
                    }
                    // Queue before release so the same partition mutex stays in the registry.
                    val next = async(start = CoroutineStart.UNDISPATCHED) { load(NoObservation) {} }
                    release.complete(Unit)
                    owner.await()
                    broken.await()
                    next.await()
                }
            }
        }
    }

    test("a throwing blocking wait span end releases the acquired semaphore") {
        val settings = LoadConcurrencySettings(default = LoadConcurrencyConfig(1, queueTimeout = 5.seconds))
        val coordinator = BlockingLoadConcurrencyCoordinator(settings)
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val owner = executor.submit {
                coordinator.withPermit("handoff", null, NoObservation) {
                    held.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                }
            }
            assertTrue(held.await(5, TimeUnit.SECONDS))
            val broken = brokenWait(failAtStart = false) { release.countDown() }
            assertFailsWith<WaitSinkFailure> {
                coordinator.withPermit("handoff", null, broken) { error("failed waiter reached the loader") }
            }
            owner.get(5, TimeUnit.SECONDS)
            coordinator.withPermit("handoff", null, NoObservation) {}
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }
}
