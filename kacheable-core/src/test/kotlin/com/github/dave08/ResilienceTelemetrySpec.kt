package com.github.dave08

import com.github.dave08.kacheable.*
import com.github.dave08.kacheable.store.InMemoryKacheableStore
import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withTimeout

val ResilienceTelemetrySpec by testSuite {
    test("a caller timeout skips stale recovery and the scalar fallback") {
        val recorder = CacheRecorder()
        val cache = Kacheable(
            InMemoryKacheableStore(),
            defaultResilience = CacheResilienceConfig(staleOnTimeout = true),
        )
        val key = cacheKey("caller-timeout", returns<String>(), exact(keyPart<Int>("id")))
        var fallbacks = 0
        val policy = CacheMissPolicy.load {
            fallbacks++
            "fallback"
        }

        withTestSpan(recorder) {
            assertFailsWith<TimeoutCancellationException> {
                withTimeout(250.milliseconds) {
                    cache.cache(key(1), missPolicy = policy) { awaitCancellation() }
                }
            }
        }

        assertEquals(1, recorder.spans.count { it.descriptor is CacheStep.Load })
        val reads = recorder.events.filterIsInstance<CacheEvent.ReadCompleted>()
        assertEquals(listOf(CacheReadAttempt.Hot), reads.map { it.attempt })
        assertEquals(0, fallbacks)
    }

    test("a loader-local timeout still allows the scalar fallback") {
        val cache = Kacheable(InMemoryKacheableStore())
        val key = cacheKey("loader-timeout", returns<String>(), exact(keyPart<Int>("id")))
        val value = cache.cache(key(1), missPolicy = CacheMissPolicy.load { "fallback" }) {
            withTimeout(0L) { "late" }
        }
        assertEquals("fallback", value)
    }

    for (fallback in listOf(false, true)) {
        test("execution timeout reports the caller outcome with fallback=$fallback") {
            val recorder = CacheRecorder()
            val cache = Kacheable(
                InMemoryKacheableStore(),
                defaultResilience = CacheResilienceConfig(executionTimeout = 100.milliseconds),
            )
            val key = cacheKey("resilience", returns<String>(), exact(keyPart<Int>("id")))
            withTestSpan(recorder) {
                if (fallback) {
                    val result = cache.cache(key(1), missPolicy = CacheMissPolicy.load { "fallback" }) {
                        awaitCancellation()
                    }
                    assertEquals("fallback", result)
                } else {
                    assertFailsWith<CacheLoadTimeoutException> { cache.cache(key(1)) { awaitCancellation() } }
                }
            }
            val operation = recorder.operations.single()
            assertEquals(
                CacheEvent.ResilienceFailure(CacheResilienceStage.Execution, CacheResilienceResult.Timeout),
                operation.events.filterIsInstance<CacheEvent.ResilienceFailure>().single(),
            )
            assertEquals(if (fallback) CacheOutcome.FailureFallback else CacheOutcome.Failed, operation.outcome)
        }
    }
}
