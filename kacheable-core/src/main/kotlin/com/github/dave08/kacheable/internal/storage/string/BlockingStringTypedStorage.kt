package com.github.dave08.kacheable.internal.storage.string

import com.github.dave08.kacheable.internal.enabled
import com.github.dave08.kacheable.CacheConfig
import com.github.dave08.kacheable.CacheNamingStrategy
import com.github.dave08.kacheable.CacheOperationDescriptor
import com.github.dave08.kacheable.CacheReturn
import com.github.dave08.kacheable.CacheStorage
import com.github.dave08.kacheable.CacheStorageKind
import com.github.dave08.kacheable.Observer
import com.github.dave08.kacheable.StoredCacheAllRef
import com.github.dave08.kacheable.StoredCacheEntryRef
import com.github.dave08.kacheable.StoredCachePartRef
import com.github.dave08.kacheable.blocking.store.BlockingKacheableStore
import com.github.dave08.kacheable.internal.BlockingLoadConcurrencyCoordinator
import com.github.dave08.kacheable.internal.blockingObserver
import com.github.dave08.kacheable.internal.storage.BlockingTypedStorage
import com.github.dave08.kacheable.internal.storage.CacheEntryNamer
import com.github.dave08.kacheable.internal.storage.delete
import com.github.dave08.kacheable.internal.storage.invokeAtAddress
import com.github.dave08.kacheable.store.CacheCodec

internal class BlockingStringTypedStorage(
    private val store: BlockingKacheableStore,
    private val configs: Map<String, CacheConfig>,
    namingStrategy: CacheNamingStrategy,
    private val loadCoordinator: BlockingLoadConcurrencyCoordinator,
) : BlockingTypedStorage<CacheStorage.String> {
    override val storage: CacheStorage.String = CacheStorage.String
    private val entryNamer = CacheEntryNamer(namingStrategy)

    override fun invalidate(entryRef: StoredCacheEntryRef<CacheStorage.String>) {
        StringStorageStrategy.invalidate(store, entryNamer, entryRef.name, entryRef.cacheArgs, null) {}
    }

    override fun invalidate(partRef: StoredCachePartRef<CacheStorage.String>) {
        StringStorageStrategy.invalidate(store, entryNamer, partRef.name, partRef.cacheArgs, partRef.secondaryPatternPartArgs) {}
    }

    override fun invalidate(allRef: StoredCacheAllRef<CacheStorage.String>) {
        StringStorageStrategy.invalidateAll(store, entryNamer, allRef)
    }

    override fun <R> invoke(
        entryRef: StoredCacheEntryRef<CacheStorage.String>,
        returnView: CacheReturn<R, *>,
        saveResultIf: (R) -> Boolean,
        observation: Observer,
        block: () -> R,
    ): R = store.invokeAtAddress(
        entryName = StringStorageStrategy.storeEntryName(entryNamer.nameEntry(entryRef.name, entryRef.cacheArgs)),
        cacheName = entryRef.name,
        configs = configs,
        loadCoordinator = loadCoordinator,
        loadConcurrency = entryRef.loadConcurrency,
        returnView = returnView,
        saveResultIf = saveResultIf,
        observation = observation,
        block = block,
    )

    fun <R> invoke(
        name: String,
        codec: CacheCodec<R>,
        params: Array<out Any?>,
        saveResultIf: (R) -> Boolean,
        block: () -> R,
    ): R {
        fun execute(observation: Observer): R = store.invokeAtAddress(
            entryName = StringStorageStrategy.storeEntryName(entryNamer.nameEntry(name, params)),
            cacheName = name,
            configs = configs,
            loadCoordinator = loadCoordinator,
            loadConcurrency = null,
            codec = codec,
            saveResultIf = saveResultIf,
            observation = observation,
            block = block,
        )

        val observer = blockingObserver()
        if (!observer.enabled) return execute(observer)
        return observer.blockingSpan(CacheOperationDescriptor(name, CacheStorageKind.String)) { execute(it) }
    }

    fun invalidate(keys: Array<out Pair<String, List<Any>>>) {
        keys.forEach { (name, params) ->
            store.delete(StringStorageStrategy.storeEntryName(entryNamer.nameEntry(name, params.toTypedArray())).key)
        }
    }
}
