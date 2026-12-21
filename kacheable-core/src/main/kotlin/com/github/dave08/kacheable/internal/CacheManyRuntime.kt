package com.github.dave08.kacheable.internal

import com.github.dave08.kacheable.CacheConfig
import com.github.dave08.kacheable.CacheEntry
import com.github.dave08.kacheable.CacheExecution
import com.github.dave08.kacheable.CacheLoadContext
import com.github.dave08.kacheable.CacheLoadTimeoutException
import com.github.dave08.kacheable.CacheLoadTrigger
import com.github.dave08.kacheable.CacheManyRef
import com.github.dave08.kacheable.CacheMissPolicy
import com.github.dave08.kacheable.CacheNamingStrategy
import com.github.dave08.kacheable.CacheOutcome
import com.github.dave08.kacheable.CacheReadAttempt
import com.github.dave08.kacheable.CacheRefreshPolicy
import com.github.dave08.kacheable.LoadIncomplete
import com.github.dave08.kacheable.KeyPart
import com.github.dave08.kacheable.Observer
import com.github.dave08.kacheable.UnresolvedCacheKeyException
import com.github.dave08.kacheable.internal.snapshot.CacheSnapshotCoordinator
import com.github.dave08.kacheable.internal.storage.CachedValue
import com.github.dave08.kacheable.internal.storage.SelectedEntryStorage
import com.github.dave08.kacheable.internal.storage.hash.PartitionLoaderAdmission
import com.github.dave08.kacheable.internal.storage.launchBackgroundLoad
import com.github.dave08.kacheable.store.KacheableStore
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Groups loader work; per-entry representation and publication live in the storage adapter. */
internal class CacheManyRuntime(
    private val store: KacheableStore,
    private val configs: Map<String, CacheConfig>,
    private val naming: CacheNamingStrategy,
    private val coordinator: CacheLoadCoordinator,
    private val snapshots: CacheSnapshotCoordinator?,
    private val backgroundScope: () -> CoroutineScope,
    private val loaderAdmission: PartitionLoaderAdmission? = null,
) {
    suspend fun <K, V, P : KeyPart<K>> load(
        ref: CacheManyRef<K, V, P>,
        missPolicy: CacheMissPolicy<V>,
        refreshPolicy: CacheRefreshPolicy<V>,
        storeResultIf: (V) -> Boolean,
        block: suspend (List<K>, CacheLoadContext<K, V, P>) -> Map<K, V>,
    ): Map<K, V> {
        val requested = ref.keys.distinct()
        if (requested.isEmpty()) return emptyMap()
        val firstEntry = ref.entry(requested.first())
        val first = firstEntry.entryRef
        val config = configs[first.name]

        suspend fun execute(observation: Observer): Map<K, V> {
            val storage = SelectedEntryStorage(requested, firstEntry, ref.entry, store, naming, config)
            val representatives = requested.associateByFirst(storage::identity)
            val keys = representatives.values.toList()
            val initial = storage.read(keys, CacheReadAttempt.Hot, observation).toMutableMap()
            val unrestored = keys.filterNot(initial::containsKey)
            if (snapshots != null && unrestored.isNotEmpty()) {
                unrestored.forEach { snapshots.restoreEntry(first.name, storage.address(it)) }
                initial.putAll(storage.read(unrestored, CacheReadAttempt.AfterSnapshot, observation))
            }
            val missing = keys.filterNot(initial::containsKey)
            val stale = if (refreshPolicy is CacheRefreshPolicy.RefreshIf)
                keys.filter { key -> initial[key]?.let { refreshPolicy.isStale(it.value) } == true }
            else emptyList()
            val result = initial.toMutableMap()

            suspend fun runLoad(
                selected: List<K>,
                trigger: CacheLoadTrigger,
                execution: CacheExecution,
                observation: Observer,
            ): BatchRunResult<K, V> {
                if (selected.isEmpty()) return BatchRunResult(emptyMap(), null)
                val byIdentity = selected.associateBy(storage::identity)
                val latest = initial.toMutableMap()
                val completed = linkedMapOf<K, CachedValue<V>>()
                val entryFailures = linkedMapOf<K, Throwable>()
                var failure: Throwable? = null
                var usedFallback = false
                var usedStale = false
                try {
                    val loaded = coordinator.loadMany(
                        cacheName = first.name,
                        entryKeys = byIdentity.keys,
                        store = store,
                        config = config,
                        observation = observation,
                        loadConcurrencyGroup = first.loadConcurrency.takeIf { loaderAdmission == null },
                        execution = execution,
                        onEntryResolved = { identity, value -> completed[byIdentity.getValue(identity)] = value },
                        onEntryFailure = { identity, error -> entryFailures[byIdentity.getValue(identity)] = error },
                        readCached = { identities ->
                            val current = storage.read(identities.map(byIdentity::getValue), CacheReadAttempt.SingleFlightRecheck, observation)
                            latest.putAll(current)
                            current.filterValues { cached -> trigger != CacheLoadTrigger.Refresh ||
                                refreshPolicy !is CacheRefreshPolicy.RefreshIf || !refreshPolicy.isStale(cached.value)
                            }.mapKeys { (key, _) -> storage.identity(key) }
                        },
                        loadAndSave = { identities, effectiveExecution ->
                            val requested = identities.map(byIdentity::getValue)
                            val context = SelectedLoadContext(ref.keyPart) { siblingKeys ->
                                storage.read(siblingKeys, CacheReadAttempt.PartitionContext, observation)
                            }
                            suspend fun loadBatch(): Map<K, V> = observation.span(loaderStart(trigger, effectiveExecution)) { step ->
                                val returned = block(requested, context)
                                currentCoroutineContext().ensureActive()
                                returned.toMap().also { loaded ->
                                    require(loaded.keys.all { it in requested }) { "Batch loader returned an unrequested key." }
                                    if (!requested.all(loaded::containsKey)) step.event(LoadIncomplete)
                                }
                            }
                            val values = try {
                                if (loaderAdmission == null) loadBatch() else {
                                    lateinit var loaded: Map<K, V>
                                    loaderAdmission.run(first.name, first.loadConcurrency, observation) { loaded = loadBatch() }
                                    loaded
                                }
                            } finally { context.close() }
                            currentCoroutineContext().ensureActive()
                            storage.publish(values, storeResultIf, observation)
                            values.forEach { (key, value) -> completed[key] = CachedValue(value) }
                            values.mapKeys { (key, _) -> storage.identity(key) }.mapValues { CachedValue(it.value) }
                        },
                    )
                    loaded.forEach { (identity, value) -> completed[byIdentity.getValue(identity)] = value }
                } catch (error: TimeoutCancellationException) {
                    currentCoroutineContext().ensureActive()
                    failure = error
                } catch (error: CancellationException) { throw error }
                catch (error: Throwable) { failure = error }

                val resilience = coordinator.resilienceFor(config)
                fun failureFor(key: K): Throwable? = entryFailures[key] ?: failure
                fun allowsStale(error: Throwable?): Boolean = when (error) {
                    is TimeoutCancellationException,
                    is CacheLoadTimeoutException,
                    -> resilience.staleOnTimeout

                    null -> false
                    else -> resilience.staleOnFailure
                }
                val recoveryKeys = selected.filterNot(completed::containsKey).filter { key ->
                    when (val error = failureFor(key)) {
                        is TimeoutCancellationException, is CacheLoadTimeoutException -> resilience.staleOnTimeout
                        null -> false
                        // An ordinary failed refresh may prefer a concurrently published value.
                        else -> trigger == CacheLoadTrigger.Refresh || allowsStale(error)
                    }
                }
                if (recoveryKeys.isNotEmpty()) {
                    val recovered = storage.read(recoveryKeys, CacheReadAttempt.SingleFlightRecheck, observation)
                    latest.putAll(recovered)
                    val accepted = recovered.filterKeys { allowsStale(failureFor(it)) }
                    completed.putAll(accepted)
                    usedStale = accepted.isNotEmpty()
                }

                for (key in selected.filterNot(completed::containsKey)) {
                    val previous = latest[key]
                    if (trigger == CacheLoadTrigger.Refresh && previous != null) {
                        completed[key] = previous
                        usedStale = true
                    } else if (missPolicy is CacheMissPolicy.Load && missPolicy.fallbackOnFailure != null) {
                        completed[key] = CachedValue(missPolicy.fallbackOnFailure.invoke(failureFor(key) ?: UnresolvedCacheKeyException(key)))
                        usedFallback = true
                    }
                }
                selected.filterNot(completed::containsKey).firstNotNullOfOrNull(::failureFor)?.let { throw it }
                val outcome = when {
                    usedFallback -> CacheOutcome.FailureFallback
                    usedStale -> CacheOutcome.Stale
                    trigger == CacheLoadTrigger.Refresh -> CacheOutcome.Refreshed
                    else -> CacheOutcome.Loaded
                }
                return BatchRunResult(completed, outcome)
            }

            fun background(selected: List<K>, trigger: CacheLoadTrigger) {
                if (selected.isEmpty()) return
                backgroundScope().launchBackgroundLoad {
                    observation.span(trigger.backgroundStep) { child ->
                        runLoad(selected, trigger, CacheExecution.Background, child)
                    }
                }
            }

            var foregroundOutcome: CacheOutcome? = null
            if (missPolicy is CacheMissPolicy.LoadInBackground) {
                missing.forEach { result[it] = CachedValue(missPolicy.fallback()) }
                background(missing, CacheLoadTrigger.Miss)
            } else {
                val loaded = runLoad(missing, CacheLoadTrigger.Miss, CacheExecution.Foreground, observation)
                result.putAll(loaded.values)
                foregroundOutcome = foregroundOutcome.combine(loaded.outcome)
            }
            if (refreshPolicy is CacheRefreshPolicy.RefreshIf && refreshPolicy.inBackground)
                background(stale, CacheLoadTrigger.Refresh)
            else {
                val refreshed = runLoad(stale, CacheLoadTrigger.Refresh, CacheExecution.Foreground, observation)
                result.putAll(refreshed.values)
                foregroundOutcome = foregroundOutcome.combine(refreshed.outcome)
            }

            observation.event(when {
                keys.any { !result.containsKey(it) } -> CacheOutcome.Failed
                missPolicy is CacheMissPolicy.LoadInBackground && missing.isNotEmpty() -> CacheOutcome.BackgroundFallback
                refreshPolicy is CacheRefreshPolicy.RefreshIf && refreshPolicy.inBackground && stale.isNotEmpty() ->
                    CacheOutcome.Stale
                foregroundOutcome != null -> foregroundOutcome
                else -> CacheOutcome.CachedValue
            })
            return buildMap {
                ref.keys.forEach { key -> result[representatives.getValue(storage.identity(key))]?.let { put(key, it.value) } }
            }
        }

        val observer = currentObserver()
        if (!observer.enabled) return execute(observer)
        return observer.span(first.operationStart) { execute(it) }
    }
}

internal class SelectedLoadContext<K, V, P : KeyPart<K>>(
    override val keyPart: P,
    private val read: suspend (List<K>) -> Map<K, CachedValue<V>>,
) : CacheLoadContext<K, V, P>() {
    private val active = AtomicBoolean(true)
    fun close() { active.set(false) }
    override suspend fun entry(key: K): CacheEntry<V> {
        val found = entries(listOf(key))
        return if (found.containsKey(key)) CacheEntry.Present(found.getValue(key)) else CacheEntry.Missing
    }
    override suspend fun entries(keys: Iterable<K>): Map<K, V> {
        check(active.get()) { "Cache contexts are valid only during their loader attempt." }
        val result = read(keys.toList()).mapValues { it.value.value }
        check(active.get()) { "Cache contexts are valid only during their loader attempt." }
        return result
    }
}

private data class BatchRunResult<K, V>(
    val values: Map<K, CachedValue<V>>,
    val outcome: CacheOutcome?,
)

private fun CacheOutcome?.combine(other: CacheOutcome?): CacheOutcome? {
    if (this == null) return other
    if (other == null) return this
    fun CacheOutcome.priority(): Int = when (this) {
        CacheOutcome.FailureFallback -> 4
        CacheOutcome.Stale -> 3
        CacheOutcome.Refreshed -> 2
        CacheOutcome.Loaded -> 1
        else -> 0
    }
    return if (priority() >= other.priority()) this else other
}

private fun <K, A> Iterable<K>.associateByFirst(address: (K) -> A): Map<A, K> =
    linkedMapOf<A, K>().also { result ->
        forEach { key ->
            val identity = address(key)
            if (!result.containsKey(identity)) result[identity] = key
        }
    }
