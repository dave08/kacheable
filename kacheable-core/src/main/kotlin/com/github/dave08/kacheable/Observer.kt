package com.github.dave08.kacheable

sealed interface SpanDescriptor
sealed interface Event

fun interface SpanBody<T> {
    suspend operator fun invoke(observer: Observer): T
}

/**
 * Trusted scopes invoke the body once unless cancellation prevents entry. Isolate recorder
 * failures and never retry the body. Preserve the body's result, failure, dispatcher and
 * cancellation. Do not export successful cache values.
 * A [CacheStep.Background] body runs in a worker. Use the captured operation as parent,
 * even when it has ended. Keep the work linked to the worker's cancellation.
 */
interface Observer {
    suspend fun <T> span(descriptor: SpanDescriptor, block: SpanBody<T>): T
    fun <T> blockingSpan(descriptor: SpanDescriptor, block: (Observer) -> T): T
    fun event(event: Event)
}

internal object NoObservation : Observer {
    override suspend fun <T> span(descriptor: SpanDescriptor, block: SpanBody<T>) = block(this)
    override fun <T> blockingSpan(descriptor: SpanDescriptor, block: (Observer) -> T) = block(this)
    override fun event(event: Event) {}
}
