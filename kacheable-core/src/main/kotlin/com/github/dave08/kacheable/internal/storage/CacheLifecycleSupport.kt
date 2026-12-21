package com.github.dave08.kacheable.internal.storage

import com.github.dave08.kacheable.internal.enabled
import com.github.dave08.kacheable.CacheConfig
import com.github.dave08.kacheable.CacheExecution
import com.github.dave08.kacheable.CacheLoadTimeoutException
import com.github.dave08.kacheable.CacheLoadTrigger
import com.github.dave08.kacheable.CacheMissPolicy
import com.github.dave08.kacheable.CacheOutcome
import com.github.dave08.kacheable.CacheReadAttempt
import com.github.dave08.kacheable.CacheRefreshPolicy
import com.github.dave08.kacheable.LoadConcurrencyGroup
import com.github.dave08.kacheable.Observer
import com.github.dave08.kacheable.internal.CacheLoadCoordinator
import com.github.dave08.kacheable.internal.backgroundStep
import com.github.dave08.kacheable.internal.loaderStart
import com.github.dave08.kacheable.store.KacheableStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Shared miss, refresh, coordination, and telemetry lifecycle for one scalar cache entry. */
internal suspend fun <R> invokeCacheLifecycle(
    cacheName: String,
    entryKey: String,
    store: KacheableStore,
    config: CacheConfig?,
    loadCoordinator: CacheLoadCoordinator,
    loadConcurrency: LoadConcurrencyGroup?,
    backgroundScope: () -> CoroutineScope,
    missPolicy: CacheMissPolicy<R>,
    refreshPolicy: CacheRefreshPolicy<R>,
    observation: Observer,
    restoreCached: (suspend () -> Unit)?,
    readCached: suspend (Observer, CacheReadAttempt) -> CachedValue<R>?,
    save: suspend (Observer, R) -> Unit,
    load: suspend (previous: R?) -> R,
): R {
    suspend fun returnCachedOrRefresh(cachedRead: CachedValue<R>): R {
        if (refreshPolicy !is CacheRefreshPolicy.RefreshIf) {
            observation.event(CacheOutcome.CachedValue)
            return cachedRead.value
        }
        var latestCached = cachedRead.value
        val observed = applyRefreshPolicy(
            cached = cachedRead.value,
            cacheName = cacheName,
            entryKey = entryKey,
            store = store,
            config = config,
            loadCoordinator = loadCoordinator,
            loadConcurrency = loadConcurrency,
            backgroundScope = backgroundScope,
            refreshPolicy = refreshPolicy,
            observation = observation,
            loadAndSave = { span, execution ->
                loadAndSaveObserved(span, CacheLoadTrigger.Refresh, execution, { load(latestCached) }, save)
            },
            readFreshCached = { span ->
                readCached(span, CacheReadAttempt.SingleFlightRecheck)
                    ?.also { latestCached = it.value }
                    ?.takeUnless { refreshPolicy.isStale(it.value) }
            },
            latestCached = { latestCached },
        )
        observation.event(observed.result)
        return observed.value
    }

    readCached(observation, CacheReadAttempt.Hot)?.let { return returnCachedOrRefresh(it) }
    restoreCached?.let { restore ->
        restore()
        readCached(observation, CacheReadAttempt.AfterSnapshot)?.let { return returnCachedOrRefresh(it) }
    }

    val observed = applyMissPolicy(
        cacheName = cacheName,
        entryKey = entryKey,
        store = store,
        config = config,
        loadCoordinator = loadCoordinator,
        loadConcurrency = loadConcurrency,
        backgroundScope = backgroundScope,
        observation = observation,
        missPolicy = missPolicy,
        readCached = { span -> readCached(span, CacheReadAttempt.SingleFlightRecheck) },
        loadAndSave = { span, execution ->
            loadAndSaveObserved(span, CacheLoadTrigger.Miss, execution, { load(null) }, save)
        },
    )
    observation.event(observed.result)
    return observed.value
}

private suspend fun <R> applyMissPolicy(
    cacheName: String,
    entryKey: String,
    store: KacheableStore,
    config: CacheConfig?,
    loadCoordinator: CacheLoadCoordinator,
    loadConcurrency: LoadConcurrencyGroup?,
    backgroundScope: () -> CoroutineScope,
    observation: Observer,
    missPolicy: CacheMissPolicy<R>,
    readCached: suspend (Observer) -> CachedValue<R>?,
    loadAndSave: suspend (Observer, CacheExecution) -> CachedValue<R>,
): ObservedValue<R> = when (missPolicy) {
    is CacheMissPolicy.Load -> loadWithPolicy(
        cacheName = cacheName,
        entryKey = entryKey,
        store = store,
        config = config,
        loadCoordinator = loadCoordinator,
        loadConcurrency = loadConcurrency,
        observation = observation,
        trigger = CacheLoadTrigger.Miss,
        execution = CacheExecution.Foreground,
        readCached = readCached,
        loadAndSave = loadAndSave,
        onFailure = missPolicy.fallbackOnFailure?.let { fallback ->
            { error -> ObservedValue(fallback(error), CacheOutcome.FailureFallback) }
        },
    )

    is CacheMissPolicy.LoadInBackground -> {
        val fallback = missPolicy.fallback()
        backgroundScope().launchBackgroundLoad {
            observation.span(CacheLoadTrigger.Miss.backgroundStep) { child ->
                loadWithPolicy(
                    cacheName = cacheName,
                    entryKey = entryKey,
                    store = store,
                    config = config,
                    loadCoordinator = loadCoordinator,
                    loadConcurrency = loadConcurrency,
                    observation = child,
                    trigger = CacheLoadTrigger.Miss,
                    execution = CacheExecution.Background,
                    readCached = readCached,
                    loadAndSave = loadAndSave,
                )
            }
        }
        ObservedValue(fallback, CacheOutcome.BackgroundFallback)
    }
}

private suspend fun <R> applyRefreshPolicy(
    cached: R,
    cacheName: String,
    entryKey: String,
    store: KacheableStore,
    config: CacheConfig?,
    loadCoordinator: CacheLoadCoordinator,
    loadConcurrency: LoadConcurrencyGroup?,
    backgroundScope: () -> CoroutineScope,
    refreshPolicy: CacheRefreshPolicy.RefreshIf<R>,
    observation: Observer,
    loadAndSave: suspend (Observer, CacheExecution) -> CachedValue<R>,
    readFreshCached: suspend (Observer) -> CachedValue<R>?,
    latestCached: () -> R,
): ObservedValue<R> = when {
    !refreshPolicy.isStale(cached) -> ObservedValue(cached, CacheOutcome.CachedValue)
    refreshPolicy.inBackground -> {
        backgroundScope().launchBackgroundLoad {
            observation.span(CacheLoadTrigger.Refresh.backgroundStep) { child ->
                loadWithPolicy(
                    cacheName = cacheName,
                    entryKey = entryKey,
                    store = store,
                    config = config,
                    loadCoordinator = loadCoordinator,
                    loadConcurrency = loadConcurrency,
                    observation = child,
                    trigger = CacheLoadTrigger.Refresh,
                    execution = CacheExecution.Background,
                    readCached = readFreshCached,
                    loadAndSave = loadAndSave,
                )
            }
        }
        ObservedValue(cached, CacheOutcome.Stale)
    }
    else -> loadWithPolicy(
        cacheName = cacheName,
        entryKey = entryKey,
        store = store,
        config = config,
        loadCoordinator = loadCoordinator,
        loadConcurrency = loadConcurrency,
        observation = observation,
        trigger = CacheLoadTrigger.Refresh,
        execution = CacheExecution.Foreground,
        readCached = readFreshCached,
        loadAndSave = loadAndSave,
        onFailure = { ObservedValue(latestCached(), CacheOutcome.Stale) },
    )
}

private suspend fun <R> loadWithPolicy(
    cacheName: String,
    entryKey: String,
    store: KacheableStore,
    config: CacheConfig?,
    loadCoordinator: CacheLoadCoordinator,
    loadConcurrency: LoadConcurrencyGroup?,
    observation: Observer,
    trigger: CacheLoadTrigger,
    execution: CacheExecution,
    readCached: suspend (Observer) -> CachedValue<R>?,
    loadAndSave: suspend (Observer, CacheExecution) -> CachedValue<R>,
    onFailure: (suspend (Throwable) -> ObservedValue<R>)? = null,
): ObservedValue<R> {
    val resilience = loadCoordinator.resilienceFor(config)
    return try {
        val loaded = loadCoordinator.load(
            cacheName = cacheName,
            entryKey = entryKey,
            store = store,
            config = config,
            observation = observation,
            loadConcurrencyGroup = loadConcurrency,
            execution = execution,
            readCached = readCached,
            loadAndSave = loadAndSave,
        )
        ObservedValue(
            loaded.value,
            if (trigger == CacheLoadTrigger.Refresh) CacheOutcome.Refreshed else CacheOutcome.Loaded,
        )
    } catch (t: TimeoutCancellationException) {
        currentCoroutineContext().ensureActive()
        (if (resilience.staleOnTimeout) readCached(observation) else null)
            ?.let { ObservedValue(it.value, CacheOutcome.Stale) }
            ?: onFailure?.invoke(t) ?: throw t
    } catch (t: CacheLoadTimeoutException) {
        (if (resilience.staleOnTimeout) readCached(observation) else null)
            ?.let { ObservedValue(it.value, CacheOutcome.Stale) }
            ?: onFailure?.invoke(t) ?: throw t
    } catch (t: CancellationException) {
        throw t
    } catch (t: Throwable) {
        (if (resilience.staleOnFailure) readCached(observation) else null)
            ?.let { ObservedValue(it.value, CacheOutcome.Stale) }
            ?: onFailure?.invoke(t) ?: throw t
    }
}

private suspend inline fun <R> loadAndSaveObserved(
    observation: Observer,
    trigger: CacheLoadTrigger,
    execution: CacheExecution,
    crossinline load: suspend () -> R,
    save: suspend (Observer, R) -> Unit,
): CachedValue<R> {
    val result = if (!observation.enabled) load() else observation.span(loaderStart(trigger, execution)) {
        load().also { currentCoroutineContext().ensureActive() }
    }
    currentCoroutineContext().ensureActive()
    save(observation, result)
    return CachedValue(result)
}

/** Let the worker scope observe failures before isolating them from the foreground caller. */
internal inline fun CoroutineScope.launchBackgroundLoad(crossinline load: suspend () -> Unit) {
    launch {
        try {
            load()
        } catch (_: TimeoutCancellationException) {
            // An individual background timeout leaves the foreground fallback usable.
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            // Failed background loads and writes must not cancel sibling work.
        }
    }
}

private data class ObservedValue<R>(
    val value: R,
    val result: CacheOutcome,
)
