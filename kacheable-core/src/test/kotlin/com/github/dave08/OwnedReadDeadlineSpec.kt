package com.github.dave08

import com.github.dave08.kacheable.CacheResilienceConfig
import com.github.dave08.kacheable.Kacheable
import com.github.dave08.kacheable.SingleFlightMode
import com.github.dave08.kacheable.cache
import com.github.dave08.kacheable.internal.CacheLoadTimeoutException
import com.github.dave08.kacheable.store.AdmissionAwareDistributedSingleFlightStore
import com.github.dave08.kacheable.store.DistributedLoadLease
import com.github.dave08.kacheable.store.InMemoryKacheableStore
import com.github.dave08.kacheable.store.KacheableStore
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.aroundEachTest
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

val OwnedReadDeadlineSpec by testSuite(
    testConfig = TestConfig.testScope(isEnabled = false)
        .aroundEachTest { action -> withTimeout(5.seconds) { action() } },
) {
    testFixture {
        OwnedReadDeadlineFixture(
            executionTimeout = 100.milliseconds,
            coordinationTimeout = Duration.INFINITE,
            firstOwnedRead = { awaitCancellation() },
        )
    } asContextForEach {
        test("a stalled final Redis owned read exhausts execution and releases lease and admission") {
            assertFailsWith<CacheLoadTimeoutException> {
                // Distinguish the build deadline from the test's guard against an unbounded read.
                withTimeout(2.seconds) {
                    cache.cache<String>("owned-read-deadline", 1) { error("The final read has not completed") }
                }
            }
            assertEquals(1, store.releaseCalls, "The owned lease must be cleaned after read cancellation")
            assertEquals("recovered", withTimeout(2.seconds) {
                cache.cache("owned-read-deadline", 1) { "recovered" }
            })
            assertEquals(2, store.releaseCalls, "The retry must regain the same lease and sole local permit")
        }
    }

    testFixture {
        OwnedReadDeadlineFixture(
            executionTimeout = 2.seconds,
            coordinationTimeout = 150.milliseconds,
            firstOwnedRead = { delay(450.milliseconds) },
        )
    } asContextForEach {
        test("a final Redis owned read may exceed coordination while fitting execution") {
            assertEquals("loaded", cache.cache("owned-read-deadline", 2) { "loaded" })
            assertEquals(1, store.releaseCalls)
        }
    }

    for (failureKind in RecoveryFailureKind.entries) {
        testFixture { DisabledStaleReadFixture(failureKind) } asContextForEach {
            test("disabled stale policy skips a recovery read after ${failureKind.description}") {
                var readsWhenLoaderStarted = -1
                val original = IllegalArgumentException("owned loader failed")
                val failure = runCatching {
                    cache.cache<String>("disabled-stale-read", 1) {
                        readsWhenLoaderStarted = store.getCount
                        if (failureKind == RecoveryFailureKind.LoaderFailure) throw original
                        awaitCancellation()
                    }
                }.exceptionOrNull()
                when (failureKind) {
                    RecoveryFailureKind.ExecutionTimeout -> assertIs<CacheLoadTimeoutException>(failure)
                    RecoveryFailureKind.LegacyTimeout -> assertIs<TimeoutCancellationException>(failure)
                    RecoveryFailureKind.LoaderFailure -> {
                        assertIs<IllegalArgumentException>(failure)
                        assertEquals(original.message, failure.message)
                    }
                }
                assertEquals(readsWhenLoaderStarted, store.getCount,
                    "Disabled stale recovery must not issue another unbudgeted store read")
            }
        }
    }
}

private class OwnedReadDeadlineFixture(
    executionTimeout: Duration,
    coordinationTimeout: Duration,
    firstOwnedRead: suspend () -> Unit,
) {
    val store = OwnedReadLeaseStore(firstOwnedRead)
    val cache = Kacheable(store, defaultResilience = CacheResilienceConfig(
        singleFlight = SingleFlightMode.Redis,
        maxConcurrentLoads = 1,
        executionTimeout = executionTimeout,
        coordinationTimeout = coordinationTimeout,
        cleanupTimeout = 1.seconds,
    ))
}

/** Models core ownership boundaries; actual Redis TTL and token behavior belongs to Lettuce tests. */
private class OwnedReadLeaseStore(
    private val firstOwnedRead: suspend () -> Unit,
    private val backing: KacheableStore = InMemoryKacheableStore(),
) : KacheableStore by backing, AdmissionAwareDistributedSingleFlightStore {
    private var acquisitions = 0
    private var leaseHeld = false
    private var pauseNextRead = false
    var releaseCalls = 0
        private set

    override suspend fun get(key: String): String? {
        if (pauseNextRead) {
            pauseNextRead = false
            firstOwnedRead()
        }
        return backing.get(key)
    }

    override suspend fun tryAcquireDistributedLoadLease(key: String, lockLease: Duration): DistributedLoadLease? {
        if (leaseHeld) return null
        leaseHeld = true
        pauseNextRead = ++acquisitions == 1
        return object : DistributedLoadLease {
            private var released = false
            override suspend fun release() {
                check(!released) { "The owned-read lease was released twice" }
                released = true
                releaseCalls++
                leaseHeld = false
            }
        }
    }

    override suspend fun <R> runWithDistributedSingleFlight(
        key: String,
        lockLease: Duration,
        waitTimeout: Duration,
        pollInterval: Duration,
        readCached: suspend () -> R?,
        loadAndSave: suspend () -> R,
    ): R = error("Owned-read tests require the admission-aware lease path")
}

private enum class RecoveryFailureKind(val description: String) {
    ExecutionTimeout("an execution timeout"),
    LegacyTimeout("a legacy timeout"),
    LoaderFailure("a loader failure"),
}

private class DisabledStaleReadFixture(failureKind: RecoveryFailureKind) {
    val store = RecoveryReadCountingStore()
    val cache = Kacheable(store, defaultResilience = CacheResilienceConfig(
        executionTimeout = if (failureKind == RecoveryFailureKind.ExecutionTimeout) 100.milliseconds else 2.seconds,
        loadTimeout = if (failureKind == RecoveryFailureKind.LegacyTimeout) 100.milliseconds else null,
    ))
}

private class RecoveryReadCountingStore(
    private val backing: KacheableStore = InMemoryKacheableStore(),
) : KacheableStore by backing {
    var getCount = 0
        private set

    override suspend fun get(key: String): String? {
        getCount++
        return backing.get(key)
    }
}
