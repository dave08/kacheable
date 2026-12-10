package kacheable

import com.github.dave08.kacheable.CacheConfig
import com.github.dave08.kacheable.CacheCoordination
import com.github.dave08.kacheable.CachePartitionPolicy
import com.github.dave08.kacheable.CachePublication
import com.github.dave08.kacheable.InMemoryCacheTelemetry
import com.github.dave08.kacheable.CacheResilienceConfig
import com.github.dave08.kacheable.Kacheable
import com.github.dave08.kacheable.LoadConcurrencyConfig
import com.github.dave08.kacheable.SingleFlightMode
import com.github.dave08.kacheable.cache
import com.github.dave08.kacheable.cacheKey
import com.github.dave08.kacheable.exact
import com.github.dave08.kacheable.keyPart
import com.github.dave08.kacheable.loadConcurrencyGroup
import com.github.dave08.kacheable.partitioned
import com.github.dave08.kacheable.returns
import com.github.dave08.kacheable.store.InMemoryKacheableStore
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.testScope
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlin.time.Duration.Companion.milliseconds

private const val PAYLOAD = "example-cache-payload-for-a-stored-report-row"
private const val HOT_ITERATIONS = 100_000
private const val COLD_ITERATIONS = 30_000
private const val BATCH_ITERATIONS = 3_000
private const val BATCH_SIZE = 8
private const val WAVE_COUNT = 250
private const val WAVE_SIZE = 12
private const val CAPACITY = 4
private const val SUSPENDING_ITERATIONS = 160
private const val MEASURE_ROUNDS = 7
private const val WARMUP_ROUNDS = 4

val DeadlineMemoryPerformanceSpec by testSuite(testConfig = TestConfig.testScope(isEnabled = false)) {
    test("existing stored paths with no network and real coroutine scheduling") {
        val id = keyPart<Int>("id")
        val partition = keyPart<Int>("partition")
        val admission = loadConcurrencyGroup("memory-perf-admission", LoadConcurrencyConfig(CAPACITY))
        val noneKey = cacheKey("memory-perf-none", returns<String>(), key = exact(id))
        val groupedKey = cacheKey(
            "memory-perf-grouped", returns<String>(), key = exact(id), loadConcurrency = admission,
        )
        val groupedHash = cacheKey(
            "memory-perf-grouped-hash", returns<String>(), key = partitioned(partition, id), loadConcurrency = admission,
        )
        val none = MemoryRuntime(SingleFlightMode.None)
        val local = MemoryRuntime(SingleFlightMode.Local)

        val hotString = noneKey(-1)
        val hotHash = groupedHash(1, -1)
        none.cache.cache(hotString) { PAYLOAD }
        local.cache.cache(hotHash) { PAYLOAD }
        measureMemory("memory-hot-string-none", HOT_ITERATIONS) {
            repeat(HOT_ITERATIONS) { check(none.cache.cache(hotString) { error("Expected a string hit") } == PAYLOAD) }
        }
        measureMemory("memory-hot-hash-local-group", HOT_ITERATIONS) {
            repeat(HOT_ITERATIONS) { check(local.cache.cache(hotHash) { error("Expected a hash hit") } == PAYLOAD) }
        }

        val noneScalarRefs = (0 until COLD_ITERATIONS).map { noneKey(it) }
        val localScalarRefs = (0 until COLD_ITERATIONS).map { groupedKey(it) }
        measureMemory("memory-cold-scalar-none", COLD_ITERATIONS, beforeRound = none::clearStrings) {
            var loaded = 0
            noneScalarRefs.forEach { ref -> check(none.cache.cache(ref) { loaded++; PAYLOAD } == PAYLOAD) }
            check(loaded == COLD_ITERATIONS)
        }
        measureMemory("memory-cold-scalar-local-group", COLD_ITERATIONS, beforeRound = local::clearStrings) {
            var loaded = 0
            localScalarRefs.forEach { ref -> check(local.cache.cache(ref) { loaded++; PAYLOAD } == PAYLOAD) }
            check(loaded == COLD_ITERATIONS)
        }

        val batchKeys = (0 until BATCH_ITERATIONS).map { batch ->
            (batch * BATCH_SIZE until (batch + 1) * BATCH_SIZE).toList()
        }
        val noneBatches = batchKeys.map { noneKey.many(it) }
        val localBatches = batchKeys.map { groupedKey.many(it) }
        measureMemory("memory-cold-batch-none", BATCH_ITERATIONS, entriesPerCall = BATCH_SIZE, beforeRound = none::clearStrings) {
            var loaded = 0
            noneBatches.forEach { ref ->
                val results = none.cache.cache(ref) { missing, _ ->
                    loaded += missing.size
                    missing.associateWith { PAYLOAD }
                }
                check(results.size == BATCH_SIZE && results.values.first() == PAYLOAD)
            }
            check(loaded == BATCH_ITERATIONS * BATCH_SIZE)
        }
        measureMemory("memory-cold-batch-local-group", BATCH_ITERATIONS, entriesPerCall = BATCH_SIZE, beforeRound = local::clearStrings) {
            var loaded = 0
            localBatches.forEach { ref ->
                val results = local.cache.cache(ref) { missing, _ ->
                    loaded += missing.size
                    missing.associateWith { PAYLOAD }
                }
                check(results.size == BATCH_SIZE && results.values.first() == PAYLOAD)
            }
            check(loaded == BATCH_ITERATIONS * BATCH_SIZE)
        }

        val guardedName = "memory-perf-guarded"
        val guarded = cacheKey(guardedName, returns<String>(), partitioned(partition, id), loadConcurrency = admission)
        val guardedConfig = CacheConfig(
            guardedName,
            partition = CachePartitionPolicy.OnDemand(
                publication = CachePublication.IfAbsent, coordination = CacheCoordination.Partition,
            ),
            resilience = CacheResilienceConfig(singleFlight = SingleFlightMode.Local, loadTimeout = 5000.milliseconds),
        )
        lateinit var guardedCache: Kacheable
        measureMemory("memory-guarded-batch-telemetry", BATCH_ITERATIONS, entriesPerCall = BATCH_SIZE, beforeRound = {
            guardedCache = Kacheable(
                InMemoryKacheableStore(), configs = mapOf(guardedName to guardedConfig),
                telemetry = InMemoryCacheTelemetry(),
            )
        }) {
            var loaded = 0
            for (keys in batchKeys) {
                val values = guardedCache.cache(guarded.many(1, keys)) { missing, _ ->
                    loaded += missing.size
                    missing.associateWith { PAYLOAD }
                }
                check(values.size == BATCH_SIZE)
            }
            check(loaded == BATCH_ITERATIONS * BATCH_SIZE)
        }

        val queuedWaves = (0 until WAVE_COUNT).map { wave ->
            (wave * WAVE_SIZE until (wave + 1) * WAVE_SIZE).map { groupedKey(it) }
        }
        measureMemory("memory-contended-local-group", WAVE_COUNT * WAVE_SIZE, beforeRound = local::clearStrings) {
            for (refs in queuedWaves) coroutineScope {
                val release = CompletableDeferred<Unit>()
                val started = AtomicInteger()
                val calls = refs.map { ref ->
                    async(start = CoroutineStart.UNDISPATCHED) {
                        local.cache.cache(ref) {
                            started.incrementAndGet()
                            release.await()
                            PAYLOAD
                        }
                    }
                }
                check(started.get() == CAPACITY) { "Expected all admission slots occupied before release" }
                release.complete(Unit)
                check(calls.awaitAll().all { it == PAYLOAD })
                check(started.get() == WAVE_SIZE)
            }
        }

        val sharedWaveRefs = (0 until WAVE_COUNT).map { groupedKey(it) }
        measureMemory("memory-contended-local-single-flight", WAVE_COUNT * WAVE_SIZE, beforeRound = local::clearStrings) {
            for (ref in sharedWaveRefs) coroutineScope {
                val release = CompletableDeferred<Unit>()
                val started = AtomicInteger()
                val calls = List(WAVE_SIZE) {
                    async(start = CoroutineStart.UNDISPATCHED) {
                        local.cache.cache(ref) {
                            started.incrementAndGet()
                            release.await()
                            PAYLOAD
                        }
                    }
                }
                check(started.get() == 1) { "Expected one loader before release" }
                release.complete(Unit)
                check(calls.awaitAll().all { it == PAYLOAD })
                check(started.get() == 1) { "Expected one loader for all callers" }
            }
        }

        measureMemory("memory-suspending-loader-none", SUSPENDING_ITERATIONS, beforeRound = none::clearStrings) {
            var loaded = 0
            noneScalarRefs.take(SUSPENDING_ITERATIONS).forEach { ref ->
                check(none.cache.cache(ref) {
                    loaded++
                    delay(1.milliseconds)
                    PAYLOAD
                } == PAYLOAD)
            }
            check(loaded == SUSPENDING_ITERATIONS)
        }
        measureMemory("memory-suspending-loader-local-group", SUSPENDING_ITERATIONS, beforeRound = local::clearStrings) {
            var loaded = 0
            localScalarRefs.take(SUSPENDING_ITERATIONS).forEach { ref ->
                check(local.cache.cache(ref) {
                    loaded++
                    delay(1.milliseconds)
                    PAYLOAD
                } == PAYLOAD)
            }
            check(loaded == SUSPENDING_ITERATIONS)
        }
    }
}

private class MemoryRuntime(singleFlight: SingleFlightMode) {
    private val store = InMemoryKacheableStore()
    val cache = Kacheable(store, defaultResilience = CacheResilienceConfig(singleFlight = singleFlight))

    // Between rounds there are no active requests. Keep setup outside measured time.
    fun clearStrings() = store.map.clear()
}

private suspend fun measureMemory(
    name: String,
    operations: Int,
    entriesPerCall: Int = 1,
    beforeRound: () -> Unit = {},
    round: suspend () -> Unit,
) {
    repeat(WARMUP_ROUNDS) {
        beforeRound()
        round()
    }
    val samples = List(MEASURE_ROUNDS) {
        beforeRound()
        val started = System.nanoTime()
        round()
        (System.nanoTime() - started).toDouble() / operations
    }
    val median = samples.sorted()[samples.size / 2]
    println(
        "KACHEABLE_PERF $name ns_per_op=${formatNs(median)} sample_operations=$operations " +
            "entries_per_call=$entriesPerCall samples=${samples.joinToString(",", transform = ::formatNs)}",
    )
}

private fun formatNs(value: Double): String = String.format(Locale.ROOT, "%.1f", value)
