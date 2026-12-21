package com.github.dave08.kacheable

/** Cache work with a start and a completion. Storage I/O emits a single timed event. */
sealed interface CacheStep : SpanDescriptor {
    sealed interface Live : CacheStep

    data class Background(val trigger: CacheLoadTrigger) : CacheStep

    data class Wait(val reason: CacheWaitReason, val role: CacheLoadRole) : Live
    data class Load(val trigger: CacheLoadTrigger, val execution: CacheExecution) : Live

    data class Maintenance(
        val cacheName: String,
        val storage: CacheStorageKind,
        val operation: CacheMaintenanceOperation,
        val additionalNames: List<String> = emptyList(),
    ) : CacheStep
}

data object LoadIncomplete : Event
