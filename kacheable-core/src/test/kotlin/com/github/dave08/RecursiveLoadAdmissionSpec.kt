package com.github.dave08

import com.github.dave08.kacheable.CacheResilienceConfig
import com.github.dave08.kacheable.Kacheable
import com.github.dave08.kacheable.LoadConcurrencyConfig
import com.github.dave08.kacheable.RecursiveCacheLoadException
import com.github.dave08.kacheable.SingleFlightMode
import com.github.dave08.kacheable.cache
import com.github.dave08.kacheable.cacheKey
import com.github.dave08.kacheable.exact
import com.github.dave08.kacheable.keyPart
import com.github.dave08.kacheable.loadConcurrencyGroup
import com.github.dave08.kacheable.returns
import com.github.dave08.kacheable.store.InMemoryKacheableStore
import de.infix.testBalloon.framework.core.testSuite
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withTimeout
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private class RecursiveAdmissionFixture(maxConcurrentLoads: Int = 1) {
    private val group = loadConcurrencyGroup(
        "recursive-database",
        LoadConcurrencyConfig(maxConcurrentLoads = maxConcurrentLoads),
    )
    private val id = keyPart<Int>("id")
    val outer = cacheKey("recursive-outer", returns<String>(), exact(id), loadConcurrency = group)
    val inner = cacheKey("recursive-inner", returns<String>(), exact(id), loadConcurrency = group)

    fun cache(mode: SingleFlightMode = SingleFlightMode.Local): Kacheable = Kacheable(
        store = InMemoryKacheableStore(),
        defaultResilience = CacheResilienceConfig(singleFlight = mode),
    )
}

val RecursiveLoadAdmissionSpec by testSuite {
    for (mode in listOf(SingleFlightMode.None, SingleFlightMode.Local)) {
        for (outerBatch in listOf(false, true)) {
            for (innerBatch in listOf(false, true)) {
                test("$mode rejects recursive admission from ${if (outerBatch) "many" else "scalar"} to ${if (innerBatch) "many" else "scalar"} and recovers") {
                    withTimeout(5.seconds) {
                        val fixture = RecursiveAdmissionFixture()
                        val cache = fixture.cache(mode)
                        var nestedLoaderCalls = 0
                        suspend fun nested(): String = if (innerBatch) {
                            cache.cache(fixture.inner.many(1)) { keys, _ ->
                                nestedLoaderCalls++
                                keys.associateWith { "nested" }
                            }.getValue(1)
                        } else {
                            cache.cache(fixture.inner(1)) {
                                nestedLoaderCalls++
                                "nested"
                            }
                        }

                        val failure = assertFailsWith<RecursiveCacheLoadException> {
                            if (outerBatch) {
                                cache.cache(fixture.outer.many(1)) { keys, _ ->
                                    keys.associateWith { nested() }
                                }
                            } else {
                                cache.cache(fixture.outer(1)) { nested() }
                            }
                        }

                        assertTrue(failure.message.orEmpty().contains("group:recursive-database"))
                        assertEquals(0, nestedLoaderCalls)
                        assertEquals("recovered", cache.cache(fixture.outer(1)) { "recovered" })
                        assertEquals("independent", cache.cache(fixture.inner(1)) { "independent" })
                    }
                }
            }
        }
    }

    test("a descendant cannot acquire the group held by its ancestor loader") {
        withTimeout(5.seconds) {
            val fixture = RecursiveAdmissionFixture()
            val cache = fixture.cache()
            assertFailsWith<RecursiveCacheLoadException> {
                cache.cache(fixture.outer(1)) {
                    coroutineScope {
                        async {
                            cache.cache(fixture.inner(1)) { "nested" }
                        }.await()
                    }
                }
            }
            assertEquals("recovered", cache.cache(fixture.inner(1)) { "recovered" })
        }
    }

    test("same-entry local single flight rejects recursion before joining its own result") {
        withTimeout(5.seconds) {
            val fixture = RecursiveAdmissionFixture()
            val cache = fixture.cache()
            assertFailsWith<RecursiveCacheLoadException> {
                cache.cache(fixture.outer(1)) {
                    cache.cache(fixture.outer(1)) { "nested" }
                }
            }
            assertEquals("recovered", cache.cache(fixture.outer(1)) { "recovered" })
        }
    }

    test("recursive admission is rejected even when the group has spare capacity") {
        withTimeout(5.seconds) {
            val fixture = RecursiveAdmissionFixture(maxConcurrentLoads = 2)
            val cache = fixture.cache()
            assertFailsWith<RecursiveCacheLoadException> {
                cache.cache(fixture.outer(1)) {
                    cache.cache(fixture.inner(1)) { "nested" }
                }
            }
        }
    }

    test("cached scalar and many reads remain available inside an admitted loader") {
        withTimeout(5.seconds) {
            val fixture = RecursiveAdmissionFixture()
            val cache = fixture.cache()
            assertEquals("cached", cache.cache(fixture.inner(1)) { "cached" })
            assertEquals("cached:cached", cache.cache(fixture.outer(1)) {
                val scalar = cache.cache(fixture.inner(1)) { error("Scalar hit invoked its loader") }
                val many = cache.cache(fixture.inner.many(1)) { _, _ -> error("Many hit invoked its loader") }
                "$scalar:${many.getValue(1)}"
            })
        }
    }

    test("separate cache instances do not share held admission identity") {
        withTimeout(5.seconds) {
            val fixture = RecursiveAdmissionFixture()
            val first = fixture.cache()
            val second = fixture.cache()
            assertEquals("nested", first.cache(fixture.outer(1)) {
                second.cache(fixture.inner(1)) { "nested" }
            })
        }
    }

    test("an admitted loader can acquire a different group") {
        withTimeout(5.seconds) {
            val fixture = RecursiveAdmissionFixture()
            val otherGroup = loadConcurrencyGroup("other-database", LoadConcurrencyConfig(maxConcurrentLoads = 1))
            val other = cacheKey("recursive-other", returns<String>(), exact(keyPart<Int>("id")), loadConcurrency = otherGroup)
            val cache = fixture.cache()
            assertEquals("other", cache.cache(fixture.outer(1)) {
                cache.cache(other(1)) { "other" }
            })
        }
    }

    test("an unrelated caller can use spare group capacity while a loader holds admission") {
        withTimeout(5.seconds) {
            coroutineScope {
                val fixture = RecursiveAdmissionFixture(maxConcurrentLoads = 2)
                val cache = fixture.cache()
                val entered = CompletableDeferred<Unit>()
                val finish = CompletableDeferred<Unit>()
                val owner = async(start = CoroutineStart.UNDISPATCHED) {
                    cache.cache(fixture.outer(1)) {
                        entered.complete(Unit)
                        finish.await()
                        "owner"
                    }
                }
                try {
                    entered.await()
                    assertEquals("unrelated", cache.cache(fixture.inner(1)) { "unrelated" })
                } finally {
                    finish.complete(Unit)
                }
                assertEquals("owner", owner.await())
            }
        }
    }

    test("a descendant can acquire its inherited admission identity after the ancestor releases it") {
        withTimeout(5.seconds) {
            val fixture = RecursiveAdmissionFixture()
            val cache = fixture.cache()
            val continueDescendant = CompletableDeferred<Unit>()
            val detachedJob = Job()
            var descendant: Deferred<String>? = null
            try {
                val result = cache.cache(fixture.outer(1)) {
                    val scope = CoroutineScope(currentCoroutineContext() + detachedJob)
                    descendant = scope.async(start = CoroutineStart.UNDISPATCHED) {
                        continueDescendant.await()
                        cache.cache(fixture.inner(1)) { "after-release" }
                    }
                    "owner"
                }
                assertEquals("owner", result)
                continueDescendant.complete(Unit)
                assertEquals("after-release", descendant!!.await())
            } finally {
                detachedJob.cancel()
            }
        }
    }
}
