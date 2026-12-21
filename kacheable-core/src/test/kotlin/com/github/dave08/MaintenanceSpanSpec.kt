@file:OptIn(kotlin.time.ExperimentalTime::class)

package com.github.dave08

import com.github.dave08.kacheable.CacheConfig
import com.github.dave08.kacheable.CacheMaintenanceOperation
import com.github.dave08.kacheable.CacheStep
import com.github.dave08.kacheable.Kacheable
import com.github.dave08.kacheable.NoopCacheSnapshotStore
import com.github.dave08.kacheable.SnapshotRestore
import com.github.dave08.kacheable.blocking.BlockingKacheable
import com.github.dave08.kacheable.blocking.store.BlockingKacheableStore
import com.github.dave08.kacheable.defaultCacheNamingStrategy
import com.github.dave08.kacheable.internal.snapshot.CacheSnapshotCoordinator
import com.github.dave08.kacheable.internal.storage.StoreEntryName
import com.github.dave08.kacheable.persistentSnapshot
import com.github.dave08.kacheable.store.InMemoryKacheableStore
import com.github.dave08.kacheable.store.KacheableStore
import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

val MaintenanceSpanSpec by testSuite {
    test("raw invalidation finishes one batch with unique cache names before a suspending callback fails") {
        val memory = CacheRecorder()
        val deleted = mutableListOf<String>()
        val cache = Kacheable(object : KacheableStore by InMemoryKacheableStore() {
            override suspend fun delete(key: String) {
                deleted += key
            }
        })
        withTestSpan(memory) {
            assertFailsWith<IllegalStateException> {
                cache.invalidate<Unit>("a" to listOf(1), "b" to listOf(2), "a" to listOf(3)) {
                    assertDeletionBatch(deleted, memory)
                    error("callback failed")
                }
            }
        }
        assertDeletionBatch(deleted, memory)
    }

    test("raw invalidation finishes one batch with unique cache names before a blocking callback fails") {
        val memory = CacheRecorder()
        val deleted = mutableListOf<String>()
        val cache = BlockingKacheable(object : BlockingKacheableStore by InMemoryBlockingKacheableStore() {
            override fun delete(key: String) {
                deleted += key
            }
        })
        withBlockingTestSpan(memory) {
            assertFailsWith<IllegalStateException> {
                cache.invalidate<Unit>("a" to listOf(1), "b" to listOf(2), "a" to listOf(3)) {
                    assertDeletionBatch(deleted, memory)
                    error("callback failed")
                }
            }
        }
        assertDeletionBatch(deleted, memory)
    }

    test("a storage failure fails the invalidation and skips the callback") {
        val memory = CacheRecorder()
        var attempts = 0
        val cache = Kacheable(object : KacheableStore by InMemoryKacheableStore() {
            override suspend fun delete(key: String) {
                attempts++
                error("delete failed")
            }
        })
        withTestSpan(memory) {
            assertFailsWith<IllegalStateException> {
                cache.invalidate<Unit>("a" to listOf(1)) { throw AssertionError("callback ran") }
            }
        }
        assertEquals(1, attempts)
        val failed = memory.spans.single()
        val step = failed.descriptor as CacheStep.Maintenance
        assertEquals("a", step.cacheName)
        assertEquals(CacheMaintenanceOperation.InvalidateEntry, step.operation)
        assertEquals("delete failed", failed.failure?.message)
    }

    test("empty snapshots report skipped for both restore paths and flush") {
        val memory = CacheRecorder()
        withTestSpan(memory) {
            val config = CacheConfig("empty", snapshot = persistentSnapshot(SnapshotRestore.BackgroundWithOnDemandChunks))
            val coordinator = CacheSnapshotCoordinator(
                store = InMemoryKacheableStore(),
                snapshotStore = NoopCacheSnapshotStore,
                configs = mapOf(config.name to config),
                namingStrategy = defaultCacheNamingStrategy(),
                scope = this,
            )
            assertFalse(coordinator.restoreCache(config.name))
            coordinator.restoreEntry(config.name, StoreEntryName.Layered("key", "field"))
            assertFalse(coordinator.flush(config.name))
        }
        val operations = memory.spans.map { span ->
            val step = span.descriptor as CacheStep.Maintenance
            assertEquals("empty", step.cacheName)
            assertTrue(span.skipped)
            step.operation
        }
        assertEquals(
            listOf(
                CacheMaintenanceOperation.SnapshotRestore,
                CacheMaintenanceOperation.SnapshotRestore,
                CacheMaintenanceOperation.SnapshotFlush,
            ),
            operations,
        )
    }
}

private fun assertDeletionBatch(deleted: List<String>, memory: CacheRecorder) {
    assertEquals(listOf("a:1", "b:2", "a:3"), deleted)
    val span = memory.spans.single()
    val step = span.descriptor as CacheStep.Maintenance
    assertEquals(listOf("a", "b"), listOf(step.cacheName) + step.additionalNames)
    assertEquals(CacheMaintenanceOperation.InvalidateEntry, step.operation)
    assertTrue(span.finished)
    assertEquals(null, span.failure)
    assertFalse(span.skipped)
}
