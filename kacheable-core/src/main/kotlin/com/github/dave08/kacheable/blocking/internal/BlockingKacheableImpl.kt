package com.github.dave08.kacheable.blocking.internal

import com.github.dave08.kacheable.internal.enabled
import com.github.dave08.kacheable.CacheConfig
import com.github.dave08.kacheable.CacheEntryPartRef
import com.github.dave08.kacheable.CacheLoadContext
import com.github.dave08.kacheable.CacheMaintenanceOperation
import com.github.dave08.kacheable.CacheManyRef
import com.github.dave08.kacheable.CacheMissPolicy
import com.github.dave08.kacheable.CacheNamingStrategy
import com.github.dave08.kacheable.CacheRefreshPolicy
import com.github.dave08.kacheable.CacheResilienceConfig
import com.github.dave08.kacheable.CacheReturn
import com.github.dave08.kacheable.CacheStep
import com.github.dave08.kacheable.CacheStorage
import com.github.dave08.kacheable.CacheStorageKind
import com.github.dave08.kacheable.EnumMemberCacheReturn
import com.github.dave08.kacheable.KeyPart
import com.github.dave08.kacheable.LoadConcurrencySettings
import com.github.dave08.kacheable.PartitionCacheEntryRef
import com.github.dave08.kacheable.StoredCacheAllRef
import com.github.dave08.kacheable.StoredCacheEntryRef
import com.github.dave08.kacheable.StoredCachePartRef
import com.github.dave08.kacheable.blocking.BlockingCacheLoadContext
import com.github.dave08.kacheable.blocking.BlockingKacheable
import com.github.dave08.kacheable.blocking.BlockingPartitionCacheAccess
import com.github.dave08.kacheable.blocking.store.BlockingKacheableStore
import com.github.dave08.kacheable.blocking.store.BlockingVersionedHashOperations
import com.github.dave08.kacheable.internal.BlockingLoadConcurrencyCoordinator
import com.github.dave08.kacheable.internal.CacheLoadCoordinator
import com.github.dave08.kacheable.internal.CacheManyRuntime
import com.github.dave08.kacheable.internal.blockingObserver
import com.github.dave08.kacheable.internal.invalidationStart
import com.github.dave08.kacheable.internal.operationStart
import com.github.dave08.kacheable.internal.runBlockingObserved
import com.github.dave08.kacheable.internal.storage.BlockingTypedStorage
import com.github.dave08.kacheable.internal.storage.BlockingTypedStorages
import com.github.dave08.kacheable.internal.storage.hash.BlockingHashMapTypedStorage
import com.github.dave08.kacheable.internal.storage.hash.PartitionCacheRoutes
import com.github.dave08.kacheable.internal.storage.hash.PartitionLoaderAdmission
import com.github.dave08.kacheable.internal.storage.set.BlockingSetTypedStorage
import com.github.dave08.kacheable.internal.storage.string.BlockingStringTypedStorage
import com.github.dave08.kacheable.store.CacheCodec
import com.github.dave08.kacheable.store.cacheValueCodec
import com.github.dave08.kacheable.toTelemetryKind
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json

internal class BlockingKacheableImpl(
    private val storages: BlockingTypedStorages,
    private val jsonParser: Json,
    private val configs: Map<String, CacheConfig>,
    private val partitionRoutes: PartitionCacheRoutes,
    private val manyRuntime: CacheManyRuntime,
) : BlockingKacheable, BlockingPartitionCacheAccess {
    constructor(
        store: BlockingKacheableStore,
        configs: Map<String, CacheConfig>,
        namingStrategy: CacheNamingStrategy,
        jsonParser: Json,
        loadConcurrency: LoadConcurrencySettings,
    ) : this(
        store, configs, namingStrategy, jsonParser, BlockingLoadConcurrencyCoordinator(loadConcurrency),
    )

    private constructor(
        store: BlockingKacheableStore,
        configs: Map<String, CacheConfig>,
        namingStrategy: CacheNamingStrategy,
        jsonParser: Json,
        loadCoordinator: BlockingLoadConcurrencyCoordinator,
    ) : this(
        storages = createStorages(
            store,
            configs,
            namingStrategy,
            loadCoordinator,
        ),
        jsonParser = jsonParser,
        configs = configs,
        partitionRoutes = PartitionCacheRoutes.create(
            configs, { BlockingPartitionStoreBridge(store) }, namingStrategy,
            CacheLoadCoordinator(CacheResilienceConfig(), LoadConcurrencySettings(), applyBuildBudgets = false),
            blockingLoaderAdmission(loadCoordinator),
        ),
        manyRuntime = CacheManyRuntime(
            store = BlockingStoreBridge(store),
            // Ordinary blocking scalar calls do not apply coroutine resilience policies.
            configs = configs.mapValues { (_, config) -> config.copy(resilience = null) },
            naming = namingStrategy,
            coordinator = CacheLoadCoordinator(CacheResilienceConfig(), LoadConcurrencySettings(), applyBuildBudgets = false),
            snapshots = null,
            backgroundScope = { error("Blocking selected-entry loading does not run background work.") },
            loaderAdmission = blockingLoaderAdmission(loadCoordinator),
        ),
    )

    override fun <K, V, P : KeyPart<K>> invoke(
        ref: CacheManyRef<K, V, P>,
        cacheIf: (V) -> Boolean,
        block: (List<K>, BlockingCacheLoadContext<K, V, P>) -> Map<K, V>,
    ): Map<K, V> = runBlockingObserved {
        partitionRoutes.loadMany(ref, cacheIf) { keys, context ->
            block(keys, context.blocking())
        } ?: manyRuntime.load(
            ref = ref,
            missPolicy = CacheMissPolicy.load(),
            refreshPolicy = CacheRefreshPolicy.neverRefresh(),
            storeResultIf = cacheIf,
        ) { keys, context ->
            block(keys, context.blocking())
        }
    }

    override fun <K, V, P : KeyPart<K>> loadPartition(
        ref: PartitionCacheEntryRef<K, V, P>,
        cacheIf: (V) -> Boolean,
        block: (K, BlockingCacheLoadContext<K, V, P>) -> V,
    ): V = runBlockingObserved {
        partitionRoutes.load(ref, cacheIf) { key, context -> block(key, context.blocking()) }
    }

    override fun <K, V, P : KeyPart<K>> loadPartition(
        ref: PartitionCacheEntryRef<K, V, P>,
        cacheIf: (V) -> Boolean,
        block: () -> V,
    ): V = partitionRoutes.loadBlocking(ref, cacheIf, block) {
        invoke(ref.entryRef, ref.returnView, cacheIf, block)
    }

    override fun <R> invalidate(vararg keys: Pair<String, List<Any>>, block: () -> R): R {
        keys.forEach { (name, _) ->
            require(configs[name]?.partition == null) {
                "Generation-checked caches require typed whole-partition or whole-cache invalidation."
            }
        }
        if (keys.isEmpty()) return block()
        val parent = blockingObserver()
        if (!parent.enabled) {
            storages.string.invalidate(keys)
        } else {
            val names = keys.mapTo(linkedSetOf()) { it.first }
            val step = CacheStep.Maintenance(
                names.first(),
                CacheStorageKind.String,
                CacheMaintenanceOperation.InvalidateEntry,
                additionalNames = names.drop(1),
            )
            parent.blockingSpan(step) { storages.string.invalidate(keys) }
        }
        return block()
    }

    override fun invalidate(entryRef: StoredCacheEntryRef<*>) {
        require(configs[entryRef.name]?.partition == null) {
            "Generation-checked caches only support whole-partition or whole-cache invalidation."
        }
        fun delete() {
            @Suppress("UNCHECKED_CAST")
            (storages.any(entryRef.storage) as BlockingTypedStorage<CacheStorage>)
                .invalidate(entryRef as StoredCacheEntryRef<CacheStorage>)
        }

        val parent = blockingObserver()
        if (!parent.enabled) return delete()
        parent.blockingSpan(entryRef.invalidationStart) { delete() }
    }

    override fun invalidate(partRef: CacheEntryPartRef) {
        require(partRef.secondaryPatternPartArgs == null || configs[partRef.name]?.partition == null) {
            "Generation-checked caches only support whole-partition or whole-cache invalidation."
        }
        fun delete() {
            partitionRoutes.invalidateBlocking(partRef) {
                @Suppress("UNCHECKED_CAST")
                (storages.any(partRef.storage) as BlockingTypedStorage<CacheStorage>)
                    .invalidate(partRef as StoredCachePartRef<CacheStorage>)
            }
        }

        val parent = blockingObserver()
        if (!parent.enabled) return delete()
        val step = CacheStep.Maintenance(partRef.name, partRef.storage.toTelemetryKind(), CacheMaintenanceOperation.InvalidatePart)
        parent.blockingSpan(step) { delete() }
    }

    override fun invalidate(allRef: StoredCacheAllRef<*>) {
        fun delete() {
            partitionRoutes.invalidateBlocking(allRef) {
                @Suppress("UNCHECKED_CAST")
                (storages.any(allRef.storage) as BlockingTypedStorage<CacheStorage>)
                    .invalidate(allRef as StoredCacheAllRef<CacheStorage>)
            }
        }

        val parent = blockingObserver()
        if (!parent.enabled) return delete()
        val step = CacheStep.Maintenance(allRef.name, allRef.storage.toTelemetryKind(), CacheMaintenanceOperation.InvalidateAll)
        parent.blockingSpan(step) { delete() }
    }

    override fun <E : Any> invalidate(
        entryRef: StoredCacheEntryRef<CacheStorage.Set>,
        returnView: EnumMemberCacheReturn<E>,
    ) {
        val parent = blockingObserver()
        if (!parent.enabled) return storages.set.invalidate(entryRef, returnView)
        parent.blockingSpan(entryRef.invalidationStart) { storages.set.invalidate(entryRef, returnView) }
    }

    override fun <E : Any> invalidate(
        partRef: StoredCachePartRef<CacheStorage.Set>,
        returnView: EnumMemberCacheReturn<E>,
    ) {
        val parent = blockingObserver()
        if (!parent.enabled) return storages.set.invalidate(partRef, returnView)
        val step = CacheStep.Maintenance(partRef.name, partRef.storage.toTelemetryKind(), CacheMaintenanceOperation.InvalidatePart)
        parent.blockingSpan(step) { storages.set.invalidate(partRef, returnView) }
    }

    override fun <R> invoke(
        name: String,
        type: KSerializer<R>,
        vararg params: Any,
        cacheIf: (R) -> Boolean,
        block: () -> R
    ): R {
        require(configs[name]?.partition == null) {
            "Generation-checked caches require indexed/hash partition entry references."
        }
        return storages.string.invoke(
            name = name,
            codec = cacheValueCodec(type, jsonParser),
            params = params,
            saveResultIf = cacheIf,
            block = block,
        )
    }

    override fun <S : CacheStorage, R> invoke(
        entryRef: StoredCacheEntryRef<S>,
        returnView: CacheReturn<R, *>,
        cacheIf: (R) -> Boolean,
        block: () -> R,
    ): R {
        require(configs[entryRef.name]?.partition == null) {
            "Generation-checked caches require a typed partition entry reference."
        }
        @Suppress("UNCHECKED_CAST")
        val storage = storages.any(entryRef.storage) as BlockingTypedStorage<S>
        val observer = blockingObserver()
        if (!observer.enabled) return storage.invoke(entryRef, returnView, cacheIf, observer, block)
        return observer.blockingSpan(entryRef.operationStart) {
            storage.invoke(entryRef, returnView, cacheIf, it, block)
        }
    }

    override fun <R> invoke(
        name: String,
        codec: CacheCodec<R>,
        vararg params: Any,
        cacheIf: (R) -> Boolean,
        block: () -> R,
    ): R {
        require(configs[name]?.partition == null) {
            "Generation-checked caches require indexed/hash partition entry references."
        }
        return storages.string.invoke(
            name = name,
            codec = codec,
            params = params,
            saveResultIf = cacheIf,
            block = block,
        )
    }

    companion object {
        private fun createStorages(
            store: BlockingKacheableStore,
            configs: Map<String, CacheConfig>,
            namingStrategy: CacheNamingStrategy,
            loadCoordinator: BlockingLoadConcurrencyCoordinator,
        ): BlockingTypedStorages {
            configs.values.filter { it.partition != null }.forEach { config ->
                require(store is BlockingVersionedHashOperations) {
                    "Partition cache '${config.name}' requires a store that implements BlockingVersionedHashOperations."
                }
                require(config.resilience == null || config.resilience == CacheResilienceConfig()) {
                    "Partition cache '${config.name}' does not support coroutine resilience policies in the blocking runtime."
                }
            }
            return BlockingTypedStorages(
                string = BlockingStringTypedStorage(store, configs, namingStrategy, loadCoordinator),
                hashMap = BlockingHashMapTypedStorage(store, configs, namingStrategy, loadCoordinator),
                set = BlockingSetTypedStorage(store, configs, namingStrategy, loadCoordinator),
            )
        }
    }
}

private fun <K, V, P : KeyPart<K>> CacheLoadContext<K, V, P>.blocking(): BlockingCacheLoadContext<K, V, P> {
    val context = this
    return object : BlockingCacheLoadContext<K, V, P>() {
        override val keyPart: P get() = context.keyPart
        override fun entry(key: K) = runBlockingObserved { context.entry(key) }
        override fun entries(keys: Iterable<K>) = runBlockingObserved { context.entries(keys) }
        override fun enumerateEntries(codec: CacheCodec<K>) = runBlockingObserved { context.enumerateEntries(codec) }
        override fun enumerateKeys(codec: CacheCodec<K>) = runBlockingObserved { context.enumerateKeys(codec) }
    }
}

private fun blockingLoaderAdmission(
    loadCoordinator: BlockingLoadConcurrencyCoordinator,
): PartitionLoaderAdmission = PartitionLoaderAdmission { cacheName, group, observation, block ->
    loadCoordinator.withPermit(cacheName, group, observation) { runBlockingObserved { block() } }
}
