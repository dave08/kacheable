package com.github.dave08

import com.github.dave08.kacheable.CacheConfig
import com.github.dave08.kacheable.CacheResilienceConfig
import com.github.dave08.kacheable.Kacheable
import com.github.dave08.kacheable.KacheableNoOp
import com.github.dave08.kacheable.LoadConcurrencyConfig
import com.github.dave08.kacheable.cache
import com.github.dave08.kacheable.cacheKey
import com.github.dave08.kacheable.exact
import com.github.dave08.kacheable.internal.CacheLoadTimeoutException
import com.github.dave08.kacheable.keyPart
import com.github.dave08.kacheable.loadConcurrencyGroup
import com.github.dave08.kacheable.noStorage
import com.github.dave08.kacheable.plus
import com.github.dave08.kacheable.returns
import com.github.dave08.kacheable.store.InMemoryKacheableStore
import com.github.dave08.kacheable.store.KacheableStore
import de.infix.testBalloon.framework.core.testSuite
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

private data class UnstoredValue(val version: Int)

val LoadOnlySpec by testSuite {
    test("fresh calls skip reads, writes and serialization, including nullable results") {
        val backend = InMemoryKacheableStore()
        backend.set("load-only:1", "this existing value must be ignored")
        val store = object : KacheableStore by backend {
            override suspend fun get(key: String): String? = error("Unexpected read")
            override suspend fun set(key: String, value: String) = error("Unexpected write")
        }
        val cache = Kacheable(store)
        val key = cacheKey(
            "load-only", returns<UnstoredValue?>(), exact(keyPart<Int>("id")), storage = noStorage(),
        )

        assertEquals(UnstoredValue(1), cache.cache(key(1)) { UnstoredValue(1) })
        assertEquals(UnstoredValue(2), cache(key(1)) { UnstoredValue(2) })
        assertNull(cache.cache(key(1)) { null })
        assertEquals("this existing value must be ignored", backend.get("load-only:1"))
    }

    test("stored and load-only calls share admission without charging queue time to execution") {
        coroutineScope {
            val shared = loadConcurrencyGroup("shared-load-only", LoadConcurrencyConfig(maxConcurrentLoads = 1))
            val stored = cacheKey("stored", returns<String>(), exact(), loadConcurrency = shared)
            val fresh = cacheKey("fresh", returns<String>(), exact(), storage = noStorage(), loadConcurrency = shared)
            val cache = Kacheable(
                InMemoryKacheableStore(),
                configs = mapOf("fresh" to CacheConfig(
                    "fresh", resilience = CacheResilienceConfig(executionTimeout = 50.milliseconds),
                )),
                defaultResilience = CacheResilienceConfig(
                    executionTimeout = Duration.INFINITE, coordinationTimeout = Duration.INFINITE,
                ),
            )
            val release = CompletableDeferred<Unit>()
            val entered = CompletableDeferred<Unit>()
            val blocker = async(start = CoroutineStart.UNDISPATCHED) {
                cache.cache(stored()) { release.await(); "stored" }
            }
            val target = async(start = CoroutineStart.UNDISPATCHED) {
                cache(fresh()) { entered.complete(Unit); "fresh" }
            }

            delay(150.milliseconds)
            assertFalse(entered.isCompleted)
            release.complete(Unit)
            assertEquals("fresh", target.await())
            assertEquals("stored", blocker.await())
            assertFailsWith<CacheLoadTimeoutException> { cache(fresh()) { awaitCancellation() } }
            assertEquals("slot recovered", cache(fresh()) { "slot recovered" })
        }
    }

    test("a cancelled load releases its shared permit and the next call runs fresh") {
        coroutineScope {
            val shared = loadConcurrencyGroup("cancel-load-only", LoadConcurrencyConfig(maxConcurrentLoads = 1))
            val key = cacheKey("cancel", returns<String>(), exact(), storage = noStorage(), loadConcurrency = shared)
            val cache = Kacheable(InMemoryKacheableStore())
            val entered = CompletableDeferred<Unit>()
            val loader = async {
                cache(key()) {
                    entered.complete(Unit)
                    awaitCancellation()
                }
            }

            entered.await()
            loader.cancelAndJoin()
            assertEquals("retry", cache(key()) { "retry" })
        }
    }

    test("optional local single-flight joins before admission and only shares overlapping results") {
        coroutineScope {
            val shared = loadConcurrencyGroup("coalesced-load-only", LoadConcurrencyConfig(maxConcurrentLoads = 1))
            val key = cacheKey(
                "coalesced", returns<UnstoredValue?>(), exact(keyPart<String>("id")),
                storage = noStorage(coalesce = true), loadConcurrency = shared,
            )
            val cache = Kacheable(InMemoryKacheableStore())
            val release = CompletableDeferred<Unit>()
            val leader = async(start = CoroutineStart.UNDISPATCHED) { cache(key("same")) { release.await(); null } }
            val joiner = async(start = CoroutineStart.UNDISPATCHED) {
                cache(key("same")) { error("The joiner must share the overlapping result") }
            }

            release.complete(Unit)
            assertNull(leader.await())
            assertNull(joiner.await())
            assertEquals(UnstoredValue(1), cache(key("same")) { UnstoredValue(1) })
        }
    }

    test("local flights keep declarations and argument boundaries separate") {
        coroutineScope {
            val shape = exact(keyPart<String>("first") + keyPart<String>("second"))
            val policy = noStorage(coalesce = true)
            val first = cacheKey("same-name", returns<String>(), shape, storage = policy)
            val second = cacheKey("same-name", returns<Int>(), shape, storage = policy)
            val cache = Kacheable(InMemoryKacheableStore())
            val release = CompletableDeferred<Unit>()
            val leader = async(start = CoroutineStart.UNDISPATCHED) {
                cache(first("a:b", "c")) { release.await(); "leader" }
            }

            try {
                assertEquals("other args", cache(first("a", "b:c")) { "other args" })
                assertEquals(42, cache(second("a:b", "c")) { 42 })
            } finally {
                release.complete(Unit)
            }
            assertEquals("leader", leader.await())
        }
    }

    test("a caller-owned list is snapshotted, and mutation cannot retain a completed flight") {
        coroutineScope {
            val key = cacheKey(
                "mutable-arguments", returns<String>(), exact(keyPart<MutableList<Int>>("id")),
                storage = noStorage(coalesce = true),
            )
            val cache = Kacheable(InMemoryKacheableStore())
            val release = CompletableDeferred<Unit>()
            val input = mutableListOf(1)
            val leader = async(start = CoroutineStart.UNDISPATCHED) {
                cache(key(input)) {
                    input.add(2)
                    release.await()
                    "first"
                }
            }

            try {
                val same = async(start = CoroutineStart.UNDISPATCHED) {
                    cache(key(mutableListOf(1))) { error("The unchanged identity must share the flight") }
                }
                assertEquals("different", cache(key(input)) { "different" })
                release.complete(Unit)
                assertEquals("first", leader.await())
                assertEquals("first", same.await())

                input.removeAt(1)
                assertEquals("second", cache(key(input)) { "second" })
            } finally {
                release.complete(Unit)
            }
        }
    }

    test("unknown same-text values and cyclic lists run without coalescing") {
        coroutineScope {
            val key = cacheKey(
                "unsnapshotable-arguments", returns<String>(), exact(keyPart<Any>("id")),
                storage = noStorage(coalesce = true),
            )
            val cache = Kacheable(InMemoryKacheableStore())
            val release = CompletableDeferred<Unit>()
            class SameText {
                override fun toString(): String = "same text"
            }
            val leader = async(start = CoroutineStart.UNDISPATCHED) {
                cache(key(SameText())) { release.await(); "leader" }
            }
            try {
                assertEquals("different", cache(key(SameText())) { "different" })
                val cyclic = mutableListOf<Any?>()
                cyclic.add(cyclic)
                assertEquals("cyclic", cache(key(cyclic)) { "cyclic" })
            } finally {
                release.complete(Unit)
            }
            assertEquals("leader", leader.await())
        }
    }

    test("the explicit no-op runtime executes load-only callbacks directly") {
        val key = cacheKey("no-op", returns<UnstoredValue>(), exact(), storage = noStorage())

        assertEquals(UnstoredValue(1), KacheableNoOp().cache(key()) { UnstoredValue(1) })
    }
}
