package com.github.dave08.kacheable

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/**
 * Binds a recorder for cache discovery. [bridge] supplies only extra telemetry elements
 * for runBlocking, from the current thread (null) or the snapshot's configured scope.
 * Never transfer the source job, dispatcher or unrelated request data.
 */
class ObservationBinding(
    val observer: Observer,
    internal val bridge: (CoroutineContext?) -> CoroutineContext = { EmptyCoroutineContext },
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ObservationBinding>
}

internal val localBinding = ThreadLocal<ObservationBinding>()

fun <T> withBlockingObservation(binding: ObservationBinding, block: () -> T): T {
    val previous = localBinding.get()
    localBinding.set(binding)
    return try { block() } finally {
        if (previous == null) localBinding.remove() else localBinding.set(previous)
    }
}
