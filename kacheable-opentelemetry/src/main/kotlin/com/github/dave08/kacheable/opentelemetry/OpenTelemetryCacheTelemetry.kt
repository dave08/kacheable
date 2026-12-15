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
import com.github.dave08.kacheable.CacheTelemetry
import com.github.dave08.kacheable.CacheWaitReason
import com.github.dave08.kacheable.NoopCacheObservation
import io.opentelemetry.api.common.Attributes
import io.opentelemetry.api.common.AttributesBuilder
import io.opentelemetry.api.trace.Span
import io.opentelemetry.api.trace.SpanContext
import io.opentelemetry.context.Context
import io.opentelemetry.context.ContextKey

/**
 * Adds cache events to the recording span that owns the operation.
 *
 * [hitSummaryKey] lets an application aggregate routine hits in an existing OpenTelemetry
 * context. It owns the summary's scope and output. The adapter keeps load, wait, and failure
 * events on the span.
 */
class OpenTelemetryCacheTelemetry(
    private val hitSummaryKey: ContextKey<out CacheHitSummary>? = null,
) : CacheTelemetry {
    override fun begin(operation: CacheOperation): CacheObservation {
        val span = Span.current()
        if (!span.isRecording) return NoopCacheObservation

        val summary = hitSummaryKey?.let { Context.current().get(it) }
        return Observation(operation, span.spanContext, hitSummaryKey, summary)
    }

    private class Observation(
        private val operation: CacheOperation,
        private val owner: SpanContext,
        private val hitSummaryKey: ContextKey<out CacheHitSummary>?,
        private val summary: CacheHitSummary?,
    ) : CacheResilienceObservation {
        override fun loadWait(reason: CacheWaitReason, role: CacheLoadRole, durationNanos: Long) =
            event("cache.wait") {
                put("cache.duration_ns", durationNanos)
                put("cache.wait.reason", reason.name)
                put("cache.load.role", role.name)
            }

        override fun loaderCompleted(
            trigger: CacheLoadTrigger,
            execution: CacheExecution,
            result: CacheLoadResult,
            durationNanos: Long,
        ) {
            if (execution == CacheExecution.Background) return
            event("cache.load") {
                put("cache.duration_ns", durationNanos)
                put("cache.load.trigger", trigger.name)
                put("cache.result", result.name)
            }
        }

        override fun partitionConflict(attempt: Int, willRetry: Boolean) =
            event("cache.partition.conflict") {
                put("cache.partition.attempt", attempt.toLong())
                put("cache.partition.will_retry", willRetry)
            }

        override fun resilienceFailure(stage: CacheResilienceStage, result: CacheResilienceResult) =
            event("cache.resilience.failure") {
                put("cache.resilience.stage", stage.name)
                put("cache.result", result.name)
            }

        override fun complete(result: CacheOperationResult, durationNanos: Long) {
            val span = ownerSpan() ?: return
            if (result == CacheOperationResult.CachedValue &&
                summary != null && hitSummaryKey != null && Context.current().get(hitSummaryKey) === summary &&
                summary.recordHit(operation.cacheName, operation.storage.name, durationNanos)
            ) return
            addEvent(span, "cache.operation") {
                put("cache.duration_ns", durationNanos)
                put("cache.result", result.name)
            }
        }

        private fun ownerSpan(): Span? {
            val span = Span.current()
            // A detached loader can finish on an unrelated span or after the owner has ended.
            return span.takeIf { it.isRecording && it.spanContext == owner }
        }

        private inline fun event(name: String, attributes: AttributesBuilder.() -> Unit) {
            val span = ownerSpan() ?: return
            addEvent(span, name, attributes)
        }

        private inline fun addEvent(span: Span, name: String, attributes: AttributesBuilder.() -> Unit) {
            span.addEvent(name, Attributes.builder().apply {
                put("cache.name", operation.cacheName)
                put("cache.storage", operation.storage.name)
                operation.loadConcurrencyGroup?.let { put("cache.concurrency_group", it) }
                attributes()
            }.build())
        }
    }
}

/**
 * Receives a routine hit on its owning span. Return true to suppress the individual hit event.
 * A summary shared by child operations must support concurrent calls.
 */
fun interface CacheHitSummary {
    fun recordHit(cacheName: String, storage: String, durationNanos: Long): Boolean
}
