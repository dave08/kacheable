package com.github.dave08.kacheable.opentelemetry

import com.github.dave08.kacheable.CacheExecution
import com.github.dave08.kacheable.CacheLoadResult
import com.github.dave08.kacheable.CacheLoadRole
import com.github.dave08.kacheable.CacheLoadTrigger
import com.github.dave08.kacheable.CacheObservation
import com.github.dave08.kacheable.CacheOperation
import com.github.dave08.kacheable.CacheOperationResult
import com.github.dave08.kacheable.CacheResilienceObservation
import com.github.dave08.kacheable.CacheResilienceResult
import com.github.dave08.kacheable.CacheResilienceStage
import com.github.dave08.kacheable.CacheStorageKind
import com.github.dave08.kacheable.CacheWaitReason
import com.github.dave08.kacheable.Kacheable
import com.github.dave08.kacheable.NoopCacheObservation
import com.github.dave08.kacheable.cache
import com.github.dave08.kacheable.store.InMemoryKacheableStore
import de.infix.testBalloon.framework.core.testSuite
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.api.trace.Span
import io.opentelemetry.api.trace.SpanContext
import io.opentelemetry.api.trace.TraceFlags
import io.opentelemetry.api.trace.TraceState
import io.opentelemetry.context.Context
import io.opentelemetry.context.ContextKey
import io.opentelemetry.extension.kotlin.asContextElement
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter
import io.opentelemetry.sdk.trace.SdkTracerProvider
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor
import kotlinx.coroutines.withContext
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

val OpenTelemetryCacheTelemetrySpec by testSuite {
    testFixture { CacheTracingFixture() } closeWith { close() } asContextForEach {
        test("exports cache wait, load, partition, resilience and operation events") {
            requestSpan("request") {
                val observation = telemetry.begin(operation)
                observation.loadWait(CacheWaitReason.ConcurrencyLimit, CacheLoadRole.Leader, 20)
                observation.loaderCompleted(CacheLoadTrigger.Miss, CacheExecution.Foreground, CacheLoadResult.Success, 30)
                observation.partitionConflict(attempt = 2, willRetry = true)
                assertIs<CacheResilienceObservation>(observation)
                    .resilienceFailure(CacheResilienceStage.Cleanup, CacheResilienceResult.Timeout)
                observation.complete(CacheOperationResult.Loaded, 60)
            }

            val events = exporter.finishedSpanItems.single().events
            assertEquals(
                listOf("cache.wait", "cache.load", "cache.partition.conflict", "cache.resilience.failure", "cache.operation"),
                events.map { it.name },
            )
            for (event in events) {
                assertEquals("songs", event.attributes[AttributeKey.stringKey("cache.name")])
                assertEquals("HashMap", event.attributes[AttributeKey.stringKey("cache.storage")])
                assertEquals("reporting", event.attributes[AttributeKey.stringKey("cache.concurrency_group")])
                assertFalse(event.attributes.toString().contains("private-request"))
            }
            assertEquals("ConcurrencyLimit", events[0].attributes[AttributeKey.stringKey("cache.wait.reason")])
            assertEquals("Leader", events[0].attributes[AttributeKey.stringKey("cache.load.role")])
            assertEquals(20L, events[0].attributes[AttributeKey.longKey("cache.duration_ns")])
            assertEquals("Miss", events[1].attributes[AttributeKey.stringKey("cache.load.trigger")])
            assertEquals("Success", events[1].attributes[AttributeKey.stringKey("cache.result")])
            assertEquals(2L, events[2].attributes[AttributeKey.longKey("cache.partition.attempt")])
            assertEquals(true, events[2].attributes[AttributeKey.booleanKey("cache.partition.will_retry")])
            assertEquals("Cleanup", events[3].attributes[AttributeKey.stringKey("cache.resilience.stage")])
            assertEquals("Timeout", events[3].attributes[AttributeKey.stringKey("cache.result")])
            assertEquals("Loaded", events[4].attributes[AttributeKey.stringKey("cache.result")])
        }

        test("cache miss and hit traces omit key arguments, cached values and correlation IDs") {
            val cache = Kacheable(
                InMemoryKacheableStore(),
                telemetry = telemetry,
                correlationProvider = { "private-request" },
            )
            val span = tracer.spanBuilder("request").startSpan()
            try {
                withContext(Context.current().with(span).asContextElement()) {
                    assertEquals("private-value", cache.cache("songs", "private-key") { "private-value" })
                    assertEquals("private-value", cache.cache<String>("songs", "private-key") { error("unexpected load") })
                }
            } finally {
                span.end()
            }

            val events = exporter.finishedSpanItems.single().events
            assertEquals(
                listOf("Loaded", "CachedValue"),
                events.filter { it.name == "cache.operation" }.map { it.attributes[AttributeKey.stringKey("cache.result")] },
            )
            assertTrue(events.all { !it.attributes.toString().contains("private-") })
        }

        test("returns the shared no-op observation outside a recording span") {
            assertSame(NoopCacheObservation, telemetry.begin(operation))
            val unsampled = Span.wrap(
                SpanContext.create(
                    "0123456789abcdef0123456789abcdef",
                    "0011223344556677",
                    TraceFlags.getDefault(),
                    TraceState.getDefault(),
                ),
            )
            unsampled.makeCurrent().use {
                assertSame(NoopCacheObservation, telemetry.begin(operation))
            }
            assertTrue(exporter.finishedSpanItems.isEmpty())
        }

        test("skips background loaders and callbacks after an owner change or span end") {
            lateinit var detached: CacheObservation
            requestSpan("request") { owner ->
                detached = telemetry.begin(operation)
                detached.loaderCompleted(CacheLoadTrigger.Refresh, CacheExecution.Background, CacheLoadResult.Success, 40)
                requestSpan("another-span") {
                    detached.loadWait(CacheWaitReason.ConcurrencyLimit, CacheLoadRole.Leader, 42)
                    assertIs<CacheResilienceObservation>(detached)
                        .resilienceFailure(CacheResilienceStage.Cleanup, CacheResilienceResult.Failure)
                    detached.complete(CacheOperationResult.BackgroundFallback, 50)
                }
                owner.end()
                detached.partitionConflict(1, false)
            }

            assertEquals(2, exporter.finishedSpanItems.size)
            assertTrue(exporter.finishedSpanItems.all { it.events.isEmpty() })
        }

        test("delegates routine hits to an active summary and traces failures individually") {
            val key = ContextKey.named<CacheHitSummary>("test.cache-summary")
            val summarizedTelemetry = OpenTelemetryCacheTelemetry(key)
            val hits = mutableListOf<Triple<String, String, Long>>()
            val summary = CacheHitSummary { cacheName, storage, durationNanos ->
                hits.add(Triple(cacheName, storage, durationNanos))
            }
            requestSpan("request") {
                Context.current().with(key, summary).makeCurrent().use {
                    summarizedTelemetry.begin(operation).complete(CacheOperationResult.CachedValue, 10)
                    summarizedTelemetry.begin(operation).complete(CacheOperationResult.Failed, 40)
                }
            }

            assertEquals(listOf(Triple("songs", "HashMap", 10L)), hits)
            val event = exporter.finishedSpanItems.single().events.single()
            assertEquals("cache.operation", event.name)
            assertEquals("Failed", event.attributes[AttributeKey.stringKey("cache.result")])
        }

        test("keeps hit events when the summary changes or declines them") {
            val key = ContextKey.named<CacheHitSummary>("test.cache-summary")
            val summarizedTelemetry = OpenTelemetryCacheTelemetry(key)
            var summaryCalls = 0
            val summary = CacheHitSummary { _, _, _ ->
                summaryCalls++
                false
            }
            requestSpan("request") {
                Context.current().with(key, summary).makeCurrent().use {
                    summarizedTelemetry.begin(operation).complete(CacheOperationResult.CachedValue, 10)
                    val detached = summarizedTelemetry.begin(operation)
                    val anotherSummary = CacheHitSummary { _, _, _ -> error("unexpected summary") }
                    Context.current().with(key, anotherSummary).makeCurrent().use {
                        detached.complete(CacheOperationResult.CachedValue, 30)
                    }
                }
            }

            assertEquals(1, summaryCalls)
            val events = exporter.finishedSpanItems.single().events
            assertEquals(listOf("cache.operation", "cache.operation"), events.map { it.name })
            assertEquals(listOf(10L, 30L), events.map { it.attributes[AttributeKey.longKey("cache.duration_ns")] })
        }
    }
}

private class CacheTracingFixture : AutoCloseable {
    val operation = CacheOperation(
        "songs",
        CacheStorageKind.HashMap,
        loadConcurrencyGroup = "reporting",
        correlationId = "private-request",
    )
    val telemetry = OpenTelemetryCacheTelemetry()
    val exporter = InMemorySpanExporter.create()
    private val provider = SdkTracerProvider.builder()
        .addSpanProcessor(SimpleSpanProcessor.create(exporter))
        .build()
    val tracer = provider.get("kacheable-telemetry-test")

    fun requestSpan(name: String, block: (Span) -> Unit) {
        val span = tracer.spanBuilder(name).startSpan()
        try {
            span.makeCurrent().use { block(span) }
        } finally {
            span.end()
        }
    }

    override fun close() = provider.close()
}
