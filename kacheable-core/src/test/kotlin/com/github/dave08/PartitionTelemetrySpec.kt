package com.github.dave08

import com.github.dave08.kacheable.*
import com.github.dave08.kacheable.blocking.BlockingKacheable
import com.github.dave08.kacheable.blocking.cache
import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.job

val PartitionTelemetrySpec by testSuite {
    testFixture { PartitionTelemetryFixture() } asContextForEach {
        test("partition coordinator rechecks have their own read category") {
            withTestSpan(telemetry) { cache.cache(pages("a", 1)) { _, _ -> "one" } }
            assertTrue(reads().any { it.attempt == CacheReadAttempt.SingleFlightRecheck })
        }

        test("partition sibling reads report storage work") {
            withTestSpan(telemetry) {
                cache.cache(pages("a", 1)) { _, context ->
                    context.entry(0)
                    "one"
                }
            }
            assertTrue(reads().any { it.attempt == CacheReadAttempt.PartitionContext })
        }

        test("partition metadata enumeration reports storage work") {
            withTestSpan(telemetry) {
                cache.cache(pages("a", 1)) { _, context ->
                    context.keys()
                    "one"
                }
            }
            assertTrue(reads().any { it.attempt == CacheReadAttempt.PartitionMetadata })
        }

        test("a partition batch with an extra key records one timed loader failure before publication") {
            val error = assertFailsWith<IllegalArgumentException> {
                withTestSpan(telemetry) {
                    cache.cache(pages.many("a", listOf(1))) { _, _ -> mapOf(1 to "one", 2 to "extra") }
                }
            }
            assertEquals("Selected-entry loader returned a key that was not requested.", error.message)
            val loader = telemetry.spans.single { it.descriptor is CacheStep.Load }
            assertTrue(loader.failure is IllegalArgumentException)
            assertTrue(checkNotNull(loader.durationNanos) >= 0)
            assertEquals(CacheOutcome.Failed, telemetry.operations.single().outcome)
            assertTrue(writes().isEmpty())
        }

        test("cancellation while ending a partition loader prevents publication") {
            coroutineScope {
                val request = async {
                    val job = coroutineContext.job
                    val recorder = CacheRecorder(onEnd = { if (it.descriptor is CacheStep.Load) job.cancel() })
                    withTestSpan(recorder) {
                        cache.cache(pages("a", 1)) { _, _ -> "cancelled" }
                    }
                }
                assertFailsWith<CancellationException> { request.await() }
            }
            assertEquals("fresh", cache.cache(pages("a", 1)) { _, _ -> "fresh" })
        }

        test("partition publication winner reports a skipped write") {
            store.winner = "winner"
            withTestSpan(telemetry) { assertEquals("winner", cache.cache(pages("a", 1)) { _, _ -> "loser" }) }
            assertEquals(listOf(CacheWriteResult.Skipped), writes().map { it.result })
        }

        test("partition publication failures report failed writes") {
            store.failPublication = true
            withTestSpan(telemetry) { assertFailsWith<IllegalStateException> { cache.cache(pages("a", 1)) { _, _ -> "one" } } }
            assertEquals(listOf(CacheWriteResult.Failed), writes().map { it.result })
        }

        test("partition retry reports a conflict event") {
            store.conflictOnce = true
            withTestSpan(telemetry) { assertEquals("one", cache.cache(pages("a", 1)) { _, _ -> "one" }) }
            val conflicts = telemetry.events
                .filterIsInstance<CacheEvent.PartitionConflict>()
            assertEquals(listOf(CacheEvent.PartitionConflict(attempt = 1, willRetry = true)), conflicts)
        }

        test("partition coordination reports waiting for a different entry") {
            withTestSpan(telemetry) {
                val release = CompletableDeferred<Unit>()
                val leader = async(start = CoroutineStart.UNDISPATCHED) {
                    cache.cache(pages("a", 1)) { _, _ ->
                        release.await()
                        "one"
                    }
                }
                try {
                    val follower = async(start = CoroutineStart.UNDISPATCHED) {
                        cache.cache(pages("a", 2)) { _, _ -> "two" }
                    }
                    release.complete(Unit)
                    leader.await()
                    follower.await()
                } finally {
                    release.complete(Unit)
                }
            }
            assertTrue(telemetry.spans.any {
                (it.descriptor as? CacheStep.Wait)?.reason == CacheWaitReason.PartitionCoordination && it.finished
            })
        }
    }

    test("a blocking scalar parent survives a guarded loader and is restored for its next child") {
        val telemetry = CacheRecorder()
        val cache = BlockingKacheable(
            BlockingPartitionTestStore(),
            configs = mapOf("pages" to CacheConfig("pages", partition = CachePartitionPolicy.OnDemand())),
        )
        val pages = cacheKey("pages", returns<String>(), key = partitioned(key = keyPart<Int>("page")))
        val scalar = cacheKey("scalar", returns<String>(), key = exact(keyPart<Int>("id")))
        withBlockingTestSpan(telemetry) {
            cache.cache(scalar(1)) {
                cache.cache(pages(1)) { _, _ -> "page" }
                cache.cache(scalar(2)) { "child" }
            }
            cache.cache(scalar(3)) { "sibling" }
        }
        val starts = telemetry.operations
        assertEquals(listOf("scalar", "pages", "scalar", "scalar"), starts.map { it.cacheName })
        assertEquals(listOf(null, starts[0], starts[0], null), starts.map { it.parentOperation })
    }

    test("guarded blocking loaders retain the parent of nested ordinary cache calls") {
        val telemetry = CacheRecorder()
        val cache = BlockingKacheable(
            BlockingPartitionTestStore(),
            configs = mapOf("pages" to CacheConfig("pages", partition = CachePartitionPolicy.OnDemand())),
        )
        val pages = cacheKey("pages", returns<String>(), key = partitioned(key = keyPart<Int>("page")))
        val inner = cacheKey("inner", returns<String>(), key = exact(keyPart<Int>("id")))
        withBlockingTestSpan(telemetry) {
            cache.cache(pages(1)) { _, _ ->
                cache.cache(inner(1)) { "nested" }
            }
        }
        val parent = telemetry.operations.single { it.cacheName == "pages" }
        val child = telemetry.operations.single { it.cacheName == "inner" }
        assertEquals(parent, child.parent)
    }
}

private class PartitionTelemetryFixture {
    val telemetry = CacheRecorder()
    val store = PartitionTelemetryStore()
    val cache = Kacheable(store, configs = mapOf(
        "pages" to CacheConfig("pages", partition = CachePartitionPolicy.OnDemand(
            publication = CachePublication.IfAbsent, coordination = CacheCoordination.Partition,
        )),
    ))
    val pages = cacheKey("pages", returns<String>(), key = partitioned(
        partition = keyPart<String>("group"), key = enumerableKeyPart<Int>("page"),
    ))
    fun reads() = telemetry.events.filterIsInstance<CacheEvent.ReadCompleted>()
    fun writes() = telemetry.events.filterIsInstance<CacheEvent.WriteCompleted>()
}
