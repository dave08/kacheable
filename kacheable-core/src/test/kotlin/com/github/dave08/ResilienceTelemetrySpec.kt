package com.github.dave08

import com.github.dave08.kacheable.CacheDiagnosticStage
import com.github.dave08.kacheable.CacheResilienceObservation
import com.github.dave08.kacheable.CacheOperation
import com.github.dave08.kacheable.CacheOperationResult
import com.github.dave08.kacheable.CacheResilienceMetric
import com.github.dave08.kacheable.CacheResilienceResult
import com.github.dave08.kacheable.CacheResilienceStage
import com.github.dave08.kacheable.CacheStorageKind
import com.github.dave08.kacheable.CacheTelemetry
import com.github.dave08.kacheable.InMemoryCacheTelemetry
import com.github.dave08.kacheable.SafeCacheTelemetry
import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

val ResilienceTelemetrySpec by testSuite {
    test("resilience stages add bounded detail without replacing operation results") {
        val telemetry = InMemoryCacheTelemetry(recentEventCapacity = 20)
        val observation = assertIs<CacheResilienceObservation>(
            telemetry.begin(CacheOperation("resilience", CacheStorageKind.String)),
        )
        for (stage in CacheResilienceStage.entries) {
            for (result in CacheResilienceResult.entries) observation.resilienceFailure(stage, result)
        }
        observation.complete(CacheOperationResult.Failed, 100)

        val series = telemetry.snapshot()["resilience"].single()
        val expected = CacheResilienceStage.entries.flatMap { stage ->
            CacheResilienceResult.entries.map { result -> CacheResilienceMetric(stage, result) to 1L }
        }.toMap()
        assertEquals(expected, series.resilienceFailures)
        assertEquals(1L, series.operations[CacheOperationResult.Failed])
        assertTrue(series.loaders.isEmpty())
        assertEquals(0, series.waiters.current)
        assertEquals(6, telemetry.recentEvents().count { it.stage is CacheDiagnosticStage.ResilienceFailure })
        assertTrue(telemetry.render().contains("resilience-failure stage=Cleanup result=Timeout"))
    }

    test("throwing resilience telemetry cannot change cache behavior") {
        val telemetry = SafeCacheTelemetry(CacheTelemetry {
            object : CacheResilienceObservation {
                override fun resilienceFailure(stage: CacheResilienceStage, result: CacheResilienceResult) {
                    error("telemetry failure")
                }
            }
        })
        assertIs<CacheResilienceObservation>(telemetry.begin(CacheOperation("safe-resilience", CacheStorageKind.String)))
            .resilienceFailure(CacheResilienceStage.Cleanup, CacheResilienceResult.Failure)
    }
}
