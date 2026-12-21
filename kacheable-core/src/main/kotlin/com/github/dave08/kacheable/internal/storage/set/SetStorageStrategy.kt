package com.github.dave08.kacheable.internal.storage.set

import com.github.dave08.kacheable.CacheConfig
import com.github.dave08.kacheable.CacheExecution
import com.github.dave08.kacheable.CacheLoadTrigger
import com.github.dave08.kacheable.CacheMissPolicy
import com.github.dave08.kacheable.CacheNamingStrategy
import com.github.dave08.kacheable.CacheOutcome
import com.github.dave08.kacheable.CacheReadAttempt
import com.github.dave08.kacheable.CacheRefreshPolicy
import com.github.dave08.kacheable.CacheStorage
import com.github.dave08.kacheable.ExpiryType
import com.github.dave08.kacheable.LoadConcurrencyGroup
import com.github.dave08.kacheable.Observer
import com.github.dave08.kacheable.PrimarySecondaryCacheArgs
import com.github.dave08.kacheable.StoredCacheAllRef
import com.github.dave08.kacheable.blocking.store.BlockingKacheableStore
import com.github.dave08.kacheable.internal.BlockingLoadConcurrencyCoordinator
import com.github.dave08.kacheable.internal.CacheLoadCoordinator
import com.github.dave08.kacheable.internal.StorageWrite
import com.github.dave08.kacheable.internal.loaderStart
import com.github.dave08.kacheable.internal.readStart
import com.github.dave08.kacheable.internal.storage.CacheEntryNamer
import com.github.dave08.kacheable.internal.storage.CachedValue
import com.github.dave08.kacheable.internal.storage.classificationInvalidationPlan
import com.github.dave08.kacheable.internal.storage.invalidationPlan
import com.github.dave08.kacheable.internal.storage.invokeCacheLifecycle
import com.github.dave08.kacheable.internal.storage.keyForClassificationResult
import com.github.dave08.kacheable.internal.storage.setMembershipEntry
import com.github.dave08.kacheable.internal.storage.shouldWriteSetMembershipResult
import com.github.dave08.kacheable.internal.timedEvent
import com.github.dave08.kacheable.internal.writeSkipped
import com.github.dave08.kacheable.primaryKey
import com.github.dave08.kacheable.store.KacheableStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal object SetStorageStrategy {
    val storage: CacheStorage.Set = CacheStorage.Set

    suspend fun invalidateAll(
        store: KacheableStore,
        entryNamer: CacheEntryNamer,
        allRef: com.github.dave08.kacheable.StoredCacheAllRef<CacheStorage.Set>,
    ) {
        val entryName = entryNamer.nameAllEntries(allRef.name)
        store.delete(entryName.primaryKey)
    }

    fun invalidateAll(
        store: BlockingKacheableStore,
        entryNamer: CacheEntryNamer,
        allRef: com.github.dave08.kacheable.StoredCacheAllRef<CacheStorage.Set>,
    ) {
        val entryName = entryNamer.nameAllEntries(allRef.name)
        store.delete(entryName.primaryKey)
    }

    suspend fun <R> invalidateMembership(
        store: KacheableStore,
        namingStrategy: CacheNamingStrategy,
        name: String,
        cacheArgs: PrimarySecondaryCacheArgs,
        block: suspend () -> R,
    ): R {
        val membershipEntry = setMembershipEntry(name, cacheArgs, namingStrategy)
        val plan = membershipEntry.invalidationPlan()
        store.mutate {
            plan.keys.forEach { delete(it) }
            plan.members.forEach { (key, member) -> deleteSetMember(key, member) }
        }
        return block()
    }

    suspend fun <R> invalidateClassification(
        store: KacheableStore,
        namingStrategy: CacheNamingStrategy,
        name: String,
        cacheArgs: PrimarySecondaryCacheArgs,
        valueNames: List<String>,
        block: suspend () -> R,
    ): R {
        val membershipEntry = setMembershipEntry(name, cacheArgs, namingStrategy)
        val plan = membershipEntry.classificationInvalidationPlan(valueNames)
        store.mutate {
            plan.keys.forEach { delete(it) }
            plan.members.forEach { (key, member) -> deleteSetMember(key, member) }
        }
        return block()
    }

    suspend fun invokeMembership(
        store: KacheableStore,
        configs: Map<String, CacheConfig>,
        namingStrategy: CacheNamingStrategy,
        name: String,
        cacheArgs: PrimarySecondaryCacheArgs,
        cacheFalse: Boolean,
        missPolicy: CacheMissPolicy<Boolean>,
        refreshPolicy: CacheRefreshPolicy<Boolean>,
        storeResultIf: (Boolean) -> Boolean,
        loadCoordinator: CacheLoadCoordinator,
        loadConcurrency: LoadConcurrencyGroup?,
        backgroundScope: () -> CoroutineScope,
        observation: Observer,
        block: suspend (previous: Boolean?) -> Boolean,
    ): Boolean {
        val membershipEntry = setMembershipEntry(name, cacheArgs, namingStrategy)
        val member = membershipEntry.requiredMember
        val config = configs[name]

        suspend fun readCached(observation: Observer, attempt: CacheReadAttempt): CachedValue<Boolean>? = observation.timedEvent(attempt.readStart) {
            if (store.isSetMember(membershipEntry.membersKey, member)) {
                if (config?.expiryType == ExpiryType.after_access) store.setExpire(membershipEntry.membersKey, config.expiry)
                CachedValue(true)
            } else if (cacheFalse && store.isSetMember(membershipEntry.nonMembersKey, member)) {
                if (config?.expiryType == ExpiryType.after_access) store.setExpire(membershipEntry.nonMembersKey, config.expiry)
                CachedValue(false)
            } else null
        }

        return invokeCacheLifecycle(
            cacheName = name,
            entryKey = "${membershipEntry.membersKey}:$member",
            store = store,
            config = config,
            loadCoordinator = loadCoordinator,
            loadConcurrency = loadConcurrency,
            backgroundScope = backgroundScope,
            missPolicy = missPolicy,
            refreshPolicy = refreshPolicy,
            observation = observation,
            restoreCached = null,
            readCached = ::readCached,
            save = { observation, blockResult ->
                if (!shouldWriteSetMembershipResult(blockResult, cacheFalse, storeResultIf)) {
                    observation.event(writeSkipped)
                } else observation.timedEvent(StorageWrite) {
                    currentCoroutineContext().ensureActive()
                    store.replaceSetMembership(
                        member = member,
                        membersKey = membershipEntry.membersKey,
                        nonMembersKey = membershipEntry.nonMembersKey,
                        isMember = blockResult,
                        expiry = config?.takeIf { it.expiryType != ExpiryType.none }?.expiry,
                        cacheFalse = cacheFalse,
                    )
                }
            },
            load = block,
        )
    }

    suspend fun <R : Any> invokeClassification(
        store: KacheableStore,
        configs: Map<String, CacheConfig>,
        namingStrategy: CacheNamingStrategy,
        name: String,
        cacheArgs: PrimarySecondaryCacheArgs,
        values: List<R>,
        valueName: (R) -> String,
        missPolicy: CacheMissPolicy<R>,
        refreshPolicy: CacheRefreshPolicy<R>,
        storeResultIf: (R) -> Boolean,
        loadCoordinator: CacheLoadCoordinator,
        loadConcurrency: LoadConcurrencyGroup?,
        backgroundScope: () -> CoroutineScope,
        observation: Observer,
        block: suspend (previous: R?) -> R,
    ): R {
        require(values.isNotEmpty()) { "Set classification caches require at least one possible value." }
        val membershipEntry = setMembershipEntry(name, cacheArgs, namingStrategy)
        val member = membershipEntry.requiredMember
        val config = configs[name]

        suspend fun readCached(observation: Observer, attempt: CacheReadAttempt): CachedValue<R>? = observation.timedEvent(attempt.readStart) {
            values.forEach { value ->
                val key = membershipEntry.classifiedKey(valueName(value))
                if (store.isSetMember(key, member)) {
                    if (config?.expiryType == ExpiryType.after_access) store.setExpire(key, config.expiry)
                    return@timedEvent CachedValue(value)
                }
            }
            null
        }

        return invokeCacheLifecycle(
            cacheName = name,
            entryKey = "${membershipEntry.membersKey}:$member",
            store = store,
            config = config,
            loadCoordinator = loadCoordinator,
            loadConcurrency = loadConcurrency,
            backgroundScope = backgroundScope,
            missPolicy = missPolicy,
            refreshPolicy = refreshPolicy,
            observation = observation,
            restoreCached = null,
            readCached = ::readCached,
            save = { observation, blockResult ->
                if (!storeResultIf(blockResult)) {
                    observation.event(writeSkipped)
                } else observation.timedEvent(StorageWrite) {
                    val keyToWrite = membershipEntry.keyForClassificationResult(blockResult, values, valueName)
                    val candidateKeys = values.map { value -> membershipEntry.classifiedKey(valueName(value)) }
                    currentCoroutineContext().ensureActive()
                    store.replaceClassifiedMembership(
                        member = member,
                        targetKey = keyToWrite,
                        candidateKeys = candidateKeys,
                        expiry = config?.takeIf { it.expiryType != ExpiryType.none }?.expiry,
                    )
                }
            },
            load = block,
        )
    }

    fun <R> invalidateMembership(
        store: BlockingKacheableStore,
        namingStrategy: CacheNamingStrategy,
        name: String,
        cacheArgs: PrimarySecondaryCacheArgs,
        block: () -> R,
    ): R {
        val membershipEntry = setMembershipEntry(name, cacheArgs, namingStrategy)
        val plan = membershipEntry.invalidationPlan()
        store.mutate {
            plan.keys.forEach { delete(it) }
            plan.members.forEach { (key, member) -> deleteSetMember(key, member) }
        }
        return block()
    }

    fun <R> invalidateClassification(
        store: BlockingKacheableStore,
        namingStrategy: CacheNamingStrategy,
        name: String,
        cacheArgs: PrimarySecondaryCacheArgs,
        valueNames: List<String>,
        block: () -> R,
    ): R {
        val membershipEntry = setMembershipEntry(name, cacheArgs, namingStrategy)
        val plan = membershipEntry.classificationInvalidationPlan(valueNames)
        store.mutate {
            plan.keys.forEach { delete(it) }
            plan.members.forEach { (key, member) -> deleteSetMember(key, member) }
        }
        return block()
    }

    fun invokeMembership(
        store: BlockingKacheableStore,
        configs: Map<String, CacheConfig>,
        namingStrategy: CacheNamingStrategy,
        name: String,
        cacheArgs: PrimarySecondaryCacheArgs,
        cacheFalse: Boolean,
        saveResultIf: (Boolean) -> Boolean,
        loadCoordinator: BlockingLoadConcurrencyCoordinator,
        loadConcurrency: LoadConcurrencyGroup?,
        observation: Observer,
        block: () -> Boolean,
    ): Boolean {
        val membershipEntry = setMembershipEntry(name, cacheArgs, namingStrategy)
        val member = membershipEntry.requiredMember
        val config = configs[name]

        val cached = observation.timedEvent(CacheReadAttempt.Hot.readStart) {
            if (store.isSetMember(membershipEntry.membersKey, member)) {
                if (config?.expiryType == ExpiryType.after_access) store.setExpire(membershipEntry.membersKey, config.expiry)
                true
            } else if (cacheFalse && store.isSetMember(membershipEntry.nonMembersKey, member)) {
                if (config?.expiryType == ExpiryType.after_access) store.setExpire(membershipEntry.nonMembersKey, config.expiry)
                false
            } else null
        }
        if (cached != null) {
            observation.event(CacheOutcome.CachedValue)
            return cached
        }
        val blockResult = loadCoordinator.withPermit(name, loadConcurrency, observation) {
            observation.blockingSpan(loaderStart(CacheLoadTrigger.Miss, CacheExecution.Foreground)) { block() }
        }
        if (!shouldWriteSetMembershipResult(blockResult, cacheFalse, saveResultIf)) {
            observation.event(writeSkipped)
        } else observation.timedEvent(StorageWrite) {
            store.replaceSetMembership(
                member = member,
                membersKey = membershipEntry.membersKey,
                nonMembersKey = membershipEntry.nonMembersKey,
                isMember = blockResult,
                expiry = config?.takeIf { it.expiryType != ExpiryType.none }?.expiry,
                cacheFalse = cacheFalse,
            )
        }

        observation.event(CacheOutcome.Loaded)
        return blockResult
    }

    fun <R : Any> invokeClassification(
        store: BlockingKacheableStore,
        configs: Map<String, CacheConfig>,
        namingStrategy: CacheNamingStrategy,
        name: String,
        cacheArgs: PrimarySecondaryCacheArgs,
        values: List<R>,
        valueName: (R) -> String,
        saveResultIf: (R) -> Boolean,
        loadCoordinator: BlockingLoadConcurrencyCoordinator,
        loadConcurrency: LoadConcurrencyGroup?,
        observation: Observer,
        block: () -> R,
    ): R {
        require(values.isNotEmpty()) { "Set classification caches require at least one possible value." }
        val membershipEntry = setMembershipEntry(name, cacheArgs, namingStrategy)
        val member = membershipEntry.requiredMember
        val config = configs[name]

        val cached = observation.timedEvent(CacheReadAttempt.Hot.readStart) {
            values.forEach { value ->
                val key = membershipEntry.classifiedKey(valueName(value))
                if (store.isSetMember(key, member)) {
                    if (config?.expiryType == ExpiryType.after_access) store.setExpire(key, config.expiry)
                    return@timedEvent value
                }
            }
            null
        }
        if (cached != null) {
            observation.event(CacheOutcome.CachedValue)
            return cached
        }
        val blockResult = loadCoordinator.withPermit(name, loadConcurrency, observation) {
            observation.blockingSpan(loaderStart(CacheLoadTrigger.Miss, CacheExecution.Foreground)) { block() }
        }
        if (!saveResultIf(blockResult)) {
            observation.event(writeSkipped)
        } else observation.timedEvent(StorageWrite) {
            val keyToWrite = membershipEntry.keyForClassificationResult(blockResult, values, valueName)
            store.replaceClassifiedMembership(
                member = member,
                targetKey = keyToWrite,
                candidateKeys = values.map { value -> membershipEntry.classifiedKey(valueName(value)) },
                expiry = config?.takeIf { it.expiryType != ExpiryType.none }?.expiry,
            )
        }

        observation.event(CacheOutcome.Loaded)
        return blockResult
    }
}
