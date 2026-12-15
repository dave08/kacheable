package com.github.dave08

import com.github.dave08.kacheable.CacheDiagnosticStage
import com.github.dave08.kacheable.CacheExecution
import com.github.dave08.kacheable.CacheLoadResult
import com.github.dave08.kacheable.CacheLoadRole
import com.github.dave08.kacheable.CacheLoadTrigger
import com.github.dave08.kacheable.CacheMaintenanceEvent
import com.github.dave08.kacheable.CacheMaintenanceOperation
import com.github.dave08.kacheable.CacheMaintenanceResult
import com.github.dave08.kacheable.CacheObservation
import com.github.dave08.kacheable.CacheOperation
import com.github.dave08.kacheable.CacheOperationId
import com.github.dave08.kacheable.CacheOperationResult
import com.github.dave08.kacheable.CacheReadAttempt
import com.github.dave08.kacheable.CacheReadResult
import com.github.dave08.kacheable.CacheResilienceObservation
import com.github.dave08.kacheable.CacheResilienceResult
import com.github.dave08.kacheable.CacheResilienceStage
import com.github.dave08.kacheable.CacheStorageKind
import com.github.dave08.kacheable.CacheTelemetry
import com.github.dave08.kacheable.CacheWaitReason
import com.github.dave08.kacheable.CacheWriteResult
import com.github.dave08.kacheable.InMemoryCacheTelemetry
import com.github.dave08.kacheable.Kacheable
import com.github.dave08.kacheable.NoopCacheObservation
import com.github.dave08.kacheable.NoopCacheTelemetry
import com.github.dave08.kacheable.cache
import com.github.dave08.kacheable.store.InMemoryKacheableStore
import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame

val CompositeCacheTelemetrySpec by testSuite {
    test("empty and single enabled compositions reuse the original telemetry") {
        val telemetry = CacheTelemetry { NoopCacheObservation }
        assertSame(NoopCacheTelemetry, CacheTelemetry.combine())
        assertSame(NoopCacheTelemetry, CacheTelemetry.combine(null, NoopCacheTelemetry))
        assertSame(telemetry, CacheTelemetry.combine(NoopCacheTelemetry, null, telemetry))
        assertSame(NoopCacheObservation, CacheTelemetry.combine(telemetry, telemetry).begin(operation))
    }

    test("every event reaches each compatible delegate even when preceding delegates throw") {
        val legacy = StageRecorder()
        val resilient = StageRecorder(CacheOperationId(7))
        val last = StageRecorder(CacheOperationId(8), "request-9")
        val throwingBegin = object : CacheTelemetry {
            override fun begin(operation: CacheOperation): CacheObservation = error("begin failed")
            override fun maintenance(event: CacheMaintenanceEvent) = error("maintenance failed")
        }
        val throwingObservation = object : StageRecorder() {
            override val operationId: CacheOperationId? get() = error("id failed")
            override val correlationId: String? get() = error("correlation failed")
            override fun record(stage: CacheDiagnosticStage) = error("callback failed")
        }
        val maintenanceEvents = mutableListOf<CacheMaintenanceEvent>()
        val operations = mutableListOf<CacheOperation>()
        val combined = CacheTelemetry.combine(
            throwingBegin,
            CacheTelemetry { throwingObservation },
            CacheTelemetry { object : CacheObservation by legacy {} },
            CacheTelemetry { resilient },
            object : CacheTelemetry {
                override fun begin(operation: CacheOperation): CacheObservation {
                    operations.add(operation)
                    return last
                }

                override fun maintenance(event: CacheMaintenanceEvent) {
                    maintenanceEvents.add(event)
                }
            },
        )

        val observation = assertIs<CacheResilienceObservation>(combined.begin(operation))
        assertEquals(CacheOperationId(7), observation.operationId)
        assertEquals("request-9", observation.correlationId)
        observation.sendEvents()
        combined.maintenance(maintenance)

        assertEquals(listOf(operation), operations)
        assertEquals(expectedStages.filterNot { it is CacheDiagnosticStage.ResilienceFailure }, legacy.stages)
        assertEquals(expectedStages, resilient.stages)
        assertEquals(expectedStages, last.stages)
        assertEquals(listOf(maintenance), maintenanceEvents)
    }

    test("a single active observation within a composition stays protected") {
        val broken = CacheTelemetry {
            object : StageRecorder() {
                override fun record(stage: CacheDiagnosticStage) = error("callback failed")
            }
        }
        val idle = CacheTelemetry { NoopCacheObservation }
        val observation = assertIs<CacheResilienceObservation>(CacheTelemetry.combine(idle, broken).begin(operation))
        observation.sendEvents()
    }

    test("nested cache operations retain the composed operation ID and correlation") {
        val metrics = CacheTelemetry { NoopCacheObservation }
        val diagnostics = InMemoryCacheTelemetry(recentEventCapacity = 20)
        val cache = Kacheable(
            InMemoryKacheableStore(),
            telemetry = CacheTelemetry.combine(metrics, diagnostics),
            correlationProvider = { "request-42" },
        )

        val result = cache.cache("outer-cache", 1) {
            cache.cache("inner-cache", 1) { "payload" }
        }
        val starts = diagnostics.recentEvents().filter { it.stage == CacheDiagnosticStage.Started }
        val outer = starts.single { it.context.cacheName == "outer-cache" }
        val inner = starts.single { it.context.cacheName == "inner-cache" }
        assertEquals("payload", result)
        assertEquals(outer.context.operationId, inner.context.parentOperationId)
        assertEquals("request-42", inner.context.correlationId)
    }
}

private val operation = CacheOperation("composed-cache", CacheStorageKind.String)
private val maintenance = CacheMaintenanceEvent(
    operation.cacheName, operation.storage, CacheMaintenanceOperation.InvalidateEntry,
    CacheMaintenanceResult.Success, 11, 1,
)

private val expectedStages = listOf(
    CacheDiagnosticStage.StorageRead(CacheReadAttempt.Hot, CacheReadResult.Absent, 1),
    CacheDiagnosticStage.LoadWaitStarted(CacheWaitReason.ConcurrencyLimit, CacheLoadRole.Leader),
    CacheDiagnosticStage.LoadWait(CacheWaitReason.ConcurrencyLimit, CacheLoadRole.Leader, 2),
    CacheDiagnosticStage.LoaderStarted(CacheLoadTrigger.Miss, CacheExecution.Foreground),
    CacheDiagnosticStage.LoaderCompleted(CacheLoadTrigger.Miss, CacheExecution.Foreground, CacheLoadResult.Success, 3),
    CacheDiagnosticStage.StorageWrite(CacheWriteResult.Stored, 4),
    CacheDiagnosticStage.PartitionConflict(1, true),
    CacheDiagnosticStage.ResilienceFailure(CacheResilienceStage.Cleanup, CacheResilienceResult.Failure),
    CacheDiagnosticStage.Completed(CacheOperationResult.Loaded, 5),
)

private fun CacheResilienceObservation.sendEvents() {
    storageRead(CacheReadAttempt.Hot, CacheReadResult.Absent, 1)
    loadWaitStarted(CacheWaitReason.ConcurrencyLimit, CacheLoadRole.Leader)
    loadWait(CacheWaitReason.ConcurrencyLimit, CacheLoadRole.Leader, 2)
    loaderStarted(CacheLoadTrigger.Miss, CacheExecution.Foreground)
    loaderCompleted(CacheLoadTrigger.Miss, CacheExecution.Foreground, CacheLoadResult.Success, 3)
    storageWrite(CacheWriteResult.Stored, 4)
    partitionConflict(1, true)
    resilienceFailure(CacheResilienceStage.Cleanup, CacheResilienceResult.Failure)
    complete(CacheOperationResult.Loaded, 5)
}

private open class StageRecorder(
    override val operationId: CacheOperationId? = null,
    override val correlationId: String? = null,
) : CacheResilienceObservation {
    val stages = mutableListOf<CacheDiagnosticStage>()

    open fun record(stage: CacheDiagnosticStage) {
        stages.add(stage)
    }

    override fun storageRead(attempt: CacheReadAttempt, result: CacheReadResult, durationNanos: Long) =
        record(CacheDiagnosticStage.StorageRead(attempt, result, durationNanos))

    override fun loadWaitStarted(reason: CacheWaitReason, role: CacheLoadRole) =
        record(CacheDiagnosticStage.LoadWaitStarted(reason, role))

    override fun loadWait(reason: CacheWaitReason, role: CacheLoadRole, durationNanos: Long) =
        record(CacheDiagnosticStage.LoadWait(reason, role, durationNanos))

    override fun loaderStarted(trigger: CacheLoadTrigger, execution: CacheExecution) =
        record(CacheDiagnosticStage.LoaderStarted(trigger, execution))

    override fun loaderCompleted(
        trigger: CacheLoadTrigger,
        execution: CacheExecution,
        result: CacheLoadResult,
        durationNanos: Long,
    ) = record(CacheDiagnosticStage.LoaderCompleted(trigger, execution, result, durationNanos))

    override fun storageWrite(result: CacheWriteResult, durationNanos: Long) =
        record(CacheDiagnosticStage.StorageWrite(result, durationNanos))

    override fun partitionConflict(attempt: Int, willRetry: Boolean) =
        record(CacheDiagnosticStage.PartitionConflict(attempt, willRetry))

    override fun resilienceFailure(stage: CacheResilienceStage, result: CacheResilienceResult) =
        record(CacheDiagnosticStage.ResilienceFailure(stage, result))

    override fun complete(result: CacheOperationResult, durationNanos: Long) =
        record(CacheDiagnosticStage.Completed(result, durationNanos))
}
