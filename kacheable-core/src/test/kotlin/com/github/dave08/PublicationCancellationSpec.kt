package com.github.dave08

import com.github.dave08.kacheable.CacheConfig
import com.github.dave08.kacheable.CacheMissPolicy
import com.github.dave08.kacheable.CachePartitionPolicy
import com.github.dave08.kacheable.Kacheable
import com.github.dave08.kacheable.cache
import com.github.dave08.kacheable.cacheKey
import com.github.dave08.kacheable.exact
import com.github.dave08.kacheable.keyPart
import com.github.dave08.kacheable.partitioned
import com.github.dave08.kacheable.returns
import com.github.dave08.kacheable.store.InMemoryKacheableStore
import de.infix.testBalloon.framework.core.testSuite
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.supervisorScope
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

private enum class PublicationClassification { First, Second }

private class PublicationCancellationFixture {
    private val store = InMemoryKacheableStore()
    val cache = Kacheable(
        store,
        configs = mapOf(
            "cancelled-guarded" to CacheConfig("cancelled-guarded", partition = CachePartitionPolicy.OnDemand()),
            "cancelled-sequential" to CacheConfig("cancelled-sequential", partition = CachePartitionPolicy.SequentialFrom()),
        ),
    )
    private val owner = keyPart<Int>("owner")
    private val id = keyPart<Int>("id")
    val strings = cacheKey("cancelled-strings", returns<String>(), exact(id))
    val hashes = cacheKey("cancelled-hashes", returns<String>(), partitioned(owner, id))
    val guarded = cacheKey("cancelled-guarded", returns<String>(), partitioned(owner, id))
    val sequential = cacheKey("cancelled-sequential", returns<String>(), partitioned(owner, id))
    val members = cacheKey("cancelled-members", returns<Boolean>(), partitioned(owner, id))
    val classifications = cacheKey("cancelled-classifications", returns<PublicationClassification>(), partitioned(owner, id))

    fun assertNoValuesPublished() {
        assertTrue(store.map.isEmpty(), "Cancelled string results were stored: ${store.map}")
        assertTrue(store.hashMap.values.all { it.isEmpty() }, "Cancelled hash results were stored: ${store.hashMap}")
        assertTrue(store.sets.values.all { it.isEmpty() }, "Cancelled set results were stored: ${store.sets}")
    }
}

val PublicationCancellationSpec by testSuite {
    testFixture { PublicationCancellationFixture() } asContextForEach {
        test("scalar string publication stops when its storage predicate cancels the attempt") {
            cancelledPublicationAttempt {
                val job = currentCoroutineContext().job
                cache.cache(strings(1), missPolicy = CacheMissPolicy.load(), storeResultIf = { job.cancel(); true }) { "late" }
            }
            assertNoValuesPublished()
            assertEquals("fresh", cache.cache(strings(1)) { "fresh" })
        }

        test("scalar hash publication stops when its storage predicate cancels the attempt") {
            cancelledPublicationAttempt {
                val job = currentCoroutineContext().job
                cache.cache(hashes(7, 1), missPolicy = CacheMissPolicy.load(), storeResultIf = { job.cancel(); true }) { "late" }
            }
            assertNoValuesPublished()
            assertEquals("fresh", cache.cache(hashes(7, 1)) { "fresh" })
        }

        test("scalar membership publication stops when its storage predicate cancels the attempt") {
            cancelledPublicationAttempt {
                val job = currentCoroutineContext().job
                cache.cache(members(7, 1), missPolicy = CacheMissPolicy.load(), storeResultIf = { job.cancel(); true }) { true }
            }
            assertNoValuesPublished()
            assertEquals(false, cache.cache(members(7, 1)) { false })
        }

        test("scalar classification publication stops when its storage predicate cancels the attempt") {
            cancelledPublicationAttempt {
                val job = currentCoroutineContext().job
                cache.cache(classifications(7, 1), missPolicy = CacheMissPolicy.load(), storeResultIf = { job.cancel(); true }) { PublicationClassification.First }
            }
            assertNoValuesPublished()
            assertEquals(PublicationClassification.Second, cache.cache(classifications(7, 1)) { PublicationClassification.Second })
        }

        test("selected string publication stops when its storage predicate cancels the attempt") {
            cancelledPublicationAttempt {
                val job = currentCoroutineContext().job
                cache.cache(strings.many(1, 2), missPolicy = CacheMissPolicy.load(), storeResultIf = { job.cancel(); true }) { keys, _ ->
                    keys.associateWith { "late" }
                }
            }
            assertNoValuesPublished()
            assertEquals(mapOf(1 to "fresh", 2 to "fresh"), cache.cache(strings.many(1, 2)) { keys, _ -> keys.associateWith { "fresh" } })
        }

        test("selected hash publication stops when its storage predicate cancels the attempt") {
            cancelledPublicationAttempt {
                val job = currentCoroutineContext().job
                cache.cache(hashes.many(7, listOf(1, 2)), missPolicy = CacheMissPolicy.load(), storeResultIf = { job.cancel(); true }) { keys, _ ->
                    keys.associateWith { "late" }
                }
            }
            assertNoValuesPublished()
            assertEquals("fresh", cache.cache(hashes(7, 1)) { "fresh" })
        }

        test("selected membership publication stops when its storage predicate cancels the attempt") {
            cancelledPublicationAttempt {
                val job = currentCoroutineContext().job
                cache.cache(members.many(7, listOf(1, 2)), missPolicy = CacheMissPolicy.load(), storeResultIf = { job.cancel(); true }) { keys, _ ->
                    keys.associateWith { true }
                }
            }
            assertNoValuesPublished()
            assertEquals(false, cache.cache(members(7, 1)) { false })
        }

        test("selected classification publication stops when its storage predicate cancels the attempt") {
            cancelledPublicationAttempt {
                val job = currentCoroutineContext().job
                cache.cache(classifications.many(7, listOf(1, 2)), missPolicy = CacheMissPolicy.load(), storeResultIf = { job.cancel(); true }) { keys, _ ->
                    keys.associateWith { PublicationClassification.First }
                }
            }
            assertNoValuesPublished()
            assertEquals(PublicationClassification.Second, cache.cache(classifications(7, 1)) { PublicationClassification.Second })
        }

        test("guarded scalar publication stops when its storage predicate cancels the attempt") {
            cancelledPublicationAttempt {
                val job = currentCoroutineContext().job
                cache.cache(guarded(7, 1), cacheIf = {
                    job.cancel()
                    true
                }) { _, _ -> "late" }
            }

            assertEquals("fresh", cache.cache(guarded(7, 1)) { _, _ -> "fresh" })
        }

        test("guarded batch discards all candidates when its storage predicate cancels the attempt") {
            val selected = guarded.many(7, listOf(1, 2))
            cancelledPublicationAttempt {
                val job = currentCoroutineContext().job
                cache.cache(selected, cacheIf = { value ->
                    if (value == "late-2") job.cancel()
                    true
                }) { keys, _ -> keys.associateWith { "late-$it" } }
            }

            val loaded = mutableListOf<Int>()
            val results = cache.cache(selected) { keys, _ ->
                loaded += keys
                keys.associateWith { "fresh-$it" }
            }
            assertEquals(listOf(1, 2), loaded)
            assertEquals(mapOf(1 to "fresh-1", 2 to "fresh-2"), results)
        }

        test("sequential guarded publication keeps earlier entries and stops at a cancelled predicate") {
            val loaded = mutableListOf<Int>()
            cancelledPublicationAttempt {
                val job = currentCoroutineContext().job
                cache.cache(sequential(7, 2), cacheIf = { value ->
                    if (value == "first-1") job.cancel()
                    true
                }) { key, _ ->
                    loaded += key
                    "first-$key"
                }
            }

            assertEquals(listOf(0, 1), loaded)
            assertEquals("first-0", cache.cache(sequential(7, 0)) { _, _ -> error("Expected the earlier publication") })
            assertEquals("fresh-1", cache.cache(sequential(7, 1)) { key, _ -> "fresh-$key" })
        }

        test("selected string publication rejects a loader result after cancellation was caught") {
            cancelledPublicationAttempt {
                cache.cache(strings.many(1, 2)) { keys, _ -> catchCancellationReturning(keys.associateWith { "late" }) }
            }
            assertNoValuesPublished()
            assertEquals("fresh", cache.cache(strings(1)) { "fresh" })
        }

        test("selected hash publication rejects a loader result after cancellation was caught") {
            cancelledPublicationAttempt {
                cache.cache(hashes.many(7, listOf(1, 2))) { keys, _ -> catchCancellationReturning(keys.associateWith { "late" }) }
            }
            assertNoValuesPublished()
            assertEquals("fresh", cache.cache(hashes(7, 1)) { "fresh" })
        }

        test("selected membership publication rejects a loader result after cancellation was caught") {
            cancelledPublicationAttempt {
                cache.cache(members.many(7, listOf(1, 2))) { keys, _ -> catchCancellationReturning(keys.associateWith { true }) }
            }
            assertNoValuesPublished()
            assertEquals(false, cache.cache(members(7, 1)) { false })
        }

        test("selected classification publication rejects a loader result after cancellation was caught") {
            cancelledPublicationAttempt {
                cache.cache(classifications.many(7, listOf(1, 2))) { keys, _ ->
                    catchCancellationReturning(keys.associateWith { PublicationClassification.First })
                }
            }
            assertNoValuesPublished()
            assertEquals(PublicationClassification.Second, cache.cache(classifications(7, 1)) { PublicationClassification.Second })
        }
    }
}

private suspend fun cancelledPublicationAttempt(block: suspend () -> Unit) = supervisorScope {
    val attempt = async(start = CoroutineStart.UNDISPATCHED) { block() }
    assertFailsWith<CancellationException> { attempt.await() }
}

private suspend fun <R> catchCancellationReturning(value: R): R {
    currentCoroutineContext().cancel()
    return try {
        awaitCancellation()
    } catch (_: CancellationException) {
        value
    }
}
