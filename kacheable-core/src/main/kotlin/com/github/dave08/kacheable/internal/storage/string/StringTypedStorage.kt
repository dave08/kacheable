package com.github.dave08.kacheable.internal.storage.string

import com.github.dave08.kacheable.internal.enabled
import com.github.dave08.kacheable.CacheConfig
import com.github.dave08.kacheable.CacheMissPolicy
import com.github.dave08.kacheable.CacheNamingStrategy
import com.github.dave08.kacheable.CacheOperationDescriptor
import com.github.dave08.kacheable.CacheRefreshPolicy
import com.github.dave08.kacheable.CacheReturn
import com.github.dave08.kacheable.CacheStorage
import com.github.dave08.kacheable.CacheStorageKind
import com.github.dave08.kacheable.Observer
import com.github.dave08.kacheable.StoredCacheAllRef
import com.github.dave08.kacheable.StoredCacheEntryRef
import com.github.dave08.kacheable.StoredCachePartRef
import com.github.dave08.kacheable.internal.CacheLoadCoordinator
import com.github.dave08.kacheable.internal.currentObserver
import com.github.dave08.kacheable.internal.snapshot.CacheSnapshotCoordinator
import com.github.dave08.kacheable.internal.storage.CacheEntryNamer
import com.github.dave08.kacheable.internal.storage.TypedStorage
import com.github.dave08.kacheable.internal.storage.delete
import com.github.dave08.kacheable.internal.storage.invokeAtAddress
import com.github.dave08.kacheable.store.CacheCodec
import com.github.dave08.kacheable.store.KacheableStore
import kotlinx.coroutines.CoroutineScope

internal class StringTypedStorage(
    private val store: KacheableStore,
    private val configs: Map<String, CacheConfig>,
    private val loadCoordinator: CacheLoadCoordinator,
    namingStrategy: CacheNamingStrategy,
    private val snapshotCoordinator: CacheSnapshotCoordinator?,
    private val backgroundScope: () -> CoroutineScope,
) : TypedStorage<CacheStorage.String> {
    override val storage: CacheStorage.String = CacheStorage.String
    private val entryNamer = CacheEntryNamer(namingStrategy)

    override suspend fun invalidate(entryRef: StoredCacheEntryRef<CacheStorage.String>) {
        StringStorageStrategy.invalidate(store, entryNamer, entryRef.name, entryRef.cacheArgs, null) {}
    }

    override suspend fun invalidate(partRef: StoredCachePartRef<CacheStorage.String>) {
        StringStorageStrategy.invalidate(
            store,
            entryNamer,
            partRef.name,
            partRef.cacheArgs,
            partRef.secondaryPatternPartArgs,
        ) {}
    }

    override suspend fun invalidate(allRef: StoredCacheAllRef<CacheStorage.String>) {
        StringStorageStrategy.invalidateAll(store, entryNamer, allRef)
    }

    override suspend fun <R> invoke(
        entryRef: StoredCacheEntryRef<CacheStorage.String>,
        returnView: CacheReturn<R, *>,
        missPolicy: CacheMissPolicy<R>,
        refreshPolicy: CacheRefreshPolicy<R>,
        storeResultIf: (R) -> Boolean,
        observation: Observer,
        block: suspend (previous: R?) -> R,
    ): R = store.invokeAtAddress(
        entryName = StringStorageStrategy.storeEntryName(entryNamer.nameEntry(entryRef.name, entryRef.cacheArgs)),
        cacheName = entryRef.name,
        configs = configs,
        loadCoordinator = loadCoordinator,
        loadConcurrency = entryRef.loadConcurrency,
        snapshotCoordinator = snapshotCoordinator,
        backgroundScope = backgroundScope,
        returnView = returnView,
        missPolicy = missPolicy,
        refreshPolicy = refreshPolicy,
        storeResultIf = storeResultIf,
        observation = observation,
        block = block,
    )

    suspend fun <R> invoke(
        name: String,
        codec: CacheCodec<R>,
        params: Array<out Any?>,
        saveResultIf: (R) -> Boolean,
        block: suspend () -> R,
    ): R {
        suspend fun execute(observation: Observer): R = store.invokeAtAddress(
            entryName = StringStorageStrategy.storeEntryName(entryNamer.nameEntry(name, params)),
            cacheName = name,
            configs = configs,
            loadCoordinator = loadCoordinator,
            loadConcurrency = null,
            snapshotCoordinator = snapshotCoordinator,
            backgroundScope = backgroundScope,
            codec = codec,
            missPolicy = CacheMissPolicy.load(),
            refreshPolicy = CacheRefreshPolicy.neverRefresh(),
            storeResultIf = saveResultIf,
            observation = observation,
        ) { block() }

        val observer = currentObserver()
        if (!observer.enabled) return execute(observer)
        return observer.span(CacheOperationDescriptor(name, CacheStorageKind.String)) { execute(it) }
    }

    suspend fun invalidate(keys: Array<out Pair<String, List<Any>>>) {
        keys.forEach { (name, params) ->
            store.delete(StringStorageStrategy.storeEntryName(entryNamer.nameEntry(name, params.toTypedArray())).key)
        }
    }
}
