package com.github.dave08.kacheable.internal.storage

import com.github.dave08.kacheable.CacheReturn
import com.github.dave08.kacheable.CacheStorage
import com.github.dave08.kacheable.Observer
import com.github.dave08.kacheable.StoredCacheAllRef
import com.github.dave08.kacheable.StoredCacheEntryRef
import com.github.dave08.kacheable.StoredCachePartRef
import com.github.dave08.kacheable.internal.storage.hash.BlockingHashMapTypedStorage
import com.github.dave08.kacheable.internal.storage.set.BlockingSetTypedStorage
import com.github.dave08.kacheable.internal.storage.string.BlockingStringTypedStorage

internal interface BlockingTypedStorage<S : CacheStorage> {
    val storage: S

    fun invalidate(entryRef: StoredCacheEntryRef<S>)

    fun invalidate(partRef: StoredCachePartRef<S>)

    fun invalidate(allRef: StoredCacheAllRef<S>)

    fun <R> invoke(
        entryRef: StoredCacheEntryRef<S>,
        returnView: CacheReturn<R, *>,
        saveResultIf: (R) -> Boolean,
        observation: Observer,
        block: () -> R,
    ): R
}

internal data class BlockingTypedStorages(
    val string: BlockingStringTypedStorage,
    val hashMap: BlockingHashMapTypedStorage,
    val set: BlockingSetTypedStorage,
) {
    fun any(storage: CacheStorage): BlockingTypedStorage<out CacheStorage> = when (storage) {
        CacheStorage.String -> string
        CacheStorage.HashMap -> hashMap
        CacheStorage.Set -> set
    }
}
