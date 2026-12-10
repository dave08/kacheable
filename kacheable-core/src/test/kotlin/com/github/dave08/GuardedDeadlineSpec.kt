package com.github.dave08

import com.github.dave08.kacheable.CacheConfig
import com.github.dave08.kacheable.CacheCoordination
import com.github.dave08.kacheable.CachePartitionPolicy
import com.github.dave08.kacheable.CachePublication
import com.github.dave08.kacheable.CacheResilienceConfig
import com.github.dave08.kacheable.Kacheable
import com.github.dave08.kacheable.SingleFlightMode
import com.github.dave08.kacheable.cache
import com.github.dave08.kacheable.cacheKey
import com.github.dave08.kacheable.internal.CacheLoadTimeoutException
import com.github.dave08.kacheable.keyPart
import com.github.dave08.kacheable.partitioned
import com.github.dave08.kacheable.returns
import com.github.dave08.kacheable.store.AdmissionAwareDistributedSingleFlightStore
import com.github.dave08.kacheable.store.DistributedLoadLease
import com.github.dave08.kacheable.store.InMemoryKacheableStore
import com.github.dave08.kacheable.store.KacheableStore
import com.github.dave08.kacheable.store.VersionedHashOperations
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.aroundEachTest
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.future.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CompletableFuture
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

val GuardedDeadlineSpec by testSuite(
    testConfig = TestConfig.testScope(isEnabled = false)
        .aroundEachTest { action -> withTimeout(5.seconds) { action() } },
) {
    for (mode in SingleFlightMode.entries) {
        testFixture { GuardedDeadlineFixture(mode) } asContextForEach {
            for (many in listOf(false, true)) {
                val operation = if (many) "batch" else "scalar"
                test("guarded $mode $operation execution timeout releases ownership for retry and cache hit") {
                    val stalled = CompletableFuture<String>()
                    assertFailsWith<CacheLoadTimeoutException> {
                        if (many) cache.cache(pages.many(PARTITION, listOf(1, 2))) { keys, _ ->
                            val value = stalled.await()
                            keys.associateWith { value }
                        }
                        else cache.cache(pages(PARTITION, 1)) { _, _ -> stalled.await() }
                    }
                    assertTrue(stalled.isCancelled, "The owned future should receive cancellation")

                    if (many) {
                        val expected = mapOf(1 to "fresh-1", 2 to "fresh-2")
                        assertEquals(expected, cache.cache(pages.many(PARTITION, listOf(1, 2))) { keys, _ ->
                            keys.associateWith { "fresh-$it" }
                        })
                        assertEquals(expected, cache.cache(pages.many(PARTITION, listOf(1, 2))) { _, _ ->
                            error("The successful guarded batch should be cached")
                        })
                    } else {
                        assertEquals("fresh", cache.cache(pages(PARTITION, 1)) { _, _ -> "fresh" })
                        assertEquals("fresh", cache.cache(pages(PARTITION, 1)) { _, _ ->
                            error("The successful guarded scalar should be cached")
                        })
                    }
                }

                test("guarded $mode $operation cannot publish after swallowing its execution timeout") {
                    assertFailsWith<CacheLoadTimeoutException> {
                        if (many) cache.cache(pages.many(PARTITION, listOf(1, 2))) { keys, _ ->
                            try { awaitCancellation() } catch (_: CancellationException) {
                                keys.associateWith { "cancelled" }
                            }
                        }
                        else cache.cache(pages(PARTITION, 1)) { _, _ ->
                            try { awaitCancellation() } catch (_: CancellationException) { "cancelled" }
                        }
                    }

                    // IfAbsent publication makes an incorrectly published late value observable on this retry.
                    if (many) assertEquals(
                        mapOf(1 to "replacement-1", 2 to "replacement-2"),
                        cache.cache(pages.many(PARTITION, listOf(1, 2))) { keys, _ ->
                            keys.associateWith { "replacement-$it" }
                        },
                    )
                    else assertEquals("replacement", cache.cache(pages(PARTITION, 1)) { _, _ -> "replacement" })
                }
            }
        }
    }

    testFixture {
        GuardedDeadlineFixture(
            SingleFlightMode.Local, executionTimeout = 4.seconds, legacyTimeout = 2.seconds, maxConcurrentLoads = null,
        )
    } asContextForEach {
        test("a shorter guarded legacy deadline still keeps partition ownership until children finish") {
            coroutineScope {
                val childEntered = CompletableDeferred<Unit>()
                val releaseChild = CompletableDeferred<Unit>()
                val siblingEntered = CompletableDeferred<Unit>()
                val first = async(start = CoroutineStart.UNDISPATCHED) {
                    cache.cache(pages.many(PARTITION, listOf(1))) { _, _ ->
                        CoroutineScope(currentCoroutineContext()).launch(start = CoroutineStart.UNDISPATCHED) {
                            childEntered.complete(Unit)
                            releaseChild.await()
                        }
                        mapOf(1 to "first")
                    }
                }

                try {
                    childEntered.await()
                    val sibling = async(start = CoroutineStart.UNDISPATCHED) {
                        cache.cache(pages.many(PARTITION, listOf(2))) { _, _ ->
                            siblingEntered.complete(Unit)
                            mapOf(2 to "sibling")
                        }
                    }
                    assertFalse(first.isCompleted)
                    assertFalse(siblingEntered.isCompleted, "The sibling must wait for the owner's child")
                    releaseChild.complete(Unit)
                    assertEquals(mapOf(1 to "first"), first.await())
                    assertEquals(mapOf(2 to "sibling"), sibling.await())
                } finally {
                    releaseChild.complete(Unit)
                }
            }
        }
    }

    testFixture {
        GuardedDeadlineFixture(
            SingleFlightMode.Local, executionTimeout = 2.seconds, legacyTimeout = 200.milliseconds,
        )
    } asContextForEach {
        test("the shorter guarded legacy deadline cancels children, preserves timeout type and allows retry") {
            val childCancelled = CompletableDeferred<Unit>()
            assertFailsWith<TimeoutCancellationException> {
                cache.cache(pages.many(PARTITION, listOf(1, 2))) { keys, _ ->
                    CoroutineScope(currentCoroutineContext()).launch(start = CoroutineStart.UNDISPATCHED) {
                        try {
                            awaitCancellation()
                        } finally {
                            childCancelled.complete(Unit)
                        }
                    }
                    try {
                        awaitCancellation()
                    } catch (_: CancellationException) {
                        keys.associateWith { "late" }
                    }
                }
            }

            assertTrue(childCancelled.isCompleted)
            assertEquals(
                mapOf(1 to "fresh", 2 to "fresh"),
                cache.cache(pages.many(PARTITION, listOf(1, 2))) { keys, _ -> keys.associateWith { "fresh" } },
            )
        }
    }

    testFixture {
        GuardedDeadlineFixture(SingleFlightMode.Redis, executionTimeout = 2.seconds, cleanupTimeout = 2.seconds)
    } asContextForEach {
        test("guarded Redis cleanup releases partition access and admission before awaiting its response") {
            coroutineScope {
                store.pauseFirstRelease = true
                val first = async(start = CoroutineStart.UNDISPATCHED) {
                    cache.cache(pages(PARTITION, 1)) { _, _ -> "first" }
                }
                try {
                    store.releaseStarted.await()
                    assertFalse(first.isCompleted, "The first attempt should still await its cleanup response")
                    // The remote token was deleted, but its response is stalled. A sibling can now own the lease.
                    assertEquals("second", withTimeout(500.milliseconds) {
                        cache.cache(pages(PARTITION, 2)) { _, _ -> "second" }
                    })
                    assertFalse(first.isCompleted, "The sibling should finish before the first cleanup response")
                } finally {
                    store.finishFirstRelease.complete(Unit)
                }
                assertEquals("first", first.await())
                assertEquals("second", cache.cache(pages(PARTITION, 2)) { _, _ -> error("Expected cache hit") })
            }
        }
    }
}

private const val GUARDED_DEADLINE_CACHE = "guarded-deadline"
private const val PARTITION = "delivery"

private class GuardedDeadlineFixture(
    mode: SingleFlightMode,
    executionTimeout: Duration = 100.milliseconds,
    cleanupTimeout: Duration = 1.seconds,
    legacyTimeout: Duration? = null,
    maxConcurrentLoads: Int? = 1,
) {
    val store = GuardedDeadlineLeaseStore()
    val pages = cacheKey(
        GUARDED_DEADLINE_CACHE,
        returns<String>(),
        key = partitioned(partition = keyPart<String>("partition"), key = keyPart<Int>("entry")),
    )
    val cache = Kacheable(
        store,
        configs = mapOf(GUARDED_DEADLINE_CACHE to CacheConfig(
            GUARDED_DEADLINE_CACHE,
            partition = CachePartitionPolicy.OnDemand(
                publication = CachePublication.IfAbsent,
                coordination = CacheCoordination.Partition,
            ),
            resilience = CacheResilienceConfig(
                singleFlight = mode,
                maxConcurrentLoads = maxConcurrentLoads,
                loadTimeout = legacyTimeout,
                executionTimeout = executionTimeout,
                coordinationTimeout = 2.seconds,
                cleanupTimeout = cleanupTimeout,
            ),
        )),
    )
}

/** Tests coordinator ownership, not Redis server fencing or command atomicity. */
private class GuardedDeadlineLeaseStore(
    backing: InMemoryKacheableStore = InMemoryKacheableStore(),
) : KacheableStore by backing,
    VersionedHashOperations by backing,
    AdmissionAwareDistributedSingleFlightStore {
    var pauseFirstRelease = false
    val releaseStarted = CompletableDeferred<Unit>()
    val finishFirstRelease = CompletableDeferred<Unit>()
    private val owners = mutableMapOf<String, Int>()
    private var nextOwner = 0

    override suspend fun tryAcquireDistributedLoadLease(key: String, lockLease: Duration): DistributedLoadLease? {
        if (owners.containsKey(key)) return null
        val token = ++nextOwner
        owners[key] = token
        return object : DistributedLoadLease {
            private var released = false
            override suspend fun release() {
                check(!released) { "Lease '$key' was released twice" }
                released = true
                if (owners[key] == token) owners.remove(key)
                if (pauseFirstRelease && token == 1) {
                    releaseStarted.complete(Unit)
                    finishFirstRelease.await()
                }
            }
        }
    }

    override suspend fun <R> runWithDistributedSingleFlight(
        key: String,
        lockLease: Duration,
        waitTimeout: Duration,
        pollInterval: Duration,
        readCached: suspend () -> R?,
        loadAndSave: suspend () -> R,
    ): R = error("Guarded deadline tests require the admission-aware lease path for '$key'")
}
