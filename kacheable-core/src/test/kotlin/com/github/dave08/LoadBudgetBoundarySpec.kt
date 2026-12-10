package com.github.dave08

import com.github.dave08.kacheable.CacheLoadRole
import com.github.dave08.kacheable.CacheObservation
import com.github.dave08.kacheable.CacheOperation
import com.github.dave08.kacheable.CacheResilienceConfig
import com.github.dave08.kacheable.CacheTelemetry
import com.github.dave08.kacheable.CacheWaitReason
import com.github.dave08.kacheable.InMemoryCacheTelemetry
import com.github.dave08.kacheable.Kacheable
import com.github.dave08.kacheable.LoadConcurrencyConfig
import com.github.dave08.kacheable.SingleFlightMode
import com.github.dave08.kacheable.cache
import com.github.dave08.kacheable.cacheKey
import com.github.dave08.kacheable.exact
import com.github.dave08.kacheable.internal.CacheLoadTimeoutException
import com.github.dave08.kacheable.keyPart
import com.github.dave08.kacheable.loadConcurrencyGroup
import com.github.dave08.kacheable.returns
import com.github.dave08.kacheable.store.DistributedSingleFlightStore
import com.github.dave08.kacheable.store.InMemoryKacheableStore
import com.github.dave08.kacheable.store.KacheableStore
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

val LoadBudgetBoundarySpec by testSuite(testConfig = TestConfig.testScope(isEnabled = false)) {
    for (mode in listOf(SingleFlightMode.None, SingleFlightMode.Local)) {
        for (batch in listOf(false, true)) {
            test("$mode ${if (batch) "selected" else "scalar"} admission returned at cancellation releases its timed acquisition grant") {
                withTimeout(5.seconds) {
                    coroutineScope {
                        val group = loadConcurrencyGroup("budget-handoff", LoadConcurrencyConfig(maxConcurrentLoads = 1))
                        val id = keyPart<Int>("id")
                        val ownerKey = cacheKey("budget-handoff-owner", returns<String>(), exact(id), loadConcurrency = group)
                        val waitingKey = cacheKey("budget-handoff-waiter", returns<String>(), exact(id), loadConcurrency = group)
                        val recoveryKey = cacheKey("budget-handoff-recovery", returns<String>(), exact(id), loadConcurrency = group)
                        val entered = CompletableDeferred<Unit>()
                        val releaseOwner = CompletableDeferred<Unit>()
                        val telemetry = AdmissionBoundaryTelemetry("budget-handoff-waiter")
                        val cache = Kacheable(
                            InMemoryKacheableStore(), telemetry = telemetry,
                            defaultResilience = CacheResilienceConfig(singleFlight = mode, coordinationTimeout = 2.seconds),
                        )
                        var waitingLoaderCalls = 0
                        val owner = async(start = CoroutineStart.UNDISPATCHED) {
                            cache.cache(ownerKey(1)) { entered.complete(Unit); releaseOwner.await(); "owner" }
                        }
                        try {
                            entered.await()
                            val waiter = async(start = CoroutineStart.UNDISPATCHED) {
                                val waitingJob = currentCoroutineContext().job
                                telemetry.onAdmissionCompleted = { waitingJob.cancel() }
                                if (batch) {
                                    cache.cache(waitingKey.many(1, 2)) { keys, _ ->
                                        waitingLoaderCalls++
                                        keys.associateWith { "cancelled" }
                                    }
                                } else {
                                    cache.cache(waitingKey(1)) { waitingLoaderCalls++; "cancelled" }
                                }
                            }
                            telemetry.queued.await()
                            releaseOwner.complete(Unit)
                            assertEquals("owner", owner.await())
                            assertFailsWith<CancellationException> { waiter.await() }
                            assertEquals(0, waitingLoaderCalls)

                            // This uses the only permit: a lost timed-acquisition handoff would block it.
                            assertEquals("recovered", cache.cache(recoveryKey(1)) { "recovered" })
                            assertEquals(1, telemetry.admissionCompletions)
                            telemetry.assertBalancedGauges()
                        } finally {
                            releaseOwner.complete(Unit)
                        }
                    }
                }
            }
        }
    }

    test("compatibility Redis ownership waiting and local admission share one coordination allowance") {
        withTimeout(5.seconds) {
            coroutineScope {
                val group = loadConcurrencyGroup("compatibility-budget", LoadConcurrencyConfig(maxConcurrentLoads = 1))
                val id = keyPart<Int>("id")
                val ownerKey = cacheKey("compatibility-owner", returns<String>(), exact(id), loadConcurrency = group)
                val targetKey = cacheKey("compatibility-target", returns<String>(), exact(id), loadConcurrency = group)
                val telemetry = AdmissionBoundaryTelemetry("compatibility-target")
                val cache = Kacheable(
                    CompatibilityBudgetStore(), telemetry = telemetry,
                    defaultResilience = CacheResilienceConfig(
                        singleFlight = SingleFlightMode.Redis,
                        coordinationTimeout = 1.seconds,
                        executionTimeout = 3.seconds,
                    ),
                )
                val entered = CompletableDeferred<Unit>()
                val releaseOwner = CompletableDeferred<Unit>()
                var targetLoaderCalls = 0
                val owner = async(start = CoroutineStart.UNDISPATCHED) {
                    cache.cache(ownerKey(1)) { entered.complete(Unit); releaseOwner.await(); "owner" }
                }
                try {
                    entered.await()
                    val target = async(start = CoroutineStart.UNDISPATCHED) {
                        runCatching { cache.cache(targetKey(1)) { targetLoaderCalls++; "target" } }
                    }
                    telemetry.queued.await()
                    val release = launch {
                        // Redis has already consumed 600 ms. Each phase fits the one-second
                        // allowance separately, but the two waits together exceed it.
                        delay(600.milliseconds)
                        releaseOwner.complete(Unit)
                    }
                    assertIs<CacheLoadTimeoutException>(target.await().exceptionOrNull())
                    release.join()
                    assertEquals("owner", owner.await())
                    assertEquals(0, targetLoaderCalls)
                    telemetry.assertBalancedGauges()
                } finally {
                    releaseOwner.complete(Unit)
                }
            }
        }
    }
}

private class AdmissionBoundaryTelemetry(private val waitingCache: String) : CacheTelemetry {
    private val recorder = InMemoryCacheTelemetry()
    val queued = CompletableDeferred<Unit>()
    var onAdmissionCompleted: (() -> Unit)? = null
    var admissionCompletions = 0
        private set

    override fun begin(operation: CacheOperation): CacheObservation {
        val observation = recorder.begin(operation)
        if (operation.cacheName != waitingCache) return observation
        return object : CacheObservation by observation {
            override fun loadWaitStarted(reason: CacheWaitReason, role: CacheLoadRole) {
                observation.loadWaitStarted(reason, role)
                if (reason == CacheWaitReason.ConcurrencyLimit) queued.complete(Unit)
            }

            override fun loadWait(reason: CacheWaitReason, role: CacheLoadRole, durationNanos: Long) {
                observation.loadWait(reason, role, durationNanos)
                if (reason == CacheWaitReason.ConcurrencyLimit) {
                    admissionCompletions++
                    onAdmissionCompleted?.invoke()
                }
            }
        }
    }

    fun assertBalancedGauges() {
        recorder.snapshot().series.forEach { (series, snapshot) ->
            assertEquals(0, snapshot.waiters.current, "Waiter gauge for ${series.cacheName}")
            assertEquals(0, snapshot.foregroundLoaders.current, "Foreground gauge for ${series.cacheName}")
            assertEquals(0, snapshot.backgroundLoaders.current, "Background gauge for ${series.cacheName}")
        }
    }
}

private class CompatibilityBudgetStore(
    delegate: KacheableStore = InMemoryKacheableStore(),
) : KacheableStore by delegate, DistributedSingleFlightStore {
    override suspend fun <R> runWithDistributedSingleFlight(
        key: String,
        lockLease: Duration,
        waitTimeout: Duration,
        pollInterval: Duration,
        readCached: suspend () -> R?,
        loadAndSave: suspend () -> R,
    ): R {
        readCached()?.let { return it }
        if (key.startsWith("compatibility-target:")) {
            withTimeout(waitTimeout) { delay(600.milliseconds) }
        }
        return loadAndSave()
    }
}
