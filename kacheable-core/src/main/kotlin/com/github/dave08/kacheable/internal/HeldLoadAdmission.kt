package com.github.dave08.kacheable.internal

import com.github.dave08.kacheable.RecursiveCacheLoadException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext

/** A permit's lifetime, inherited by descendants only while they execute admitted work. */
internal class HeldLoadAdmission(private val identity: Any) {
    private val active = AtomicBoolean(true)

    suspend fun <R> withContext(block: suspend () -> R): R {
        val inherited = currentCoroutineContext()[HeldAdmissions]
        return withContext(HeldAdmissions(this, inherited)) { block() }
    }

    fun release(): Boolean = active.compareAndSet(true, false)

    companion object {
        suspend fun checkNotHeld(identity: Any, name: String) {
            var held = currentCoroutineContext()[HeldAdmissions]
            while (held != null) {
                if (held.admission.identity === identity && held.admission.active.get()) {
                    throw RecursiveCacheLoadException(
                        "Load concurrency '$name' cannot be acquired recursively by an admitted loader or its descendants.",
                    )
                }
                held = held.parent
            }
        }
    }

    private class HeldAdmissions(
        val admission: HeldLoadAdmission,
        val parent: HeldAdmissions?,
    ) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<HeldAdmissions>
    }
}
