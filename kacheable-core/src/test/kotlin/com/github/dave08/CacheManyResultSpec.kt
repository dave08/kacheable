package com.github.dave08

import com.github.dave08.kacheable.*
import com.github.dave08.kacheable.store.InMemoryKacheableStore
import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.*

val CacheManyResultSpec by testSuite {
    test("the no-op cache expires a failed batch context before calling the fallback") {
        val cache = KacheableNoOp()
        val key = cacheKey("many-noop-fallback", returns<String>(), exact(keyPart<Int>("id")))
        lateinit var escaped: CacheLoadContext<Int, String, KeyPart<Int>>
        val policy = CacheMissPolicy.load {
            assertFailsWith<IllegalStateException> { escaped.entry(2) }
            "fallback"
        }

        val result = cache(key.many(1), missPolicy = policy) { _, context ->
            escaped = context
            error("loader failed")
        }
        assertEquals(mapOf(1 to "fallback"), result)
    }

    test("omitted batch keys receive nullable failure fallbacks without caching those fallbacks") {
        val cache = Kacheable(InMemoryKacheableStore())
        val key = cacheKey("many-null-fallback", returns<String?>(), exact(keyPart<Int>("id")))
        val failedKeys = mutableListOf<Any?>()
        val result = cache(key.many(1, 2), missPolicy = CacheMissPolicy.load { error ->
            failedKeys += assertIs<UnresolvedCacheKeyException>(error).key
            null
        }) { _, _ -> mapOf(1 to "one") }
        assertEquals(mapOf(1 to "one", 2 to null), result)
        assertEquals(listOf<Any?>(2), failedKeys)
        var loaded = emptyList<Int>()
        cache(key.many(1, 2)) { keys, _ -> loaded = keys; mapOf(2 to "two") }
        assertEquals(listOf(2), loaded)
    }

    test("unrequested loader results are rejected before publication") {
        val store = InMemoryKacheableStore()
        val cache = Kacheable(store)
        val key = cacheKey("many-extra", returns<String>(), exact(keyPart<Int>("id")))
        assertFailsWith<IllegalArgumentException> {
            cache(key.many(1)) { _, _ -> mapOf(1 to "one", 2 to "unrequested") }
        }
        assertTrue(store.map.isEmpty())
    }

    test("mapped logical keys share physical loads and preserve requested aliases in the result") {
        val cache = Kacheable(InMemoryKacheableStore())
        val key = cacheKey("many-alias", returns<String>(), exact(keyPart<ManyLookup>("id", ManyLookup::id)))
        val first = ManyLookup(1, "first")
        val alias = ManyLookup(1, "alias")
        var loaded = emptyList<ManyLookup>()
        val result = cache(key.many(first, alias)) { keys, _ -> loaded = keys; keys.associateWith { "one" } }
        assertEquals(listOf(first), loaded)
        assertEquals(mapOf(first to "one", alias to "one"), result)
    }

    test("ordinary batches reuse requested encodings and resolve siblings only within each context read") {
        val cache = Kacheable(InMemoryKacheableStore(), defaultResilience = CacheResilienceConfig(
            singleFlight = SingleFlightMode.Local,
            maxConcurrentLoads = 1,
        ))
        val encodes = mutableMapOf<ManyLookup, Int>()
        val part = keyPart<ManyLookup>("id", { lookup ->
            encodes[lookup] = encodes.getOrDefault(lookup, 0) + 1
            lookup.id
        })
        val key = cacheKey("many-reuse-key", returns<String>(), exact(part))
        val first = ManyLookup(1, "first")
        val alias = ManyLookup(1, "alias")
        val second = ManyLookup(2, "second")
        val sibling = ManyLookup(3, "sibling")
        cache(key(sibling)) { "sibling" }
        encodes.clear()

        val result = cache(key.many(first, alias, second, first)) { keys, context ->
            assertEquals(listOf(first, second), keys)
            repeat(2) { assertEquals(CacheEntry.Present("sibling"), context.entry(sibling)) }
            keys.associateWith { it.description }
        }

        assertEquals(listOf(first, alias, second), result.keys.toList())
        assertEquals(mapOf(first to "first", alias to "first", second to "second"), result)
        assertTrue(encodes.getValue(first) in 1..2) // The public routing check may resolve the first entry.
        assertEquals(1, encodes[alias])
        assertEquals(1, encodes[second])
        assertEquals(2, encodes[sibling])
    }

    test("no-op selections return partial results with the same explicit-null convention") {
        val cache = KacheableNoOp()
        val key = cacheKey("noop-many", returns<String?>(), exact(keyPart<Int>("id")))
        val result = cache(key.many(3, 2, 1, 3)) { keys, context ->
            assertEquals(listOf(3, 2, 1), keys)
            assertEquals(CacheEntry.Missing, context.entry(3))
            mapOf(1 to "one", 3 to null)
        }
        assertEquals(listOf(3, 1), result.keys.toList())
        assertTrue(result.containsKey(3))
        assertFalse(result.containsKey(2))
    }

    test("a nullable logical key remains the first representative of its physical entry") {
        val cache = Kacheable(InMemoryKacheableStore())
        val key = cacheKey("many-null-key", returns<String>(), exact(keyPart<String?>("id", { "shared" })))
        var loaded = emptyList<String?>()
        val result = cache(key.many(null, "alias")) { keys, _ ->
            loaded = keys
            keys.associateWith { "shared-value" }
        }
        assertEquals(listOf<String?>(null), loaded)
        assertEquals(mapOf(null to "shared-value", "alias" to "shared-value"), result)
    }
}

private data class ManyLookup(val id: Int, val description: String)
