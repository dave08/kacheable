@file:Suppress("UNUSED_PARAMETER")

package com.github.dave08.kacheable

import java.util.Collections
import java.util.IdentityHashMap
import java.util.UUID

/** Storage policy for an exact key whose result is never read from or written to a store. */
class NoStoragePolicy internal constructor(internal val coalesce: Boolean)

/**
 * Applies the normal load concurrency and execution limits without consulting a store.
 * By default every call runs its loader. With [coalesce] enabled, overlapping calls to the same
 * key declaration with the same scalar or list arguments can share an in-flight result. Lists are
 * snapshotted before the load. Values that cannot be snapshotted run without coalescing; use a
 * key-part projection for other complex values. Store-backed single-flight settings do not apply.
 */
fun noStorage(coalesce: Boolean = false): NoStoragePolicy = NoStoragePolicy(coalesce)

class LoadOnlyEntryRef<R> internal constructor(
    internal val name: String,
    internal val loadConcurrency: LoadConcurrencyGroup?,
    internal val flightKey: LoadOnlyFlightKey? = null,
    internal val start: CacheOperationDescriptor = CacheOperationDescriptor(name, CacheStorageKind.LoadOnly, loadConcurrency?.name),
)

internal data class LoadOnlyFlightKey(
    val declaration: Any,
    val arguments: List<List<Any?>>,
)

/** Runs the loader without storage, using the runtime's configured admission and execution limits. */
suspend fun <R> Kacheable.cache(ref: LoadOnlyEntryRef<R>, block: suspend () -> R): R = invoke(ref, block)

/** Defines a load-only key. The return declaration supplies the result type without resolving a codec. */
fun <R> cacheKey(
    name: String,
    returns: CacheResult<R>,
    key: ExactKeyShape0,
    storage: NoStoragePolicy,
    loadConcurrency: LoadConcurrencyGroup? = null,
): () -> LoadOnlyEntryRef<R> {
    val declaration = LoadOnlyDeclaration<R>(name, loadConcurrency, storage)
    return { declaration.entry { emptyList() } }
}

fun <R, P1> cacheKey(
    name: String,
    returns: CacheResult<R>,
    key: ExactKeyShape1<P1>,
    storage: NoStoragePolicy,
    loadConcurrency: LoadConcurrencyGroup? = null,
): (P1) -> LoadOnlyEntryRef<R> {
    val declaration = LoadOnlyDeclaration<R>(name, loadConcurrency, storage)
    return { p1 -> declaration.entry { listOf(key.key.encodePart(p1)) } }
}

fun <R, P1, P2> cacheKey(
    name: String,
    returns: CacheResult<R>,
    key: ExactKeyShape2<P1, P2>,
    storage: NoStoragePolicy,
    loadConcurrency: LoadConcurrencyGroup? = null,
): (P1, P2) -> LoadOnlyEntryRef<R> {
    val declaration = LoadOnlyDeclaration<R>(name, loadConcurrency, storage)
    return { p1, p2 -> declaration.entry { key.key.encodeParts(p1, p2) } }
}

fun <R, P1, P2, P3> cacheKey(
    name: String,
    returns: CacheResult<R>,
    key: ExactKeyShape3<P1, P2, P3>,
    storage: NoStoragePolicy,
    loadConcurrency: LoadConcurrencyGroup? = null,
): (P1, P2, P3) -> LoadOnlyEntryRef<R> {
    val declaration = LoadOnlyDeclaration<R>(name, loadConcurrency, storage)
    return { p1, p2, p3 -> declaration.entry { key.key.encodeParts(p1, p2, p3) } }
}

fun <R, P1, P2, P3, P4> cacheKey(
    name: String,
    returns: CacheResult<R>,
    key: ExactKeyShape4<P1, P2, P3, P4>,
    storage: NoStoragePolicy,
    loadConcurrency: LoadConcurrencyGroup? = null,
): (P1, P2, P3, P4) -> LoadOnlyEntryRef<R> {
    val declaration = LoadOnlyDeclaration<R>(name, loadConcurrency, storage)
    return { p1, p2, p3, p4 -> declaration.entry { key.key.encodeParts(p1, p2, p3, p4) } }
}

fun <R, P1, P2, P3, P4, P5> cacheKey(
    name: String,
    returns: CacheResult<R>,
    key: ExactKeyShape5<P1, P2, P3, P4, P5>,
    storage: NoStoragePolicy,
    loadConcurrency: LoadConcurrencyGroup? = null,
): (P1, P2, P3, P4, P5) -> LoadOnlyEntryRef<R> {
    val declaration = LoadOnlyDeclaration<R>(name, loadConcurrency, storage)
    return { p1, p2, p3, p4, p5 -> declaration.entry { key.key.encodeParts(p1, p2, p3, p4, p5) } }
}

fun <R, P1, P2, P3, P4, P5, P6> cacheKey(
    name: String,
    returns: CacheResult<R>,
    key: ExactKeyShape6<P1, P2, P3, P4, P5, P6>,
    storage: NoStoragePolicy,
    loadConcurrency: LoadConcurrencyGroup? = null,
): (P1, P2, P3, P4, P5, P6) -> LoadOnlyEntryRef<R> {
    val declaration = LoadOnlyDeclaration<R>(name, loadConcurrency, storage)
    return { p1, p2, p3, p4, p5, p6 -> declaration.entry { key.key.encodeParts(p1, p2, p3, p4, p5, p6) } }
}

private class LoadOnlyDeclaration<R>(
    name: String,
    loadConcurrency: LoadConcurrencyGroup?,
    val storage: NoStoragePolicy,
) {
    val unshared = LoadOnlyEntryRef<R>(name, loadConcurrency)

    inline fun entry(arguments: () -> List<CacheArgs>): LoadOnlyEntryRef<R> {
        if (!storage.coalesce) return unshared
        val segments = arguments().map { part ->
            part.toParamsArray().map { value ->
                val snapshot = snapshotSegment(value)
                if (snapshot === UnshareableSegment) return unshared
                snapshot
            }
        }
        return LoadOnlyEntryRef(
            unshared.name,
            unshared.loadConcurrency,
            LoadOnlyFlightKey(this, segments),
            unshared.start,
        )
    }
}


private object UnshareableSegment

private fun snapshotSegment(value: Any?, ancestors: MutableSet<List<*>>? = null): Any? {
    when (value) {
        null, is String, is Boolean, is Char,
        is Byte, is Short, is Int, is Long, is Float, is Double,
        is UByte, is UShort, is UInt, is ULong, is Enum<*>, is UUID -> return value
    }
    if (value !is List<*>) return UnshareableSegment

    val visited = ancestors ?: Collections.newSetFromMap(IdentityHashMap<List<*>, Boolean>())
    if (!visited.add(value)) return UnshareableSegment
    try {
        return value.map { element ->
            val snapshot = snapshotSegment(element, visited)
            if (snapshot === UnshareableSegment) return UnshareableSegment
            snapshot
        }
    } finally {
        visited.remove(value)
    }
}
