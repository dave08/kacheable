package com.github.dave08.kacheable.internal

import com.github.dave08.kacheable.CacheMaintenanceOperation
import com.github.dave08.kacheable.CacheOperationDescriptor
import com.github.dave08.kacheable.CacheStep
import com.github.dave08.kacheable.Event
import com.github.dave08.kacheable.NoObservation
import com.github.dave08.kacheable.Observer
import com.github.dave08.kacheable.PlannedEntryRef
import com.github.dave08.kacheable.StoredCacheEntryRef
import com.github.dave08.kacheable.localBinding
import com.github.dave08.kacheable.ObservationBinding
import kotlin.coroutines.CoroutineContext
import com.github.dave08.kacheable.toTelemetryKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking

internal val Observer.enabled get() = this !== NoObservation
internal suspend fun currentObserver() = currentCoroutineContext()[ObservationBinding]?.observer ?: NoObservation
internal fun blockingObserver() = localBinding.get()?.observer ?: NoObservation

internal fun <T> runBlockingObserved(
    source: CoroutineContext? = null,
    block: suspend CoroutineScope.() -> T,
): T {
    val binding = if (source == null) localBinding.get() else source[ObservationBinding]
    if (binding == null) return runBlocking(block = block)
    return runBlocking(binding + binding.bridge(source) + localBinding.asContextElement(binding), block)
}

internal val StoredCacheEntryRef<*>.operationStart: CacheOperationDescriptor
    get() = if (this is PlannedEntryRef) plan.start
    else CacheOperationDescriptor(name, storage.toTelemetryKind(), loadConcurrency?.name)

internal val StoredCacheEntryRef<*>.invalidationStart: CacheStep.Maintenance
    get() = if (this is PlannedEntryRef) plan.invalidate
    else CacheStep.Maintenance(name, storage.toTelemetryKind(), CacheMaintenanceOperation.InvalidateEntry)

internal inline fun Observer.event(value: () -> Event) {
    if (enabled) event(value())
}

internal fun elapsedSince(start: Long) = (System.nanoTime() - start).coerceAtLeast(0L)
