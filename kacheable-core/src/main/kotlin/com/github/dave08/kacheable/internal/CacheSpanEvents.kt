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

internal data class StorageRead(val attempt: CacheReadAttempt, val batch: Boolean = false)
internal data object StorageWrite

private val reads = CacheReadAttempt.entries.map { StorageRead(it) }
private val batches = CacheReadAttempt.entries.map { StorageRead(it, batch = true) }
internal val CacheReadAttempt.readStart get() = reads[ordinal]
internal val CacheReadAttempt.batchReadStart get() = batches[ordinal]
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

internal inline fun <T> Observer.timedEvent(read: StorageRead, block: () -> T): T {
    if (!enabled) return block()
    val start = System.nanoTime()
    var result = CacheReadResult.Failed
    try {
        val value = block()
        result = when {
            value == null -> if (read.batch) CacheReadResult.Conflict else CacheReadResult.Absent
            read.batch && value is Map<*, *> && value.isEmpty() -> CacheReadResult.Absent
            else -> CacheReadResult.Present
        }
        return value
    } finally {
        event(CacheEvent.ReadCompleted(read.attempt, result, elapsedSince(start)))
    }
}

@Suppress("UNUSED_PARAMETER")
internal inline fun <T> Observer.timedEvent(write: StorageWrite, stored: (T) -> Boolean = { true }, block: () -> T): T {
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
