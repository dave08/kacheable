package com.github.dave08.kacheable.internal

import com.github.dave08.kacheable.CacheConfig
import com.github.dave08.kacheable.CacheEvent
import com.github.dave08.kacheable.CacheExecution
import com.github.dave08.kacheable.CacheLoadRejectedException
import com.github.dave08.kacheable.CacheLoadRole
import com.github.dave08.kacheable.CacheResilienceConfig
import com.github.dave08.kacheable.CacheResilienceResult
import com.github.dave08.kacheable.CacheResilienceStage
import com.github.dave08.kacheable.CacheWaitReason
import com.github.dave08.kacheable.LoadConcurrencyConfig
import com.github.dave08.kacheable.LoadConcurrencyGroup
import com.github.dave08.kacheable.LoadConcurrencySettings
import com.github.dave08.kacheable.LoadOnlyEntryRef
import com.github.dave08.kacheable.Observer
import com.github.dave08.kacheable.SingleFlightMode
import com.github.dave08.kacheable.UnresolvedCacheKeyException
import com.github.dave08.kacheable.store.AdmissionAwareDistributedSingleFlightStore
import com.github.dave08.kacheable.store.DistributedLoadLease
import com.github.dave08.kacheable.store.DistributedSingleFlightStore
import com.github.dave08.kacheable.store.KacheableStore
import java.util.ArrayDeque
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

internal class CacheLoadCoordinator(
    private val defaultResilience: CacheResilienceConfig,
    private val loadConcurrency: LoadConcurrencySettings,
    private val applyBuildBudgets: Boolean = true,
) {
    private val inFlightMutex = Mutex()
    private val partitionRegistry = Any()
    private val partitionLocks = mutableMapOf<String, PartitionLock>()
    private val inFlightLoads = mutableMapOf<Any, CompletableDeferred<Any?>>()
    private val limiterMutex = Mutex()
    private val limiters = mutableMapOf<String, LoadLimiter>()
    private val declaredGroupDefaults = mutableMapOf<String, LoadConcurrencyConfig>()

    private val resolvedDefault = resolve(defaultResilience)
    private val resolvedOverrides = java.util.concurrent.ConcurrentHashMap<CacheResilienceConfig, CacheResilienceConfig>()

    fun resilienceFor(config: CacheConfig?): CacheResilienceConfig {
        val override = config?.resilience ?: return resolvedDefault
        return resolvedOverrides.computeIfAbsent(override, ::resolve)
    }

    private fun resolve(selected: CacheResilienceConfig): CacheResilienceConfig {
        return selected.copy(
            executionTimeout = if (applyBuildBudgets) {
                selected.executionTimeout ?: defaultResilience.executionTimeout ?: 1.minutes
            } else Duration.INFINITE,
            coordinationTimeout = if (applyBuildBudgets) {
                selected.coordinationTimeout ?: defaultResilience.coordinationTimeout ?: 30.seconds
            } else Duration.INFINITE,
            cleanupTimeout = selected.cleanupTimeout ?: defaultResilience.cleanupTimeout ?: 5.seconds,
        )
    }

    suspend fun <R> load(
        cacheName: String,
        entryKey: String,
        store: KacheableStore,
        config: CacheConfig?,
        observation: Observer,
        loadConcurrencyGroup: LoadConcurrencyGroup?,
        execution: CacheExecution,
        readCached: suspend (Observer) -> R?,
        loadAndSave: suspend (Observer, CacheExecution) -> R,
        coordinationKey: String? = null,
        loadOnly: LoadOnlyEntryRef<R>? = null,
    ): R {
        val resilience = resilienceFor(config)
        val attempt = LoadAttempt(resilience, observation)
        val effectiveExecution = effectiveExecution(execution)
        val finiteExecution = checkNotNull(resilience.executionTimeout).isFinite()
        val limiter = resolveLoadLimiter(cacheName, resilience, loadConcurrencyGroup)
        val loadOnlyFlight = loadOnly?.flightKey
        val unshared = if (loadOnly == null) resilience.singleFlight == SingleFlightMode.None else loadOnlyFlight == null

        if (unshared && limiter == null && coordinationKey == null && resilience.loadTimeout == null) {
            return withExecutionScope(effectiveExecution, finiteExecution) {
                attempt.executeOnce { loadAndSave(observation, effectiveExecution) }
            }
        }

        limiter?.checkNotHeld()
        val singleExecutionSlice = loadOnly != null || resilience.singleFlight != SingleFlightMode.Redis
        suspend fun executeOwned(block: suspend () -> R): R =
            if (singleExecutionSlice) attempt.executeOnce(block) else attempt.execute(block)

        val executeLoad = suspend {
            withExecutionScope(effectiveExecution, finiteExecution) {
                if (coordinationKey == null) executeOwned { loadAndSave(observation, effectiveExecution) }
                else withPartitionLock(coordinationKey, observation, attempt) {
                    executeOwned { readCached(observation) ?: loadAndSave(observation, effectiveExecution) }
                }
            }
        }
        val guardedLoad = suspend {
            runWithLoadTimeout(resilience) {
                withLoadPermit(limiter, effectiveExecution, observation, attempt, executeLoad)
            }
        }

        if (loadOnly != null) {
            if (loadOnlyFlight == null) return guardedLoad()
            // Join before admission so duplicates can share a load even in a one-slot group.
            return runLocalSingleFlight(loadOnlyFlight, observation, attempt, guardedLoad)
        }

        return when (resilience.singleFlight) {
            SingleFlightMode.None -> guardedLoad()
            SingleFlightMode.Local -> if (limiter == null) {
                runLocalSingleFlight(
                    key = "$cacheName:$entryKey",
                    observation = observation,
                    attempt = attempt,
                    load = guardedLoad,
                )
            } else {
                runWithLoadTimeout(resilience) {
                    runAdmittedLocalSingleFlight(
                        key = "$cacheName:$entryKey",
                        limiter = limiter,
                        execution = effectiveExecution,
                        observation = observation,
                        attempt = attempt,
                        readCached = { readCached(observation) },
                        load = executeLoad,
                    )
                }
            }

            SingleFlightMode.Redis -> {
                val admissionAwareStore = store as? AdmissionAwareDistributedSingleFlightStore
                if (admissionAwareStore != null) {
                    runWithLoadTimeout(resilience) {
                        runLeasedSingleFlight(
                            store = admissionAwareStore,
                            key = "$cacheName:${coordinationKey ?: entryKey}",
                            limiter = limiter,
                            execution = effectiveExecution,
                            attempt = attempt,
                            observation = observation,
                            readCached = { readCached(observation) },
                            loadAndSave = executeLoad,
                        )
                    }
                } else {
                    runDistributedSingleFlight(
                        store = store,
                        key = "$cacheName:${coordinationKey ?: entryKey}",
                        resilience = resilience,
                        attempt = attempt,
                        observation = observation,
                        readCached = { readCached(observation) },
                        loadAndSave = guardedLoad,
                    )
                }
            }
        }
    }

    /**
     * Claims entries together, but completes each shared scalar flight independently.
     * Ordinary batches use callbacks to retain progress and apply policies to each failed entry;
     * guarded callers omit failure handling so a failed attempt still aborts their operation.
     */
    suspend fun <R> loadMany(
        cacheName: String,
        entryKeys: Set<String>,
        store: KacheableStore,
        config: CacheConfig?,
        observation: Observer,
        loadConcurrencyGroup: LoadConcurrencyGroup?,
        execution: CacheExecution,
        readCached: suspend (List<String>) -> Map<String, R>,
        loadAndSave: suspend (List<String>, CacheExecution) -> Map<String, R>,
        coordinationKey: String? = null,
        onEntryResolved: (String, R) -> Unit = { _, _ -> },
        onEntryFailure: ((String, Throwable) -> Unit)? = null,
        initialMiss: Boolean = false,
        loadAdmission: (suspend (suspend () -> Map<String, R>) -> Map<String, R>)? = null,
    ): Map<String, R> {
        if (entryKeys.isEmpty()) return emptyMap()
        val keys = entryKeys.toList()
        val resilience = resilienceFor(config)
        val attempt = LoadAttempt(resilience, observation)
        val effective = effectiveExecution(execution)
        val executionTimeout = checkNotNull(resilience.executionTimeout)
        val finiteExecution = executionTimeout.isFinite()
        val limiter = resolveLoadLimiter(cacheName, resilience, loadConcurrencyGroup)
        limiter?.checkNotHeld()
        val singleExecutionSlice = resilience.singleFlight != SingleFlightMode.Redis
        val legacyEndsFirst = singleExecutionSlice && coordinationKey != null && finiteExecution &&
            resilience.loadTimeout?.let { it < executionTimeout } == true
        suspend fun <T> executeOwned(block: suspend () -> T): T = when {
            // Guarded batches already run inside the strictly shorter legacy timer.
            // Keep a structured scope inside partition ownership for loader children.
            legacyEndsFirst -> coroutineScope {
                currentCoroutineContext().ensureActive()
                block()
            }
            singleExecutionSlice -> attempt.executeOnce(block)
            else -> attempt.execute(block)
        }
        suspend fun <T> execute(block: suspend () -> T): T = withExecutionScope(effective, finiteExecution) {
            if (coordinationKey == null) executeOwned(block)
            else withPartitionLock(coordinationKey, observation, attempt) { executeOwned(block) }
        }
        suspend fun <T> admitted(block: suspend () -> T): T = runWithLoadTimeout(resilience) {
            withLoadPermit(limiter, effective, observation, attempt) { execute(block) }
        }
        suspend fun loadOwned(
            owned: List<String>,
            resolved: (String, R) -> Unit = onEntryResolved,
        ): Map<String, R> {
            val readAndLoad: suspend () -> Map<String, R> = readAndLoad@{
                val cached = readCached(owned)
                if (cached.isEmpty()) return@readAndLoad loadAndSave(owned, effective).also { it.forEach(resolved) }

                val result = cached.toMutableMap()
                result.forEach(resolved)
                val missing = owned.filterNot(result::containsKey)
                if (missing.isNotEmpty()) {
                    val loaded = loadAndSave(missing, effective)
                    result.putAll(loaded)
                    loaded.forEach(resolved)
                }
                result
            }
            // Blocking callers acquire their shared admission here, before the final read.
            // Never hold that permit while joining another owner's result.
            return loadAdmission?.invoke(readAndLoad) ?: readAndLoad()
        }
        if (resilience.singleFlight == SingleFlightMode.None) return admitted { loadOwned(keys) }
        if (resilience.singleFlight == SingleFlightMode.Redis && coordinationKey != null) {
            val readComplete = suspend { readCached(keys).takeIf { values -> keys.all(values::containsKey) } }
            if (store is AdmissionAwareDistributedSingleFlightStore) {
                return runWithLoadTimeout(resilience) {
                    runLeasedSingleFlight(
                        store, "$cacheName:$coordinationKey", limiter, effective, attempt, observation,
                        readCached = readComplete,
                        loadAndSave = { execute { loadOwned(keys) } },
                        initialMiss = initialMiss,
                        loadRechecks = true,
                    )
                }
            }
            return runDistributedSingleFlight(
                store, "$cacheName:$coordinationKey", resilience, attempt, observation,
                readCached = readComplete,
                loadAndSave = { admitted { loadOwned(keys) } },
            )
        }
        if (resilience.singleFlight == SingleFlightMode.Redis) {
            val distributed = store as? AdmissionAwareDistributedSingleFlightStore
                ?: throw UnsupportedOperationException("Selected-entry Redis single-flight requires lease acquisition support.")
            return runWithLoadTimeout(resilience) {
                val results = linkedMapOf<String, R>()
                val pending = keys.toMutableSet()
                var recheck = !initialMiss
                while (pending.isNotEmpty()) {
                    if (recheck) {
                        val cached = attempt.wait { readCached(pending.toList()) }
                        results.putAll(cached)
                        cached.forEach(onEntryResolved)
                        pending.removeAll(results.keys)
                        if (pending.isEmpty()) break
                    }
                    recheck = true
                    val leases = linkedMapOf<String, DistributedLoadLease>()
                    val permit = acquirePermit(limiter, effective, observation, attempt)
                    try {
                        withPermitContext(permit) {
                            for (key in pending.sorted()) {
                                attempt.wait {
                                    distributed.tryAcquireDistributedLoadLease("$cacheName:$key", attempt.lockLease)
                                        ?.let { leases[key] = it }
                                }
                            }
                            if (leases.isNotEmpty()) {
                                execute { results.putAll(loadOwned(keys.filter(leases::containsKey))) }
                                // An omitted result is completed as unresolved, not retried forever.
                                pending.removeAll(leases.keys)
                            }
                        }
                    } finally {
                        // Owned execution and the partition mutex have ended before capacity is returned.
                        permit?.release()
                        attempt.cleanup(leases.values)
                    }
                    if (pending.isNotEmpty()) {
                        observation.span(waitStart(CacheWaitReason.RedisSingleFlight, CacheLoadRole.Joiner)) {
                            attempt.wait { delay(DefaultDistributedPollInterval) }
                        }
                    }
                }
                results
            }
        }

        return runWithLoadTimeout(resilience) {
            val owned = linkedMapOf<String, CompletableDeferred<Any?>>()
            val joined = linkedMapOf<String, CompletableDeferred<Any?>>()
            val result = linkedMapOf<String, R>()
            try {
                // Queued background work must not claim entries before it has loader capacity.
                val permit = acquirePermit(limiter, effective, observation, attempt)
                try {
                    if (limiter != null && (!initialMiss || permit?.wasQueued == true)) {
                        val cached = attempt.wait { readCached(keys) }
                        result.putAll(cached)
                        cached.forEach(onEntryResolved)
                    }
                    inFlightMutex.withLock {
                        keys.filterNot(result::containsKey).forEach { key ->
                            val identity = "$cacheName:$key"
                            val existing = inFlightLoads[identity]
                            if (existing != null) joined[key] = existing
                            else CompletableDeferred<Any?>().also {
                                owned[key] = it
                                inFlightLoads[identity] = it
                            }
                        }
                    }
                    if (owned.isNotEmpty()) {
                        var ownedFailure: Throwable? = null
                        try {
                            withPermitContext(permit) {
                                execute {
                                    loadOwned(owned.keys.toList()) { key, value ->
                                        result[key] = value
                                        onEntryResolved(key, value)
                                    }
                                }
                            }
                        } catch (timeout: TimeoutCancellationException) {
                            currentCoroutineContext().ensureActive()
                            if (onEntryFailure == null) throw timeout
                            ownedFailure = timeout
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Throwable) {
                            if (onEntryFailure == null) throw failure
                            ownedFailure = failure
                        }
                        owned.forEach { (key, deferred) ->
                            if (result.containsKey(key)) deferred.complete(result.getValue(key))
                            else {
                                val failure = ownedFailure ?: UnresolvedCacheKeyException(key)
                                deferred.completeExceptionally(failure)
                                if (ownedFailure != null) onEntryFailure?.invoke(key, failure)
                            }
                        }
                    }
                } finally { permit?.release() }

                // Publish our entries and release capacity before waiting for another owner.
                for ((key, deferred) in joined) {
                    observation.span(waitStart(CacheWaitReason.LocalSingleFlight, CacheLoadRole.Joiner)) {
                        // Capture owner failures inside the allowance. A deadline thrown by
                        // this attempt ends the loop and belongs to all still-unresolved keys.
                        val outcome = attempt.wait { runCatching { deferred.await() } }
                        outcome.fold(
                            onSuccess = { loaded ->
                                @Suppress("UNCHECKED_CAST")
                                val value = loaded as R
                                result[key] = value
                                onEntryResolved(key, value)
                            },
                            onFailure = { failure ->
                                currentCoroutineContext().ensureActive()
                                when {
                                    failure is UnresolvedCacheKeyException -> Unit
                                    failure is CancellationException && failure !is TimeoutCancellationException -> throw failure
                                    onEntryFailure == null -> throw failure
                                    else -> onEntryFailure(key, failure)
                                }
                            },
                        )
                    }
                }
                result
            } catch (failure: Throwable) {
                owned.values.forEach { it.completeExceptionally(failure) }
                throw failure
            } finally {
                withContext(NonCancellable) {
                    inFlightMutex.withLock {
                        owned.forEach { (key, deferred) ->
                            val identity = "$cacheName:$key"
                            if (inFlightLoads[identity] === deferred) inFlightLoads.remove(identity)
                        }
                    }
                }
            }
        }
    }

    private class PartitionLock(val mutex: Mutex = Mutex(), var users: Int = 0)

    private suspend fun <R> withPartitionLock(
        key: String,
        observation: Observer,
        attempt: LoadAttempt,
        block: suspend () -> R,
    ): R {
        currentCoroutineContext().ensureActive()
        // The registry only updates references and never runs suspending work.
        val lock = synchronized(partitionRegistry) {
            partitionLocks.getOrPut(key) { PartitionLock() }.also { it.users++ }
        }
        try {
            acquirePartitionLock(lock.mutex, observation, attempt)
            try {
                return block()
            } finally {
                lock.mutex.unlock()
            }
        } finally {
            synchronized(partitionRegistry) {
                lock.users--
                if (lock.users == 0) partitionLocks.remove(key)
            }
        }
    }

    private suspend fun acquirePartitionLock(
        mutex: Mutex,
        observation: Observer,
        attempt: LoadAttempt,
    ) {
        if (mutex.tryLock()) return
        var acquired = false
        try {
            observation.span(waitStart(CacheWaitReason.PartitionCoordination, CacheLoadRole.Joiner)) {
                attempt.wait {
                    mutex.lock()
                    acquired = true
                }
            }
        } catch (failure: Throwable) {
            // A failed wait-span completion must not strand an already acquired partition.
            if (acquired) mutex.unlock()
            throw failure
        }
    }

    private suspend fun effectiveExecution(requested: CacheExecution): CacheExecution =
        if (requested == CacheExecution.Background ||
            currentCoroutineContext()[CacheExecutionContext]?.execution == CacheExecution.Background
        ) CacheExecution.Background else CacheExecution.Foreground

    private suspend inline fun <R> withExecutionScope(
        execution: CacheExecution,
        finiteExecution: Boolean,
        crossinline block: suspend () -> R,
    ): R {
        val inherited = currentCoroutineContext()[CacheExecutionContext]?.execution ?: CacheExecution.Foreground
        return when {
            inherited != execution -> withContext(CacheExecutionContext(execution)) { block() }
            // The execution timer already owns a structured scope for the loader's children.
            finiteExecution -> block()
            else -> coroutineScope { block() }
        }
    }

    private suspend fun <R> runWithLoadTimeout(
        resilience: CacheResilienceConfig,
        block: suspend () -> R,
    ): R {
        val timeout = resilience.loadTimeout ?: return block()
        return withTimeout(timeout) { block() }
    }

    private suspend fun <R> withLoadPermit(
        limiter: LoadLimiter?,
        execution: CacheExecution,
        observation: Observer,
        attempt: LoadAttempt,
        block: suspend () -> R,
    ): R {
        val permit = acquirePermit(limiter, execution, observation, attempt)
        try {
            return withPermitContext(permit, block)
        } finally {
            permit?.release()
        }
    }

    private suspend fun acquirePermit(
        limiter: LoadLimiter?, execution: CacheExecution, observation: Observer, attempt: LoadAttempt,
    ): LoadPermit? {
        if (limiter == null) return null
        limiter.checkNotHeld()
        var permit: LoadPermit? = null
        try {
            return attempt.tryWait { limiter.tryAcquire(execution).also { permit = it } }
                ?: attempt.wait { limiter.acquire(execution, observation).also { permit = it } }
        } catch (failure: Throwable) {
            permit?.release()
            throw failure
        }
    }

    private suspend fun <R> withPermitContext(permit: LoadPermit?, block: suspend () -> R): R =
        if (permit == null) block() else permit.withContext(block)

    private fun limiterFor(name: String, config: LoadConcurrencyConfig): LoadLimiter =
        limiters.getOrPut(name) { LoadLimiter(name, config) }
            .also { existing ->
                require(existing.config == config) {
                    "Load concurrency '$name' was resolved with conflicting configurations."
                }
            }

    private suspend fun resolveLoadLimiter(
        cacheName: String,
        resilience: CacheResilienceConfig,
        group: LoadConcurrencyGroup?,
    ): LoadLimiter? {
        if (group != null) {
            require(resilience.maxConcurrentLoads == null) {
                "Cache '$cacheName' declares load concurrency group '${group.name}' and also " +
                    "configures the legacy per-cache maxConcurrentLoads limit."
            }
            return limiterMutex.withLock {
                val previous = declaredGroupDefaults.putIfAbsent(group.name, group.defaults)
                require(previous == null || previous == group.defaults) {
                    "Load concurrency group '${group.name}' was declared with conflicting defaults."
                }
                limiterFor("group:${group.name}", loadConcurrency.overrides[group] ?: group.defaults)
            }
        }

        val perCache = resilience.maxConcurrentLoads?.let(::LoadConcurrencyConfig)
            ?: loadConcurrency.default
            ?: return null
        return limiterMutex.withLock { limiterFor("cache:$cacheName", perCache) }
    }

    private suspend fun <R> runLocalSingleFlight(
        key: Any,
        observation: Observer,
        attempt: LoadAttempt,
        load: suspend () -> R,
    ): R {
        var leader = false
        val deferred = inFlightMutex.withLock {
            inFlightLoads.getOrPut(key) {
                leader = true
                CompletableDeferred()
            }
        }
        if (!leader) return awaitLocalFlight(deferred, observation, attempt)

        try {
            val result = load()
            deferred.complete(result)
            return result
        } catch (failure: Throwable) {
            deferred.completeExceptionally(failure)
            throw failure
        } finally {
            removeLocalFlight(key, deferred)
        }
    }

    private suspend fun <R> runAdmittedLocalSingleFlight(
        key: String,
        limiter: LoadLimiter,
        execution: CacheExecution,
        observation: Observer,
        attempt: LoadAttempt,
        readCached: suspend () -> R?,
        load: suspend () -> R,
    ): R {
        val permit = checkNotNull(acquirePermit(limiter, execution, observation, attempt))
        var permitHeld = true
        var leader: CompletableDeferred<Any?>? = null
        try {
            attempt.wait { readCached() }?.let { return it }

            val deferred = inFlightMutex.withLock {
                inFlightLoads.getOrPut(key) { CompletableDeferred<Any?>().also { leader = it } }
            }
            if (leader == null) {
                permit.release()
                permitHeld = false
                return awaitLocalFlight(deferred, observation, attempt)
            }

            try {
                val result = permit.withContext(load)
                deferred.complete(result)
                return result
            } catch (failure: Throwable) {
                deferred.completeExceptionally(failure)
                throw failure
            }
        } finally {
            if (permitHeld) permit.release()
            leader?.let { removeLocalFlight(key, it) }
        }
    }

    private suspend fun <R> awaitLocalFlight(
        deferred: CompletableDeferred<Any?>,
        observation: Observer,
        attempt: LoadAttempt,
    ): R {
        val result = observation.span(waitStart(CacheWaitReason.LocalSingleFlight, CacheLoadRole.Joiner)) {
            attempt.wait { deferred.await() }
        }
        @Suppress("UNCHECKED_CAST")
        return result as R
    }

    private suspend fun removeLocalFlight(key: Any, deferred: CompletableDeferred<Any?>) {
        fun removeOwnedFlight() {
            if (inFlightLoads[key] === deferred) inFlightLoads.remove(key)
        }

        if (inFlightMutex.tryLock()) {
            try {
                removeOwnedFlight()
            } finally {
                inFlightMutex.unlock()
            }
        } else {
            withContext(NonCancellable) {
                inFlightMutex.withLock { removeOwnedFlight() }
            }
        }
    }

    /**
     * Polling checks belong before a new ownership attempt. Once ownership is acquired, a loader
     * that rechecks under its partition mutex owns the final read, so its snapshot can be reused.
     * [initialMiss] skips only the first polling read; it never skips the owned load's recheck.
     */
    private suspend fun <R> runLeasedSingleFlight(
        store: AdmissionAwareDistributedSingleFlightStore,
        key: String,
        limiter: LoadLimiter?,
        execution: CacheExecution,
        attempt: LoadAttempt,
        observation: Observer,
        readCached: suspend () -> R?,
        loadAndSave: suspend () -> R,
        initialMiss: Boolean = false,
        loadRechecks: Boolean = false,
    ): R {
        var redisWaitStarted = false
        var redisWaitDurationNanos = 0L
        var recheck = !initialMiss
        try {
            while (true) {
                if (recheck) attempt.wait { readCached() }?.let { return it }
                recheck = true
                val permit = acquirePermit(limiter, execution, observation, attempt)
                var lease: DistributedLoadLease? = null
                try {
                    if (permit != null && (!initialMiss || permit.wasQueued)) {
                        attempt.wait { readCached() }?.let { return it }
                    }
                    // Capture ownership inside the timed block, so a timeout at its return cannot lose it.
                    attempt.wait { store.tryAcquireDistributedLoadLease(key, attempt.lockLease).also { lease = it } }
                    if (lease != null) {
                        return withPermitContext(permit) {
                            if (loadRechecks) loadAndSave()
                            else attempt.execute { readCached() } ?: loadAndSave()
                        }
                    }
                } finally {
                    permit?.release()
                    attempt.cleanup(listOfNotNull(lease))
                }
                if (observation.enabled && !redisWaitStarted) {
                    // Only the poll intervals count. Lease attempts, rechecks and admission have their own timing.
                    observation.event {
                        CacheEvent.WaitStarted(CacheWaitReason.RedisSingleFlight, CacheLoadRole.Joiner)
                    }
                    redisWaitStarted = true
                }
                val pollStarted = if (observation.enabled) System.nanoTime() else 0L
                try {
                    attempt.wait { delay(DefaultDistributedPollInterval) }
                } finally {
                    if (observation.enabled) redisWaitDurationNanos += elapsedSince(pollStarted)
                }
            }
        } finally {
            if (redisWaitStarted) {
                observation.event {
                    CacheEvent.WaitCompleted(
                        CacheWaitReason.RedisSingleFlight, CacheLoadRole.Joiner, redisWaitDurationNanos.coerceAtLeast(0L),
                    )
                }
            }
        }
    }

    private suspend fun <R> runDistributedSingleFlight(
        store: KacheableStore,
        key: String,
        resilience: CacheResilienceConfig,
        attempt: LoadAttempt,
        observation: Observer,
        readCached: suspend () -> R?,
        loadAndSave: suspend () -> R,
    ): R {
        val distributedStore = store as? DistributedSingleFlightStore
            ?: throw IllegalStateException(
                "Cache '$key' is configured with Redis single-flight, but ${store::class.java.name} " +
                    "does not implement DistributedSingleFlightStore.",
            )

        var loaderDurationNanos = 0L
        var loaderExecuted = false
        val waitStarted = TimeSource.Monotonic.markNow()
        if (observation.enabled) {
            observation.event {
                CacheEvent.WaitStarted(CacheWaitReason.RedisSingleFlight, CacheLoadRole.Joiner)
            }
        }
        val started = if (observation.enabled) System.nanoTime() else 0L
        return try {
            val result = distributedStore.runWithDistributedSingleFlight(
                key = key,
                lockLease = attempt.lockLease,
                waitTimeout = minOf(resilience.loadTimeout ?: attempt.remainingWait, attempt.remainingWait),
                pollInterval = DefaultDistributedPollInterval,
                readCached = readCached,
                loadAndSave = {
                    // The compatibility SPI runs its own wait loop. Do not reset the remaining
                    // coordination allowance when that loop hands ownership to local admission.
                    attempt.accountDistributedWait(waitStarted.elapsedNow())
                    loaderExecuted = true
                    if (!observation.enabled) loadAndSave() else {
                        val loaderStarted = System.nanoTime()
                        try { loadAndSave() }
                        finally { loaderDurationNanos = elapsedSince(loaderStarted) }
                    }
                },
            )
            if (!loaderExecuted) attempt.accountDistributedWait(waitStarted.elapsedNow())
            result
        } finally {
            if (observation.enabled) {
                val duration = (elapsedSince(started) - loaderDurationNanos).coerceAtLeast(0L)
                observation.event {
                    CacheEvent.WaitCompleted(CacheWaitReason.RedisSingleFlight, CacheLoadRole.Joiner, duration)
                }
            }
        }
    }

    companion object {
        private val DefaultDistributedPollInterval = 50.milliseconds
    }

    private class LoadLimiter(
        private val name: String,
        val config: LoadConcurrencyConfig,
    ) {
        private val mutex = Mutex()
        private val queue = ArrayDeque<QueuedLoad>()
        private var activeLoads = 0
        private var activeBackgroundLoads = 0
        private var foregroundGrantsWhileBackgroundWaits = 0

        suspend fun checkNotHeld() = HeldLoadAdmission.checkNotHeld(this, name)

        fun tryAcquire(execution: CacheExecution): LoadPermit? {
            if (!mutex.tryLock()) return null
            try {
                return if (grantImmediately(execution)) LoadPermit(this, execution) else null
            } finally {
                mutex.unlock()
            }
        }

        suspend fun acquire(
            execution: CacheExecution,
            observation: Observer,
        ): LoadPermit {
            HeldLoadAdmission.checkNotHeld(this, name)
            var granted: List<QueuedLoad>? = null
            val queuedLoad = try {
                mutex.withLock {
                    if (grantImmediately(execution)) null else {
                        if (config.maxQueuedLoads?.let { queue.size >= it } == true) {
                            throw CacheLoadRejectedException(
                                "Load concurrency '$name' rejected a load because its queue is full.",
                            )
                        }
                        QueuedLoad(execution).also {
                            queue.addLast(it)
                            granted = drainQueue()
                        }
                    }
                }
            } catch (rejected: CacheLoadRejectedException) {
                observation.event(resilienceFailure(CacheResilienceStage.Coordination, CacheResilienceResult.Failure))
                throw rejected
            }
            granted.completeGranted()
            if (queuedLoad == null) return LoadPermit(this, execution)

            // The queue already owns this entry. A throwing span start or end also needs rollback.
            try {
                observation.span(waitStart(CacheWaitReason.ConcurrencyLimit, CacheLoadRole.Leader)) {
                    val acquired = config.queueTimeout?.let { timeout ->
                        withTimeoutOrNull(timeout) {
                            queuedLoad.ready.await()
                            true
                        } ?: false
                    } ?: run {
                        queuedLoad.ready.await()
                        true
                    }
                    if (!acquired && !claimBoundaryGrantOrRemove(queuedLoad)) {
                        observation.event(resilienceFailure(CacheResilienceStage.Coordination, CacheResilienceResult.Timeout))
                        throw CacheLoadRejectedException(
                            "Load concurrency '$name' rejected a load after its queue timeout.",
                        )
                    }
                    currentCoroutineContext().ensureActive()
                }
                return LoadPermit(this, execution, wasQueued = true)
            } catch (failure: Throwable) {
                withContext(NonCancellable) { abandon(queuedLoad) }
                throw failure
            }
        }

        fun tryRelease(execution: CacheExecution): Boolean {
            if (!mutex.tryLock()) return false
            val granted = try {
                releaseAndDrain(execution)
            } finally {
                mutex.unlock()
            }
            granted.completeGranted()
            return true
        }

        suspend fun release(execution: CacheExecution) {
            val granted = mutex.withLock { releaseAndDrain(execution) }
            granted.completeGranted()
        }

        private fun releaseAndDrain(execution: CacheExecution): List<QueuedLoad>? {
            releaseGrant(execution)
            return drainQueue()
        }

        private suspend fun abandon(load: QueuedLoad) {
            val granted = mutex.withLock {
                when (load.state) {
                    QueueState.Queued -> {
                        queue.remove(load)
                        load.state = QueueState.Cancelled
                        drainQueue()
                    }

                    QueueState.Granted -> {
                        load.state = QueueState.Cancelled
                        releaseGrant(load.execution)
                        drainQueue()
                    }

                    QueueState.Cancelled -> null
                }
            }
            granted.completeGranted()
        }

        private suspend fun claimBoundaryGrantOrRemove(load: QueuedLoad): Boolean {
            var granted: List<QueuedLoad>? = null
            val claimed = mutex.withLock {
                when (load.state) {
                    QueueState.Queued -> {
                        queue.remove(load)
                        load.state = QueueState.Cancelled
                        granted = drainQueue()
                        false
                    }

                    QueueState.Granted -> true
                    QueueState.Cancelled -> false
                }
            }
            granted.completeGranted()
            return claimed
        }

        // Reserve capacity under the lock. A waiter can resume inline when its signal
        // completes, so publish the grants only after unlocking.
        private fun drainQueue(): List<QueuedLoad>? {
            var granted: MutableList<QueuedLoad>? = null
            while (activeLoads < config.maxConcurrentLoads) {
                val background = queue.firstOrNull {
                    it.execution == CacheExecution.Background && canGrant(it.execution)
                }
                val foreground = queue.firstOrNull {
                    it.execution == CacheExecution.Foreground && canGrant(it.execution)
                }
                val next = when {
                    foreground == null -> background
                    background == null -> foreground
                    foregroundGrantsWhileBackgroundWaits >= ForegroundGrantBurst -> background
                    else -> foreground
                } ?: break

                queue.remove(next)
                next.state = QueueState.Granted
                recordGrant(
                    next.execution,
                    backgroundWaiting = background != null && next.execution == CacheExecution.Foreground,
                )
                val ready = granted ?: ArrayList<QueuedLoad>(1).also { granted = it }
                ready.add(next)
            }
            return granted
        }

        private fun List<QueuedLoad>?.completeGranted() {
            if (this == null) return
            for (load in this) load.ready.complete(Unit)
        }

        private fun grantImmediately(execution: CacheExecution): Boolean {
            if (queue.isNotEmpty() || !canGrant(execution)) return false
            recordGrant(execution, backgroundWaiting = false)
            return true
        }

        private fun canGrant(execution: CacheExecution): Boolean {
            if (activeLoads >= config.maxConcurrentLoads) return false
            if (execution != CacheExecution.Background) return true
            val backgroundLimit = config.maxConcurrentBackgroundLoads ?: config.maxConcurrentLoads
            return activeBackgroundLoads < backgroundLimit
        }

        private fun recordGrant(
            execution: CacheExecution,
            backgroundWaiting: Boolean,
        ) {
            activeLoads++
            if (execution == CacheExecution.Background) {
                activeBackgroundLoads++
                foregroundGrantsWhileBackgroundWaits = 0
            } else if (backgroundWaiting) {
                foregroundGrantsWhileBackgroundWaits++
            } else {
                foregroundGrantsWhileBackgroundWaits = 0
            }
        }

        private fun releaseGrant(execution: CacheExecution) {
            activeLoads = (activeLoads - 1).coerceAtLeast(0)
            if (execution == CacheExecution.Background) {
                activeBackgroundLoads = (activeBackgroundLoads - 1).coerceAtLeast(0)
            }
        }

        private class QueuedLoad(
            val execution: CacheExecution,
            val ready: CompletableDeferred<Unit> = CompletableDeferred(),
            var state: QueueState = QueueState.Queued,
        )

        private enum class QueueState {
            Queued,
            Granted,
            Cancelled,
        }

        private companion object {
            const val ForegroundGrantBurst = 8
        }
    }

    private class LoadPermit(
        private val limiter: LoadLimiter,
        private val execution: CacheExecution,
        val wasQueued: Boolean = false,
    ) {
        private val admission = HeldLoadAdmission(limiter)

        suspend fun <R> withContext(block: suspend () -> R): R = admission.withContext(block)

        suspend fun release() {
            if (admission.release() && !limiter.tryRelease(execution)) {
                withContext(NonCancellable) { limiter.release(execution) }
            }
        }
    }
}

private class CacheExecutionContext(
    val execution: CacheExecution,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<CacheExecutionContext>
}

// Keep emitting this subclass so existing JVM callers can still catch the original type.
class CacheLoadTimeoutException(message: String) : com.github.dave08.kacheable.CacheLoadTimeoutException(message)
