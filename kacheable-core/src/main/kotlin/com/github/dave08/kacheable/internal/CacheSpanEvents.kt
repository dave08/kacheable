package com.github.dave08.kacheable.internal

import com.github.dave08.kacheable.CacheEvent
import com.github.dave08.kacheable.CacheExecution
import com.github.dave08.kacheable.CacheLoadRole
import com.github.dave08.kacheable.CacheLoadTrigger
import com.github.dave08.kacheable.CacheReadAttempt
import com.github.dave08.kacheable.CacheReadResult
import com.github.dave08.kacheable.CacheResilienceResult
import com.github.dave08.kacheable.CacheResilienceStage
import com.github.dave08.kacheable.CacheStep
import com.github.dave08.kacheable.CacheWaitReason
import com.github.dave08.kacheable.CacheWriteResult
import com.github.dave08.kacheable.Observer

internal val writeSkipped = CacheEvent.WriteCompleted(CacheWriteResult.Skipped, 0L)

private val backgrounds = CacheLoadTrigger.entries.map { CacheStep.Background(it) }
internal val CacheLoadTrigger.backgroundStep get() = backgrounds[ordinal]

private val loaders = CacheLoadTrigger.entries.map { trigger ->
    CacheExecution.entries.map { CacheStep.Load(trigger, it) }
}
private val waits = CacheWaitReason.entries.map { reason ->
    CacheLoadRole.entries.map { CacheStep.Wait(reason, it) }
}
private val failures = CacheResilienceStage.entries.map { stage ->
    CacheResilienceResult.entries.map { CacheEvent.ResilienceFailure(stage, it) }
}

internal fun loaderStart(trigger: CacheLoadTrigger, execution: CacheExecution) = loaders[trigger.ordinal][execution.ordinal]
internal fun waitStart(reason: CacheWaitReason, role: CacheLoadRole) = waits[reason.ordinal][role.ordinal]
internal fun resilienceFailure(stage: CacheResilienceStage, result: CacheResilienceResult) =
    failures[stage.ordinal][result.ordinal]

// A missing versioned read indicates a conflict. An empty result is a valid read.
internal fun batchReadResult(values: Map<*, *>?): CacheReadResult = when {
    values == null -> CacheReadResult.Conflict
    values.isEmpty() -> CacheReadResult.Absent
    else -> CacheReadResult.Present
}

internal inline fun <T> Observer.timedRead(
    attempt: CacheReadAttempt,
    classify: (T) -> CacheReadResult = { if (it == null) CacheReadResult.Absent else CacheReadResult.Present },
    block: () -> T,
): T {
    if (!enabled) return block()
    val start = System.nanoTime()
    var result = CacheReadResult.Failed
    try {
        val value = block()
        result = classify(value)
        return value
    } finally {
        event(CacheEvent.ReadCompleted(attempt, result, elapsedSince(start)))
    }
}

internal inline fun <T> Observer.timedWrite(stored: (T) -> Boolean = { true }, block: () -> T): T {
    if (!enabled) return block()
    val start = System.nanoTime()
    var result = CacheWriteResult.Failed
    try {
        val value = block()
        result = if (stored(value)) CacheWriteResult.Stored else CacheWriteResult.Skipped
        return value
    } finally {
        event(CacheEvent.WriteCompleted(result, elapsedSince(start)))
    }
}
