package com.github.dave08

import com.github.dave08.kacheable.*
import com.github.dave08.kacheable.store.InMemoryKacheableStore
import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.awaitCancellation

val ResilienceTelemetrySpec by testSuite {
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
