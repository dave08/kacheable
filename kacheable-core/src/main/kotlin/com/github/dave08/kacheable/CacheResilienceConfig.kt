package com.github.dave08.kacheable

import kotlin.time.Duration
import kotlin.time.Duration.Companion.ZERO

/**
 * Controls suspending cache miss and refresh builds. New budgets inherit global values when null.
 * Blocking caches retain their existing execution behavior.
 */
data class CacheResilienceConfig(
    val singleFlight: SingleFlightMode = SingleFlightMode.None,
    /** Legacy timeout; retains its existing mode-dependent scope, including admission where applicable. */
    val loadTimeout: Duration? = null,
    val maxConcurrentLoads: Int? = null,
    val staleOnFailure: Boolean = false,
    val staleOnTimeout: Boolean = false,
    /** Owned build budget. Null inherits the global value, then one minute; INFINITE explicitly disables it. */
    val executionTimeout: Duration? = null,
    /** Cumulative wait budget. Null inherits the global value, then 30 seconds; INFINITE disables it. */
    val coordinationTimeout: Duration? = null,
    /** Total best-effort Redis cleanup budget. Null inherits the global value, then five seconds; must be finite. */
    val cleanupTimeout: Duration? = null,
) {
    init {
        require(loadTimeout == null || loadTimeout > ZERO) {
            "loadTimeout must be positive when configured."
        }
        require(maxConcurrentLoads == null || maxConcurrentLoads > 0) {
            "maxConcurrentLoads must be positive when configured."
        }
        require(executionTimeout == null || executionTimeout > ZERO) { "executionTimeout must be positive." }
        require(coordinationTimeout == null || coordinationTimeout > ZERO) { "coordinationTimeout must be positive." }
        require(cleanupTimeout == null || (cleanupTimeout > ZERO && cleanupTimeout.isFinite())) {
            "cleanupTimeout must be positive and finite."
        }
    }
}

enum class SingleFlightMode {
    None,
    Local,
    Redis,
}
