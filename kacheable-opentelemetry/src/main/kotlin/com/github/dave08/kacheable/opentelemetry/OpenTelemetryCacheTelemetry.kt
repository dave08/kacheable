package com.github.dave08.kacheable.opentelemetry

import com.github.dave08.kacheable.*
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.api.common.Attributes
import io.opentelemetry.api.common.AttributesBuilder
import io.opentelemetry.api.trace.Span
import io.opentelemetry.api.trace.SpanContext
import io.opentelemetry.api.trace.StatusCode
import io.opentelemetry.api.trace.Tracer
import io.opentelemetry.context.Context
import io.opentelemetry.context.ContextKey
import io.opentelemetry.extension.kotlin.asContextElement
import io.opentelemetry.extension.kotlin.getOpenTelemetryContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/**
 * Reuse one [binding] across requests, alongside the active Java context's asContextElement().
 * [decorate] wraps the observer once at construction, including for nested calls in detached work.
 * For example, pass a Micrometer recorder's wrap method to collect metrics alongside traces.
 * Event mode uses the active OpenTelemetry span. A tracer enables scoped child spans.
 */
class OpenTelemetryCacheTelemetry(
    val tracer: Tracer? = null,
    private val hitSummaryKey: ContextKey<out CacheHitSummary>? = null,
    decorate: (Observer) -> Observer = { it },
) {
    private val root = Node()
    val binding = ObservationBinding(decorate(root)) { caller ->
        (caller?.getOpenTelemetryContext() ?: Context.current()).asContextElement()
    }

    fun <T> blocking(block: () -> T): T = withBlockingObservation(binding, block)

    // A queued job may retain this object. Keep only the immutable trace ID carrier,
    // never a request Context, recording span, summary or business result.
    private inner class Node(
        val operation: CacheOperationDescriptor? = null,
        val owner: SpanContext? = null,
        val step: CacheStep? = null,
    ) : Observer {
        private val started = if (step is CacheStep.Live || tracer == null) System.nanoTime() else 0L
        private var decision: CacheOutcome? = null
        private var incomplete = false

        override suspend fun <T> span(descriptor: SpanDescriptor, block: SpanBody<T>): T {
            if (!currentCoroutineContext().isActive) return block(root)
            val detached = descriptor is CacheStep.Background
            if (detached || (tracer != null && descriptor is CacheOperationDescriptor)) {
                return activate(descriptor, detached, block)
            }
            val node = begin(descriptor)
            return if (node === root) block(root) else node.observe(block)
        }

        private suspend fun <T> activate(descriptor: SpanDescriptor, detached: Boolean, block: SpanBody<T>): T {
            val base = if (detached) Context.root() else Context.current()
            val child = startChild(descriptor, base)
            if (child == null && !detached) return block(root)
            try {
                val context = if (child == null) base else safely { base.with(child) } ?: base
                val installed = if (detached) binding + context.asContextElement() else context.asContextElement()
                return withContext(installed) { begin(descriptor, child).observe { block(it) } }
            } finally {
                safely { child?.end() }
            }
        }

        override fun <T> blockingSpan(descriptor: SpanDescriptor, block: (Observer) -> T): T {
            if (tracer == null || descriptor !is CacheOperationDescriptor) return begin(descriptor).observe(block)
            val child = startChild(descriptor, Context.current()) ?: return block(root)
            try {
                val scope = safely { child.makeCurrent() } ?: return block(root)
                return try { begin(descriptor, child).observe(block) } finally { safely { scope.close() } }
            } finally {
                safely { child.end() }
            }
        }

        private fun startChild(descriptor: SpanDescriptor, base: Context): Span? = safely {
            val driver = tracer ?: return@safely null
            val detached = descriptor is CacheStep.Background
            val op = (descriptor as? CacheOperationDescriptor) ?: operation ?: return@safely null
            val parent = if (detached) {
                base.with(Span.wrap(owner ?: return@safely null))
            } else base
            if (!Span.fromContext(parent).spanContext.isValid) return@safely null
            val builder = driver.spanBuilder(if (detached) "cache.background" else "cache.operation")
                .setParent(parent).setAllAttributes(op.attributes().build())
            if (descriptor is CacheStep.Background) builder.setAttribute(CACHE_LOAD_TRIGGER, descriptor.trigger.name)
            val borrowed = Span.fromContext(parent)
            builder.startSpan().takeUnless { it === borrowed }
        }

        private fun begin(descriptor: SpanDescriptor, owned: Span? = null): Node = when (descriptor) {
            is CacheOperationDescriptor, is CacheStep.Background -> safely {
                val active = Span.current()
                // Child mode may classify only the span opened and installed for this operation.
                if (tracer != null && active !== owned) return@safely root
                if (tracer == null && !active.isRecording) return@safely root
                val id = active.spanContext.takeIf { it.isValid } ?: return@safely root
                if (descriptor is CacheOperationDescriptor) Node(descriptor, id) else Node(operation, id, descriptor as CacheStep)
            } ?: root
            is CacheStep.Live -> if (operation == null) root else Node(operation, owner, descriptor)
            is CacheStep.Maintenance -> root
        }

        // Keep span's routing branches free of the continuation needed for finish().
        private suspend fun <T> observe(block: SpanBody<T>): T = observe(body = { block(it) })

        private inline fun <T> observe(body: (Observer) -> T): T {
            val result = try {
                body(this)
            } catch (failure: Throwable) {
                safely { finish(failure) }
                throw failure
            }
            safely { finish(null) }
            return result
        }

        private fun recordingSpan(): Span? = Span.current().takeIf { it.isRecording && it.spanContext == owner }

        override fun event(event: Event) {
            val op = operation ?: return
            when (event) {
                is CacheOutcome -> decision = event
                LoadIncomplete -> incomplete = true
                is CacheEvent -> safely { op.record(event, ::recordingSpan) }
            }
        }

        private fun finish(failure: Throwable?) {
            val op = operation ?: return
            val span = recordingSpan() ?: return
            when (step) {
                is CacheStep.Load -> op.event(span, "cache.load") {
                    put(CACHE_DURATION_NS, elapsed())
                    put(CACHE_LOAD_TRIGGER, step.trigger.name)
                    put(CACHE_RESULT, step.result(failure, incomplete).name)
                }
                is CacheStep.Wait -> op.event(span, "cache.wait") {
                    put(CACHE_DURATION_NS, elapsed())
                    put(CACHE_WAIT_REASON, step.reason.name)
                    put(CACHE_LOAD_ROLE, step.role.name)
                }
                is CacheStep.Background -> if (failure != null && failure !is CancellationException) span.setStatus(StatusCode.ERROR)
                is CacheStep.Maintenance -> Unit
                null -> {
                    val result = decision.completedWith(failure) ?: return
                    if (tracer != null) {
                        span.setAttribute(CACHE_RESULT, result.name)
                        if (result == CacheOutcome.Failed) span.setStatus(StatusCode.ERROR)
                        return
                    }
                    val duration = elapsed()
                    if (hitSummaryKey != null && result == CacheOutcome.CachedValue &&
                        safely { Context.current().get(hitSummaryKey)?.recordHit(op.cacheName, op.storage.name, duration) } == true
                    ) return
                    op.event(span, "cache.operation") {
                        put(CACHE_DURATION_NS, duration)
                        put(CACHE_RESULT, result.name)
                    }
                }
            }
        }

        private fun elapsed() = (System.nanoTime() - started).coerceAtLeast(0)
    }
}

private inline fun <T> safely(action: () -> T): T? = try {
    action()
} catch (failure: Throwable) {
    if (failure is VirtualMachineError || failure is ThreadDeath || failure is LinkageError) throw failure
    null
}

// Reuse typed keys across events. The String overload builds a new key for every attribute.
private val CACHE_CONCURRENCY_GROUP = AttributeKey.stringKey("cache.concurrency_group")
private val CACHE_DURATION_NS = AttributeKey.longKey("cache.duration_ns")
private val CACHE_LOAD_ROLE = AttributeKey.stringKey("cache.load.role")
private val CACHE_LOAD_TRIGGER = AttributeKey.stringKey("cache.load.trigger")
private val CACHE_NAME = AttributeKey.stringKey("cache.name")
private val CACHE_PARTITION_ATTEMPT = AttributeKey.longKey("cache.partition.attempt")
private val CACHE_PARTITION_WILL_RETRY = AttributeKey.booleanKey("cache.partition.will_retry")
private val CACHE_RESILIENCE_STAGE = AttributeKey.stringKey("cache.resilience.stage")
private val CACHE_RESULT = AttributeKey.stringKey("cache.result")
private val CACHE_STORAGE = AttributeKey.stringKey("cache.storage")
private val CACHE_WAIT_REASON = AttributeKey.stringKey("cache.wait.reason")

private fun CacheOperationDescriptor.attributes(): AttributesBuilder = Attributes.builder().apply {
    put(CACHE_NAME, cacheName)
    put(CACHE_STORAGE, storage.name)
    loadConcurrencyGroup?.let { put(CACHE_CONCURRENCY_GROUP, it) }
}

private inline fun CacheOperationDescriptor.event(span: Span, name: String, attributes: AttributesBuilder.() -> Unit) {
    span.addEvent(name, this.attributes().apply(attributes).build())
}

// Resolve the owner only for an event we actually export, even in mixed composites.
private inline fun CacheOperationDescriptor.record(stage: CacheEvent, owner: () -> Span?) {
    when (stage) {
        is CacheEvent.WaitCompleted -> event(owner() ?: return, "cache.wait") {
            put(CACHE_DURATION_NS, stage.durationNanos)
            put(CACHE_WAIT_REASON, stage.reason.name)
            put(CACHE_LOAD_ROLE, stage.role.name)
        }
        is CacheEvent.PartitionConflict -> event(owner() ?: return, "cache.partition.conflict") {
            put(CACHE_PARTITION_ATTEMPT, stage.attempt.toLong())
            put(CACHE_PARTITION_WILL_RETRY, stage.willRetry)
        }
        is CacheEvent.ResilienceFailure -> event(owner() ?: return, "cache.resilience.failure") {
            put(CACHE_RESILIENCE_STAGE, stage.stage.name)
            put(CACHE_RESULT, stage.result.name)
        }
        else -> Unit
    }
}

/**
 * Receives a routine hit on its owning span. Return true to suppress the individual hit event.
 * A summary shared by child operations must support concurrent calls.
 */
fun interface CacheHitSummary {
    fun recordHit(cacheName: String, storage: String, durationNanos: Long): Boolean
}
