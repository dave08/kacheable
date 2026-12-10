package kacheable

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
import com.github.dave08.kacheable.redis.RedisKacheableStore
import com.github.dave08.kacheable.returns
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.lettuce.core.ExperimentalLettuceCoroutinesApi
import io.lettuce.core.RedisClient
import io.lettuce.core.api.StatefulRedisConnection
import io.lettuce.core.api.coroutines
import io.lettuce.core.event.command.CommandListener
import io.lettuce.core.event.command.CommandStartedEvent
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

private const val EXPECTED_VALUE = "redis-acceptance-fixture-value"
private const val TIMING_ROUNDS = 5
private const val COMMAND_SAMPLE_CALLS = 160
private const val RAW_CONTROL_CALLS = 120
private const val REDIS_MARKER_KEY = "__kacheable:performance-container"

val DeadlineRedisPerformanceSpec by testSuite(testConfig = TestConfig.testScope(isEnabled = false)) {
    test("ordinary Redis hit and single-flight miss acceptance workload") {
        RedisBenchmarkFixture.start().use { redis ->
            val version = redis.commands.info("server").lineSequence().first { it.startsWith("redis_version:") }.trim()
            println(
                "KACHEABLE_REDIS_PERF_SETUP $version java=${System.getProperty("java.version")}" +
                    " arch=${System.getProperty("os.arch")} warmup_hit=500 warmup_miss=150" +
                    " timing_rounds=$TIMING_ROUNDS hit_calls_per_round=600 miss_calls_per_round=120" +
                    " command_sample_calls=$COMMAND_SAMPLE_CALLS single_caller=true" +
                    " endpoint=${if (redis.shared) "shared-loopback" else "standalone-fixture"}",
            )
            val timing = RedisWorkloads(RedisKacheableStore(redis.connection), "${redis.namespace}-timing")
            timing.prepare()
            val rawControls = timing.rawControls(redis.connection)
            for (scenario in timing.scenarios) {
                timing.run(scenario, if (scenario.hit) 500 else 150)
            }

            // Rotate order to avoid always measuring one path first after a pause or GC.
            repeat(TIMING_ROUNDS) { round ->
                rawControls.forEach { it.measure() }
                for (index in timing.scenarios.indices) {
                    val scenario = timing.scenarios[(round + index) % timing.scenarios.size]
                    val calls = if (scenario.hit) 600 else 120
                    val started = System.nanoTime()
                    timing.run(scenario, calls)
                    scenario.nsPerOp += (System.nanoTime() - started).toDouble() / calls
                }
                rawControls.forEach { it.measure() }
            }
            rawControls.forEach { it.report() }

            // Instrument only the command sample, on a new connection, to leave the latency runs uninstrumented.
            val listener = RedisAcceptanceWireCommands()
            redis.addCommandListener(listener)
            try {
                redis.newConnection().use { connection ->
                    val sampling = RedisWorkloads(RedisKacheableStore(connection), "${redis.namespace}-commands")
                    sampling.prepare()
                    for ((sample, measured) in sampling.scenarios.zip(timing.scenarios)) {
                        assertEquals(measured.name, sample.name)
                        sampling.run(sample, 8) // prime Lettuce and the lease-release script
                        redis.commands.configResetstat()
                        listener.started.clear()
                        sampling.run(sample, COMMAND_SAMPLE_CALLS)
                        val wire = listener.started.toSortedMap()
                        val server = redisCommandCounts(redis.commands.info("commandstats"))
                        val rounds = measured.nsPerOp.sorted()
                        println(
                            "KACHEABLE_PERF ${sample.name} ns_per_op=${decimal(rounds[rounds.size / 2])}" +
                                " commands_per_op=${decimal(wire.values.sum().toDouble() / COMMAND_SAMPLE_CALLS)}" +
                                " server_commands_per_op=${decimal(server.values.sum().toDouble() / COMMAND_SAMPLE_CALLS)}" +
                                " wire=${wire.render()} server=${server.render()}" +
                                " round_ns_per_op=${measured.nsPerOp.joinToString(",", transform = ::decimal)}",
                        )
                        if (sample.hit) {
                            assertTrue(wire.isNotEmpty(), sample.name)
                        } else {
                            assertTrue((wire["set"] ?: 0) >= COMMAND_SAMPLE_CALLS, sample.name)
                        }
                    }
                }
            } finally {
                redis.removeCommandListener(listener)
            }
            assertTrue(redis.commands.keys("__kacheable:singleflight:*").isEmpty(), "A timed case leaked a Redis lease")
        }
    }
}

private class RedisAcceptanceScenario(
    val name: String,
    val hit: Boolean,
    val operation: suspend () -> String,
    val nsPerOp: MutableList<Double> = mutableListOf(),
)

private class RedisWorkloads(store: RedisKacheableStore, namespace: String) {
    private val cache = Kacheable(store, defaultResilience = CacheResilienceConfig(singleFlight = SingleFlightMode.Redis))
    private val id = keyPart<Int>("item")
    private val owner = keyPart<Int>("owner")
    private val group = loadConcurrencyGroup(
        "redis-acceptance-admission",
        LoadConcurrencyConfig(maxConcurrentLoads = 2, maxQueuedLoads = 4, queueTimeout = 200.milliseconds),
    )
    private val hotStringName = "accept-$namespace-hot-string"
    private val hotHashName = "accept-$namespace-hot-hash"
    private val hotString = cacheKey(hotStringName, returns<String>(), key = exact(id))(1)
    private val hotHash = cacheKey(hotHashName, returns<String>(), key = partitioned(owner, id))(1, 1)
    private val miss = cacheKey("accept-$namespace-miss", returns<String>(), key = exact(id))
    private val groupedMiss = cacheKey("accept-$namespace-miss-grouped", returns<String>(), key = exact(id), loadConcurrency = group)
    private var nextMiss = 0
    private var loaderCalls = 0
    private val loader: suspend () -> String = { loaderCalls++; EXPECTED_VALUE }
    private val unexpectedLoad: suspend () -> String = { error("A preloaded Redis entry missed") }

    val scenarios = listOf(
        RedisAcceptanceScenario("redis-hot-string", hit = true, { cache.cache(hotString, block = unexpectedLoad) }),
        RedisAcceptanceScenario("redis-hot-hash", hit = true, { cache.cache(hotHash, block = unexpectedLoad) }),
        RedisAcceptanceScenario("redis-stored-miss-unadmitted", hit = false, { cache.cache(miss(nextMiss++), block = loader) }),
        RedisAcceptanceScenario("redis-stored-miss-grouped", hit = false, { cache.cache(groupedMiss(nextMiss++), block = loader) }),
    )

    @OptIn(ExperimentalLettuceCoroutinesApi::class)
    fun rawControls(connection: StatefulRedisConnection<String, String>): List<RedisRawControl> = listOf(
        RedisRawControl("get") { connection.coroutines().get("$hotStringName:1") },
        RedisRawControl("hget") { connection.coroutines().hget("$hotHashName:1", "1") },
    )

    suspend fun prepare() {
        assertEquals(EXPECTED_VALUE, cache.cache(hotString, block = loader))
        assertEquals(EXPECTED_VALUE, cache.cache(hotHash, block = loader))
    }

    suspend fun run(scenario: RedisAcceptanceScenario, calls: Int) {
        val before = loaderCalls
        repeat(calls) { check(scenario.operation() == EXPECTED_VALUE) }
        assertEquals(if (scenario.hit) 0 else calls, loaderCalls - before, scenario.name)
    }
}

private class RedisRawControl(val command: String, private val read: suspend () -> String?) {
    private val samples = mutableListOf<Double>()

    suspend fun measure() {
        val expected = "\"$EXPECTED_VALUE\""
        val started = System.nanoTime()
        repeat(RAW_CONTROL_CALLS) { check(read() == expected) }
        samples += (System.nanoTime() - started).toDouble() / RAW_CONTROL_CALLS
    }

    fun report() {
        val sorted = samples.sorted()
        val median = (sorted[(sorted.size - 1) / 2] + sorted[sorted.size / 2]) / 2
        println(
            "KACHEABLE_REDIS_RAW $command ns_per_op=${decimal(median)}" +
                " calls_per_round=$RAW_CONTROL_CALLS round_ns_per_op=${samples.joinToString(",", transform = ::decimal)}",
        )
    }
}

private class RedisBenchmarkFixture(
    val connection: StatefulRedisConnection<String, String>,
    val namespace: String,
    val shared: Boolean,
    val newConnection: () -> StatefulRedisConnection<String, String>,
    val addCommandListener: (CommandListener) -> Unit,
    val removeCommandListener: (CommandListener) -> Unit,
    private val dispose: () -> Unit,
) : AutoCloseable {
    val commands get() = connection.sync()

    override fun close() = dispose()

    companion object {
        fun start(): RedisBenchmarkFixture {
            val port = System.getenv("KACHEABLE_PERFORMANCE_REDIS_PORT")
            val marker = System.getenv("KACHEABLE_PERFORMANCE_REDIS_MARKER")
            val run = System.getenv("KACHEABLE_PERFORMANCE_REDIS_RUN")
            if (port == null && marker == null && run == null) {
                val fixture = RedisFixture.start("redis:7-alpine")
                return RedisBenchmarkFixture(
                    fixture.connection, "standalone", false,
                    fixture::newConnection, { fixture.addCommandListener(it) },
                    { fixture.removeCommandListener(it) }, fixture::close,
                )
            }

            val loopbackPort = requireNotNull(port?.toIntOrNull())
            val runNumber = requireNotNull(run?.toIntOrNull())
            require(loopbackPort in 1..65535 && runNumber >= 0 && marker?.matches(Regex("[a-f0-9]{32}")) == true) {
                "Expected the acceptance runner's disposable loopback Redis configuration"
            }
            val client = RedisClient.create("redis://127.0.0.1:$loopbackPort/0")
            val connection = try {
                client.connect()
            } catch (failure: Throwable) {
                client.shutdown()
                throw failure
            }
            val fixture = RedisBenchmarkFixture(
                connection, "shared-${runNumber.toString().padStart(8, '0')}", true, { client.connect() },
                { client.addListener(it) }, { client.removeListener(it) },
            ) {
                try {
                    connection.close()
                } finally {
                    client.shutdown()
                }
            }
            try {
                check(connection.sync().get(REDIS_MARKER_KEY) == marker) {
                    "Redis ownership marker did not match; benchmark will not mutate this endpoint"
                }
                return fixture
            } catch (failure: Throwable) {
                fixture.close()
                throw failure
            }
        }
    }
}

private class RedisAcceptanceWireCommands : CommandListener {
    val started = ConcurrentHashMap<String, Int>()

    override fun commandStarted(event: CommandStartedEvent) {
        started.merge(event.command.type.name().lowercase(), 1, Int::plus)
    }
}

private val redisCommandStat = Regex("^cmdstat_([^:]+):calls=([0-9]+),")

private fun redisCommandCounts(info: String): Map<String, Int> = info.lineSequence()
    .mapNotNull { line ->
        redisCommandStat.find(line)?.destructured?.let { (command, calls) -> command to calls.toInt() }
    }
    .filterNot { (command, _) -> command == "info" || command.startsWith("config") }
    .toMap()
    .toSortedMap()

private fun Map<String, Int>.render(): String =
    entries.joinToString(",") { (command, count) -> "$command=$count" }.ifEmpty { "none" }

private fun decimal(value: Double): String = String.format(Locale.ROOT, "%.3f", value)
