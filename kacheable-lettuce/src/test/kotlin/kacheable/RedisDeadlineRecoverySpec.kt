package kacheable

import com.github.dave08.kacheable.CacheResilienceConfig
import com.github.dave08.kacheable.Kacheable
import com.github.dave08.kacheable.SingleFlightMode
import com.github.dave08.kacheable.cache
import com.github.dave08.kacheable.cacheKey
import com.github.dave08.kacheable.exact
import com.github.dave08.kacheable.internal.CacheLoadTimeoutException
import com.github.dave08.kacheable.noStorage
import com.github.dave08.kacheable.redis.RedisKacheableStore
import com.github.dave08.kacheable.returns
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.aroundEachTest
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.lettuce.core.event.command.CommandListener
import io.lettuce.core.event.command.CommandStartedEvent
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.future.await
import kotlinx.coroutines.withTimeout

val RedisDeadlineRecoverySpec by testSuite(
    testConfig = TestConfig.testScope(isEnabled = false)
        .aroundEachTest { action -> withTimeout(30.seconds) { action() } },
) {
    testWithRedis("load-only keys send no commands even with Redis single-flight enabled", "redis:7-alpine") {
        val cache = Kacheable(
            RedisKacheableStore(connection),
            defaultResilience = CacheResilienceConfig(singleFlight = SingleFlightMode.Redis),
        )
        val fresh = cacheKey("fresh", returns<String>(), exact(), storage = noStorage())
        val coalesced = cacheKey("coalesced", returns<String>(), exact(), storage = noStorage(coalesce = true))
        val commandCount = AtomicInteger()
        val listener = object : CommandListener {
            override fun commandStarted(event: CommandStartedEvent) {
                commandCount.incrementAndGet()
            }
        }

        addCommandListener(listener)
        try {
            assertEquals("fresh", cache(fresh()) { "fresh" })
            assertEquals("coalesced", cache(coalesced()) { "coalesced" })
            assertEquals(0, commandCount.get())
        } finally {
            removeCommandListener(listener)
        }
    }

    testWithRedis("execution timeout cancels an unresolved future and releases its Redis lease for retry", "redis:7-alpine") {
        val store = RedisKacheableStore(connection)
        val cache = Kacheable(store, defaultResilience = redisExecutionDeadlines())
        val unfinished = CompletableFuture<String>()

        assertFailsWith<CacheLoadTimeoutException> {
            cache.cache("redis-deadline-recovery", 1) { unfinished.await() }
        }

        assertTrue(unfinished.isCancelled)
        assertTrue(commands.keys("__kacheable:singleflight:*").isEmpty(), "Timed-out ownership must be released")
        assertNull(commands.get("redis-deadline-recovery:1"))
        assertEquals("recovered", cache.cache("redis-deadline-recovery", 1) { "recovered" })
        newConnection().use { otherConnection ->
            val other = Kacheable(RedisKacheableStore(otherConnection), defaultResilience = redisExecutionDeadlines())
            assertEquals("recovered", other.cache("redis-deadline-recovery", 1) { error("Expected a Redis cache hit") })
        }
    }

    testWithRedis("Redis cache cannot publish a value returned after swallowing execution cancellation", "redis:7-alpine") {
        val cache = Kacheable(RedisKacheableStore(connection), defaultResilience = redisExecutionDeadlines())

        assertFailsWith<CacheLoadTimeoutException> {
            cache.cache("redis-cancelled-publication", 1) {
                try {
                    awaitCancellation()
                } catch (_: CancellationException) {
                    "too-late"
                }
            }
        }

        assertNull(commands.get("redis-cancelled-publication:1"), "Cancelled execution must not write its returned value")
        assertEquals("fresh", cache.cache("redis-cancelled-publication", 1) { "fresh" })
    }

    testWithRedis("releasing an expired Redis lease preserves a replacement owner's token", "redis:7-alpine") {
        val store = RedisKacheableStore(connection)
        val logicalKey = "deadline-token-replacement"
        val lockKey = "__kacheable:singleflight:$logicalKey"
        val oldLease = assertNotNull(store.tryAcquireDistributedLoadLease(logicalKey, 3.seconds))
        val oldToken = assertNotNull(commands.get(lockKey))
        assertTrue(commands.pttl(lockKey) in 1..3_000L, "Redis must store a finite lease TTL")

        // Expire through Redis itself to represent the server-side expiry without a wall-clock sleep.
        assertTrue(commands.pexpire(lockKey, 0))
        val replacement = assertNotNull(store.tryAcquireDistributedLoadLease(logicalKey, 3.seconds))
        val replacementToken = assertNotNull(commands.get(lockKey))
        assertNotEquals(oldToken, replacementToken)

        oldLease.release()

        assertEquals(replacementToken, commands.get(lockKey), "Cleanup must compare the old ownership token atomically")
        replacement.release()
        assertNull(commands.get(lockKey))
    }
}

private fun redisExecutionDeadlines() = CacheResilienceConfig(
    singleFlight = SingleFlightMode.Redis,
    maxConcurrentLoads = 1,
    executionTimeout = 200.milliseconds,
    coordinationTimeout = 2.seconds,
    cleanupTimeout = 1.seconds,
)
