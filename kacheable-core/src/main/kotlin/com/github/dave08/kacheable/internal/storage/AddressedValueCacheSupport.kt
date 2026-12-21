package com.github.dave08.kacheable.internal.storage

import com.github.dave08.kacheable.CacheConfig
import com.github.dave08.kacheable.CacheExecution
import com.github.dave08.kacheable.CacheLoadTrigger
import com.github.dave08.kacheable.CacheMissPolicy
import com.github.dave08.kacheable.CacheOutcome
import com.github.dave08.kacheable.CacheReadAttempt
import com.github.dave08.kacheable.CacheRefreshPolicy
import com.github.dave08.kacheable.CacheReturn
import com.github.dave08.kacheable.ExpiryType
import com.github.dave08.kacheable.LoadConcurrencyGroup
import com.github.dave08.kacheable.Observer
import com.github.dave08.kacheable.blocking.store.BlockingKacheableStore
import com.github.dave08.kacheable.internal.BlockingLoadConcurrencyCoordinator
import com.github.dave08.kacheable.internal.CacheLoadCoordinator
import com.github.dave08.kacheable.internal.CacheResultPolicy
import com.github.dave08.kacheable.internal.StorageWrite
import com.github.dave08.kacheable.internal.loaderStart
import com.github.dave08.kacheable.internal.readStart
import com.github.dave08.kacheable.internal.snapshot.CacheSnapshotCoordinator
import com.github.dave08.kacheable.internal.timedEvent
import com.github.dave08.kacheable.internal.writeSkipped
import com.github.dave08.kacheable.store.CacheCodec
import com.github.dave08.kacheable.store.KacheableStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal suspend fun <R> KacheableStore.invokeAtAddress(
    entryName: StoreEntryName,
    cacheName: String,
    configs: Map<String, CacheConfig>,
    loadCoordinator: CacheLoadCoordinator,
    loadConcurrency: LoadConcurrencyGroup?,
    snapshotCoordinator: CacheSnapshotCoordinator?,
    backgroundScope: () -> CoroutineScope,
    codec: CacheCodec<R>,
    missPolicy: CacheMissPolicy<R>,
    refreshPolicy: CacheRefreshPolicy<R>,
    storeResultIf: (R) -> Boolean,
    observation: Observer,
    block: suspend (previous: R?) -> R,
): R = invokeAtAddressWithCodec(
    entryName, cacheName, configs, loadCoordinator, loadConcurrency, snapshotCoordinator, backgroundScope,
    { codec }, missPolicy, refreshPolicy, storeResultIf, observation, block,
)

private suspend inline fun <R> KacheableStore.invokeAtAddressWithCodec(
    entryName: StoreEntryName,
    cacheName: String,
    configs: Map<String, CacheConfig>,
    loadCoordinator: CacheLoadCoordinator,
    loadConcurrency: LoadConcurrencyGroup?,
    snapshotCoordinator: CacheSnapshotCoordinator?,
    noinline backgroundScope: () -> CoroutineScope,
    crossinline codec: () -> CacheCodec<R>,
    missPolicy: CacheMissPolicy<R>,
    refreshPolicy: CacheRefreshPolicy<R>,
    noinline storeResultIf: (R) -> Boolean,
    observation: Observer,
    noinline block: suspend (previous: R?) -> R,
): R {
    val config = configs[cacheName]
    return invokeCacheLifecycle(
        cacheName = cacheName,
        entryKey = entryName.cacheLoadKey,
        store = this,
        config = config,
        loadCoordinator = loadCoordinator,
        loadConcurrency = loadConcurrency,
        backgroundScope = backgroundScope,
        missPolicy = missPolicy,
        refreshPolicy = refreshPolicy,
        observation = observation,
        restoreCached = if (config?.snapshot != null && snapshotCoordinator != null) {
            { snapshotCoordinator.restoreEntry(cacheName, entryName) }
        } else {
            null
        },
        readCached = { span, attempt ->
            val raw = span.timedEvent(attempt.readStart) { readCachedValue(entryName, config) }
            raw?.let { CachedValue(CacheResultPolicy.decodeCachedResult(it, config, codec())) }
        },
        save = { span, result ->
            saveLoaderResult(entryName, result, config, storeResultIf, codec(), span)
        },
        load = block,
    )
}

internal suspend fun <R> KacheableStore.invokeAtAddress(
    entryName: StoreEntryName,
    cacheName: String,
    configs: Map<String, CacheConfig>,
    loadCoordinator: CacheLoadCoordinator,
    loadConcurrency: LoadConcurrencyGroup?,
    snapshotCoordinator: CacheSnapshotCoordinator?,
    backgroundScope: () -> CoroutineScope,
    returnView: CacheReturn<R, *>,
    missPolicy: CacheMissPolicy<R>,
    refreshPolicy: CacheRefreshPolicy<R>,
    storeResultIf: (R) -> Boolean,
    observation: Observer,
    block: suspend (previous: R?) -> R,
): R = invokeAtAddressWithCodec(
    entryName, cacheName, configs, loadCoordinator, loadConcurrency, snapshotCoordinator, backgroundScope,
    { returnView.codec }, missPolicy, refreshPolicy, storeResultIf, observation, block,
)

private suspend fun KacheableStore.readCachedValue(
    entryName: StoreEntryName,
    config: CacheConfig?,
): String? {
    val result = if (entryName is StoreEntryName.Flat && config?.expiryType == ExpiryType.after_access) {
        getValueRefreshingExpire(entryName.key, config.expiry)
    } else {
        get(entryName)
    }
    if (result != null && entryName is StoreEntryName.Layered && config?.expiryType == ExpiryType.after_access) {
        setExpire(entryName.key, config.expiry)
    }
    return result
}

private suspend fun <R> KacheableStore.saveLoaderResult(
    entryName: StoreEntryName,
    blockResult: R,
    config: CacheConfig?,
    storeResultIf: (R) -> Boolean,
    codec: CacheCodec<R>,
    observation: Observer,
) {
    val resultToSave = CacheResultPolicy.encodeResultToSave(blockResult, config, storeResultIf, codec)
    if (resultToSave == null) {
        observation.event(writeSkipped)
    } else {
        save(entryName, resultToSave, config, observation)
    }
}

internal fun <R> BlockingKacheableStore.invokeAtAddress(
    entryName: StoreEntryName,
    cacheName: String,
    configs: Map<String, CacheConfig>,
    loadCoordinator: BlockingLoadConcurrencyCoordinator,
    loadConcurrency: LoadConcurrencyGroup?,
    codec: CacheCodec<R>,
    saveResultIf: (R) -> Boolean,
    observation: Observer,
    block: () -> R,
): R = invokeObservedAtAddress(
    entryName,
    cacheName,
    configs[cacheName],
    loadCoordinator,
    loadConcurrency,
    observation,
    decode = { CacheResultPolicy.decodeCachedResult(it, configs[cacheName], codec) },
    encode = { CacheResultPolicy.encodeResultToSave(it, configs[cacheName], saveResultIf, codec) },
    block = block,
)

internal fun <R> BlockingKacheableStore.invokeAtAddress(
    entryName: StoreEntryName,
    cacheName: String,
    configs: Map<String, CacheConfig>,
    loadCoordinator: BlockingLoadConcurrencyCoordinator,
    loadConcurrency: LoadConcurrencyGroup?,
    returnView: CacheReturn<R, *>,
    saveResultIf: (R) -> Boolean,
    observation: Observer,
    block: () -> R,
): R {
    val config = configs[cacheName]
    return invokeObservedAtAddress(
        entryName,
        cacheName,
        config,
        loadCoordinator,
        loadConcurrency,
        observation,
        decode = { raw -> CacheResultPolicy.decodeCachedResult(raw, config, returnView.codec) },
        encode = { CacheResultPolicy.encodeResultToSave(it, config, saveResultIf, returnView.codec) },
        block = block,
    )
}

private fun <R> BlockingKacheableStore.invokeObservedAtAddress(
    entryName: StoreEntryName,
    cacheName: String,
    config: CacheConfig?,
    loadCoordinator: BlockingLoadConcurrencyCoordinator,
    loadConcurrency: LoadConcurrencyGroup?,
    observation: Observer,
    decode: (String) -> R,
    encode: (R) -> String?,
    block: () -> R,
): R {
    fun readCachedValue(): String? =
        if (entryName is StoreEntryName.Flat && config?.expiryType == ExpiryType.after_access) {
            getValueRefreshingExpire(entryName.key, config.expiry)
        } else {
            get(entryName)
        }
    val raw = observation.timedEvent(CacheReadAttempt.Hot.readStart) { readCachedValue() }

    raw?.let { value ->
        if (entryName is StoreEntryName.Layered && config?.expiryType == ExpiryType.after_access) {
            setExpire(entryName.key, config.expiry)
        }
        val decoded = CachedValue(decode(value))
        observation.event(CacheOutcome.CachedValue)
        return decoded.value
    }

    val loaded = loadCoordinator.withPermit(cacheName, loadConcurrency, observation) {
        observation.blockingSpan(loaderStart(CacheLoadTrigger.Miss, CacheExecution.Foreground)) { block() }
    }
    val encoded = encode(loaded)
    if (encoded == null) {
        observation.event(writeSkipped)
    } else {
        save(entryName, encoded, config, observation)
    }
    observation.event(CacheOutcome.Loaded)
    return loaded
}

private val StoreEntryName.cacheLoadKey: String
    get() = when (this) {
        is StoreEntryName.Flat -> key
        is StoreEntryName.Layered -> "$key::$entry"
    }

private suspend fun KacheableStore.save(
    entryName: StoreEntryName,
    value: String,
    config: CacheConfig?,
    observation: Observer,
) {
    observation.timedEvent(StorageWrite) {
        currentCoroutineContext().ensureActive()
        if ((config?.expiryType ?: ExpiryType.none) == ExpiryType.none) {
            set(entryName, value)
        } else {
            when (entryName) {
                is StoreEntryName.Flat -> setValueWithExpire(entryName.key, value, config!!.expiry)
                is StoreEntryName.Layered -> setHashValueWithExpire(entryName.key, entryName.entry, value, config!!.expiry)
            }
        }
    }
}

private fun BlockingKacheableStore.save(
    entryName: StoreEntryName,
    value: String,
    config: CacheConfig?,
    observation: Observer,
) {
    observation.timedEvent(StorageWrite) {
        if ((config?.expiryType ?: ExpiryType.none) == ExpiryType.none) {
            set(entryName, value)
        } else {
            when (entryName) {
                is StoreEntryName.Flat -> setValueWithExpire(entryName.key, value, config!!.expiry)
                is StoreEntryName.Layered -> setHashValueWithExpire(entryName.key, entryName.entry, value, config!!.expiry)
            }
        }
    }
}
