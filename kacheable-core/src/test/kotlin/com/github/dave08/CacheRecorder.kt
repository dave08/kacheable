package com.github.dave08

import com.github.dave08.kacheable.*
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/** One per test. Keep raw SPI calls for assertions, never the cache payload. */
internal class CacheRecorder(
    private val onStart: (Scope) -> Unit = {},
    private val onEnd: (Scope) -> Unit = {},
) {
    val spans = CopyOnWriteArrayList<Scope>()
    val operations get() = spans.filter { it.descriptor is CacheOperationDescriptor }
    val events get() = spans.flatMap { it.events }

    fun binding(requestId: String? = null) = ObservationBinding(Scope(null, null, requestId))

    inner class Scope(
        val descriptor: SpanDescriptor?,
        val parent: Scope?,
        val requestId: String?,
    ) : Observer {
        val events = CopyOnWriteArrayList<Event>()
        val operation: CacheOperationDescriptor? = descriptor as? CacheOperationDescriptor ?: parent?.operation
        val cacheName get() = checkNotNull(operation).cacheName
        val parentOperation get() = parent?.takeIf { it.descriptor is CacheOperationDescriptor }
        @Volatile var durationNanos: Long? = null
            private set
        val finished get() = durationNanos != null
        var failure: Throwable? = null
            private set
        var skipped = false
            private set
        val outcome get() = events.filterIsInstance<CacheOutcome>().lastOrNull().completedWith(failure)

        override fun event(event: Event) {
            events.add(event)
        }

        override suspend fun <T> span(descriptor: SpanDescriptor, block: SpanBody<T>): T {
            if (!currentCoroutineContext().isActive) return block(NoObservation)
            return record(descriptor) { child ->
                if (descriptor is CacheOperationDescriptor || descriptor is CacheStep.Background) {
                    val binding = ObservationBinding(child)
                    withContext(binding + localBinding.asContextElement(binding)) { block(child) }
                } else block(child)
            }
        }

        override fun <T> blockingSpan(descriptor: SpanDescriptor, block: (Observer) -> T): T =
            record(descriptor) { child ->
                if (descriptor is CacheOperationDescriptor) {
                    withBlockingObservation(ObservationBinding(child)) { block(child) }
                } else block(child)
            }

        private inline fun <T> record(step: SpanDescriptor, block: (Scope) -> T): T {
            val child = Scope(step, this, requestId)
            spans.add(child)
            onStart(child)
            val started = System.nanoTime()
            try {
                return block(child).also { if (step is CacheStep.Maintenance) child.skipped = it == false }
            } catch (failure: Throwable) {
                child.failure = failure
                throw failure
            } finally {
                child.durationNanos = System.nanoTime() - started
                onEnd(child)
            }
        }
    }
}

internal fun onWaitStarted(reason: CacheWaitReason? = null, signal: (cacheName: String) -> Unit) =
    CacheRecorder(onStart = { scope ->
        val wait = scope.descriptor as? CacheStep.Wait
        if (wait != null && (reason == null || reason == wait.reason)) signal(scope.cacheName)
    })

internal suspend fun <R> withTestSpan(
    recorder: CacheRecorder,
    requestId: String? = null,
    block: suspend CoroutineScope.() -> R,
): R = withContext(recorder.binding(requestId), block)

internal fun <R> withBlockingTestSpan(recorder: CacheRecorder, block: () -> R): R =
    withBlockingObservation(recorder.binding(), block)
