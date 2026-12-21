package com.github.dave08

import com.github.dave08.kacheable.CacheEvent
import com.github.dave08.kacheable.CacheMaintenanceOperation
import com.github.dave08.kacheable.CacheMissPolicy
import com.github.dave08.kacheable.CacheOutcome
import com.github.dave08.kacheable.CacheReadResult
import com.github.dave08.kacheable.CacheResilienceConfig
import com.github.dave08.kacheable.CacheStep
import com.github.dave08.kacheable.ObservationBinding
import com.github.dave08.kacheable.CacheWaitReason
import com.github.dave08.kacheable.Kacheable
import com.github.dave08.kacheable.SingleFlightMode
import com.github.dave08.kacheable.blocking.invoke
import com.github.dave08.kacheable.cache
import com.github.dave08.kacheable.cacheKey
import com.github.dave08.kacheable.exact
import com.github.dave08.kacheable.invalidate
import com.github.dave08.kacheable.keyPart
import com.github.dave08.kacheable.returns
import com.github.dave08.kacheable.store.InMemoryKacheableStore
import com.github.dave08.kacheable.store.KacheableStore
import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield

private suspend fun currentScope() =
    currentCoroutineContext()[ObservationBinding]?.observer as? CacheRecorder.Scope

private val telemetryBackgroundId = keyPart<Int>("id")
private val telemetryBackgroundCache = cacheKey(
    "background-telemetry",
    returns<String>(),
    key = exact(telemetryBackgroundId),
)

private class CacheTelemetryFixture {
    val telemetry = CacheRecorder()
    val store = InMemoryKacheableStore()
    val cache = Kacheable(store)

    fun cacheWith(
        resilience: CacheResilienceConfig,
    ): Kacheable = Kacheable(
        store = InMemoryKacheableStore(),
        defaultResilience = resilience,
    )
}

val CacheTelemetrySpec by testSuite {
    testFixture {
        CacheTelemetryFixture()
    } asContextForEach {
        test("the cache distinguishes loaded values from usable cached values") {
            var loads = 0

            withTestSpan(telemetry) {
                repeat(2) {
                    assertEquals("value", cache.cache("telemetry-value", 1) {
                        loads++
                        "value"
                    })
                }
            }

            telemetry.assertOperationCounts(
                cacheName = "telemetry-value",
                loaded = 1,
                cached = 1,
            )
            assertEquals(1, loads)
        }

        test("scalar hit and nested loader run under the active cache operation") {
            var observed: CacheRecorder.Scope? = null
            var reads = 0
            val instrumented = object : KacheableStore by store {
                override suspend fun get(key: String): String? {
                    reads++
                    observed = currentScope()
                    return store.get(key)
                }
            }
            val subject = Kacheable(instrumented)
            withTestSpan(telemetry) {
                subject.cache("warm", 1) { "ready" }
                reads = 0
                observed = null
                assertEquals("ready", subject.cache<String>("warm", 1) { error("expected a hit") })
                assertEquals(1, reads)
                assertTrue(checkNotNull(observed).parent === checkNotNull(currentScope()))
            }

            // Use real time for this dispatcher hop, outside TestBalloon's virtual clock.
            kotlinx.coroutines.runBlocking {
                withTestSpan(telemetry, "request") {
                    subject.cache("outer", 1) {
                        withContext(Dispatchers.Default) {
                            yield()
                            subject.cache("middle", 1) {
                                yield()
                                subject.cache<String>("warm", 1) { error("expected a nested hit") }
                            }
                        }
                    }
                    subject.cache<String>("warm", 1) { error("expected a sibling hit") }
                }
            }
            val starts = telemetry.operations.filter { it.requestId == "request" }
            assertEquals(listOf("outer", "middle", "warm", "warm"), starts.map { it.cacheName })
            assertEquals(listOf(null, starts[0], starts[1], null), starts.map { it.parentOperation })
        }

        test("an unknown store can re-enter the cache during a hit after switching dispatcher") {
            lateinit var subject: Kacheable
            var reenter = false
            val custom = object : KacheableStore by store {
                override suspend fun get(key: String): String? {
                    if (reenter) {
                        reenter = false
                        withContext(Dispatchers.Default) { subject.cache("from-store", 2) { "inner" } }
                    }
                    return store.get(key)
                }
            }
            subject = Kacheable(custom)
            withTestSpan(telemetry) { subject.cache("stored", 1) { "outer" } }
            reenter = true
            kotlinx.coroutines.runBlocking {
                withTestSpan(telemetry) { assertEquals("outer", subject.cache<String>("stored", 1) { error("expected hit") }) }
            }
            val starts = telemetry.operations
            assertEquals("from-store", starts.last().cacheName)
            assertEquals(starts[1], starts.last().parent)
        }

        test("sibling loaders do not exchange parents or request ids") {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            coroutineScope {
                val first = async {
                    withTestSpan(telemetry, "one") {
                        cache.cache("one", 1) {
                            entered.complete(Unit)
                            release.await()
                            cache.cache("inner-one", 1) { "first" }
                        }
                    }
                }
                entered.await()
                withTestSpan(telemetry, "two") {
                    cache.cache("two", 2) {
                        release.complete(Unit)
                        yield()
                        cache.cache("inner-two", 2) { "second" }
                    }
                }
                first.await()
            }
            val starts = telemetry.operations.associateBy { it.cacheName }
            for (id in listOf("one", "two")) {
                assertEquals(starts.getValue(id), starts.getValue("inner-$id").parent)
                assertEquals(id, starts.getValue("inner-$id").requestId)
                assertEquals(null, starts.getValue(id).parent?.operation)
            }
        }

        test("a background loader can nest after the initiating caller completes") {
            val release = CompletableDeferred<Unit>()
            coroutineScope {
                val subject = Kacheable(store, backgroundScope = this)
                withTestSpan(telemetry, "request") {
                    val result = subject.cache(telemetryBackgroundCache(12),
                        missPolicy = CacheMissPolicy.loadInBackground { "fallback" }) {
                        release.await()
                        subject.cache("late-child", 1) { "value" }
                    }
                    assertEquals("fallback", result)
                }
                release.complete(Unit)
            }
            assertEquals(2, telemetry.operations.size)
            val (caller, nested) = telemetry.operations
            assertTrue(nested.parent?.descriptor is CacheStep.Background)
            assertEquals(caller, nested.parent?.parent)
            assertEquals("request", nested.requestId)
        }

        test("pre-cancelled hot hits have the same behavior with and without a request span") {
            cache.cache("primed", 1) { "value" }
            suspend fun CoroutineScope.checkHit() {
                var observed: String? = null
                val job = async {
                    currentCoroutineContext().cancel()
                    observed = cache.cache<String>("primed", 1) { error("unexpected miss") }
                }
                job.join()
                assertTrue(job.isCancelled)
                assertEquals("value", observed)
            }
            coroutineScope { checkHit() }
            withTestSpan(telemetry) { checkHit() }
            assertTrue(telemetry.spans.isEmpty())
        }

        test("a cancelled loader is observed once and leaves no parent") {
            withTestSpan(telemetry) {
                val entered = CompletableDeferred<Unit>()
                val job = async {
                    cache.cache<String>("cancelled", 1) {
                        entered.complete(Unit)
                        kotlinx.coroutines.awaitCancellation()
                    }
                }
                entered.await()
                job.cancel()
                job.join()
                cache.cache("after", 1) { "ok" }
            }
            assertEquals(listOf(CacheOutcome.Cancelled, CacheOutcome.Loaded), telemetry.operations.map { it.outcome })
            assertEquals(null, telemetry.operations.last().parent?.operation)
        }

        test("the explicit child has the real enclosing span and restores its parent on failure") {
            withTestSpan(telemetry) {
                cache.cache("parent", 1) {
                    val parent = checkNotNull(currentScope())
                    val failure = IllegalArgumentException("loader")
                    try {
                        cache.cache<String>("failing", 1) {
                            yield()
                            val child = checkNotNull(currentScope())
                            assertTrue(child.parent === parent)
                            throw failure
                        }
                        error("expected failure")
                    } catch (e: IllegalArgumentException) {
                        assertEquals(failure.message, e.message)
                        // Debug stack recovery may wrap a copy around the original.
                        assertTrue(generateSequence<Throwable>(e) { it.cause }.any { it === failure })
                    }
                    assertTrue(currentScope() === parent)
                    "outer"
                }
            }
            assertEquals(null, currentScope())
        }

        test("request-scoped correlation is inherited by sibling cache operations") {
            val expectedCorrelationId = "home-request-siblings"

            withTestSpan(telemetry, expectedCorrelationId) {
                coroutineScope {
                    awaitAll(
                        async { cache.cache("sibling-cache-one", 1) { "one" } },
                        async { cache.cache("sibling-cache-two", 1) { "two" } },
                    )
                }
            }

            val starts = telemetry.operations
            assertEquals(2, starts.size)
            assertEquals(setOf(expectedCorrelationId), starts.map { it.requestId }.toSet())
            assertTrue(starts.all { it.parentOperation == null })
        }

        test("diagnostic events never retain cache arguments or returned values") {
            val sensitiveArgument = "sensitive-argument"

            val sensitiveResult = "sensitive-payload"
            withTestSpan(telemetry) { cache.cache("bounded-cache", sensitiveArgument) { sensitiveResult } }
            val recorded = telemetry.spans.map { it.descriptor } + telemetry.events
            assertTrue(recorded.isNotEmpty())
            assertTrue(recorded.none { sensitiveArgument in it.toString() || sensitiveResult in it.toString() })
        }

        test("local single-flight reports one joiner and one loader execution") {
            val singleFlightCache = cacheWith(
                CacheResilienceConfig(singleFlight = SingleFlightMode.Local),
            )
            val loaderStarted = CompletableDeferred<Unit>()
            val releaseLoader = CompletableDeferred<Unit>()

            withTestSpan(telemetry) {
                val leader = async(start = CoroutineStart.UNDISPATCHED) {
                    singleFlightCache.cache("single-flight-telemetry", 1) {
                        loaderStarted.complete(Unit)
                        releaseLoader.await()
                        "value"
                    }
                }
                loaderStarted.await()
                val joiner = async(start = CoroutineStart.UNDISPATCHED) {
                    singleFlightCache.cache("single-flight-telemetry", 1) { "unexpected" }
                }
                releaseLoader.complete(Unit)
                awaitAll(leader, joiner)
            }

            val steps = telemetry.spans.filter { it.cacheName == "single-flight-telemetry" }
            assertEquals(1, steps.count { it.descriptor is CacheStep.Load && it.finished })
            assertEquals(1, steps.count {
                (it.descriptor as? CacheStep.Wait)?.reason == CacheWaitReason.LocalSingleFlight && it.finished
            })
        }

        test("loader completion is reported before cache storage finishes") {
            val blockingStore = WriteBlockingStore()
            val observedCache = Kacheable(blockingStore)

            withTestSpan(telemetry) {
                val invocation = async(start = CoroutineStart.UNDISPATCHED) {
                    observedCache.cache("loader-boundary", 1) { "value" }
                }
                blockingStore.writeStarted.await()

                assertTrue(telemetry.spans.single { it.descriptor is CacheStep.Load }.finished)
                assertTrue(telemetry.events.none { it is CacheEvent.WriteCompleted })

                blockingStore.releaseWrite.complete(Unit)
                invocation.await()
            }
        }

        test("background fallback completes before its correlated loader finishes") {
            val loaderStarted = CompletableDeferred<Unit>()
            val releaseLoader = CompletableDeferred<Unit>()

            withTestSpan(telemetry) {
                val backgroundCache = Kacheable(
                    InMemoryKacheableStore(),
                    backgroundScope = this,
                )
                val result = backgroundCache.cache(
                    telemetryBackgroundCache(1),
                    missPolicy = CacheMissPolicy.loadInBackground { "fallback" },
                ) {
                    loaderStarted.complete(Unit)
                    releaseLoader.await()
                    "loaded"
                }

                loaderStarted.await()
                assertEquals("fallback", result)
                val operation = telemetry.operations.single()
                assertTrue(operation.finished)
                assertEquals(CacheOutcome.BackgroundFallback, operation.outcome)
                assertFalse(telemetry.spans.single { it.descriptor is CacheStep.Load }.finished)
                releaseLoader.complete(Unit)
            }
            assertTrue(telemetry.spans.single { it.descriptor is CacheStep.Load }.finished)
        }

        test("blocking cache operations report loaded and usable cached outcomes") {
            val blockingFixture = BlockingCacheFixture()

            withBlockingTestSpan(telemetry) {
                repeat(2) {
                    assertEquals("value", blockingFixture.cache("blocking-telemetry", 1) { "value" })
                }
            }

            telemetry.assertOperationCounts(
                cacheName = "blocking-telemetry",
                loaded = 1,
                cached = 1,
            )
        }

        test("typed entry invalidation reports a successful maintenance operation") {
            val entry = telemetryBackgroundCache(2)
            withTestSpan(telemetry) {
                cache.cache(entry) { "value" }

                cache.invalidate(entry)
            }

            val maintenance = telemetry.spans.single { it.descriptor is CacheStep.Maintenance }
            val descriptor = maintenance.descriptor as CacheStep.Maintenance
            assertEquals("background-telemetry", descriptor.cacheName)
            assertEquals(CacheMaintenanceOperation.InvalidateEntry, descriptor.operation)
            assertTrue(maintenance.finished && !maintenance.skipped && maintenance.failure == null)
        }
    }
}

private class WriteBlockingStore(
    private val delegate: KacheableStore = InMemoryKacheableStore(),
) : KacheableStore by delegate {
    val writeStarted = CompletableDeferred<Unit>()
    val releaseWrite = CompletableDeferred<Unit>()

    override suspend fun set(key: String, value: String) {
        writeStarted.complete(Unit)
        releaseWrite.await()
        delegate.set(key, value)
    }
}

private fun CacheRecorder.assertOperationCounts(cacheName: String, loaded: Int, cached: Int) {
    val calls = operations.filter { it.cacheName == cacheName }
    assertEquals(loaded, calls.count { it.outcome == CacheOutcome.Loaded }, "$cacheName loaded operations")
    assertEquals(cached, calls.count { it.outcome == CacheOutcome.CachedValue }, "$cacheName cached operations")
    for (hit in calls.filter { it.outcome == CacheOutcome.CachedValue }) {
        assertTrue(hit.events.any { it is CacheEvent.ReadCompleted && it.result == CacheReadResult.Present })
    }
}
