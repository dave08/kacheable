package com.github.dave08

import com.github.dave08.kacheable.*
import com.github.dave08.kacheable.blocking.BlockingKacheable
import com.github.dave08.kacheable.blocking.invoke
import com.github.dave08.kacheable.blocking.store.BlockingKacheableStore
import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.*
import kotlin.time.Duration

val StageTimingSpec by testSuite {
    test("blocking batch rejected at admission never records a loader") {
        val recorder = CacheRecorder()
        withBlockingTestSpan(recorder) {
            val cache = BlockingKacheable(InMemoryBlockingKacheableStore())
            val group = loadConcurrencyGroup("shared", LoadConcurrencyConfig(maxConcurrentLoads = 1, maxQueuedLoads = 0))
            val id = exact(keyPart<Int>("id"))
            val owner = cacheKey("owner", returns<String>(), id, loadConcurrency = group)
            val batch = cacheKey("batch", returns<String>(), id, loadConcurrency = group)

            cache(owner(1)) {
                assertFailsWith<CacheLoadRejectedException> {
                    cache(batch.many(1, 2)) { _, _ -> error("rejected loader ran") }
                }
                "value"
            }
            val steps = recorder.spans.filter { it.cacheName == "batch" }
            val wait = steps.single { it.descriptor is CacheStep.Wait }
            assertEquals(CacheWaitReason.ConcurrencyLimit, (wait.descriptor as CacheStep.Wait).reason)
            assertTrue(wait.finished)
            assertTrue(steps.none { it.descriptor is CacheStep.Load })
            assertEquals(CacheOutcome.Failed, recorder.operations.single { it.cacheName == "batch" }.outcome)
        }
    }

    test("failed blocking set writes are recorded and propagate the original exception") {
        val recorder = CacheRecorder()
        val failure = IllegalStateException("store failure")
        val store = object : BlockingKacheableStore by InMemoryBlockingKacheableStore() {
            override fun replaceSetMembership(
                member: String, membersKey: String, nonMembersKey: String, isMember: Boolean,
                expiry: Duration?, cacheFalse: Boolean,
            ) = throw failure

            override fun replaceClassifiedMembership(
                member: String, targetKey: String, candidateKeys: List<String>, expiry: Duration?,
            ) = throw failure
        }
        withBlockingTestSpan(recorder) {
            val cache = BlockingKacheable(store)
            val member = cacheKey("member", returns<Boolean>(), partitioned(key = keyPart<Int>("id")))
            val reaction = cacheKey("reaction", returns<SongLike>(), partitioned(keyPart<Int>("song"), keyPart<Int>("account")))
            assertSame(failure, assertFails { cache(member(1)) { true } })
            assertSame(failure, assertFails { cache(reaction(1, 2)) { SongLike.LIKE } })
            for (name in listOf("member", "reaction")) {
                val events = recorder.operations.single { it.cacheName == name }.events
                assertEquals(CacheWriteResult.Failed, events.filterIsInstance<CacheEvent.WriteCompleted>().single().result)
            }
        }
    }

    test("a skipped write records no storage latency") {
        val recorder = CacheRecorder()
        withBlockingTestSpan(recorder) {
            val cache = BlockingKacheable(InMemoryBlockingKacheableStore())
            val key = cacheKey("skip", returns<String>(), exact(keyPart<Int>("id")))
            cache(key(1), cacheIf = { false }) { "value" }
            val write = recorder.events.filterIsInstance<CacheEvent.WriteCompleted>().single()
            assertEquals(CacheWriteResult.Skipped, write.result)
            assertEquals(0L, write.durationNanos)
        }
    }

    test("a failed scalar read is recorded and does not invoke a loader") {
        val recorder = CacheRecorder()
        val failure = IllegalStateException("read failure")
        val store = object : BlockingKacheableStore by InMemoryBlockingKacheableStore() {
            override fun get(key: String): String? = throw failure
        }
        withBlockingTestSpan(recorder) {
            val cache = BlockingKacheable(store)
            val key = cacheKey("failed", returns<String>(), exact(keyPart<Int>("id")))
            assertSame(failure, assertFails { cache(key(1)) { error("loader ran") } })
            val stages = recorder.events
            assertEquals(CacheReadResult.Failed, stages.filterIsInstance<CacheEvent.ReadCompleted>().single().result)
            assertTrue(recorder.spans.none { it.descriptor is CacheStep.Load })
        }
    }
}
