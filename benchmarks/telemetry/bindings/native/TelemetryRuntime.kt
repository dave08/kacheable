package kacheable

import com.github.dave08.kacheable.Kacheable
import com.github.dave08.kacheable.NoopCacheTelemetry
import com.github.dave08.kacheable.store.InMemoryKacheableStore
import io.micrometer.core.instrument.MeterRegistry

internal fun telemetryRuntime(
    mode: Mode,
    store: InMemoryKacheableStore,
    registry: MeterRegistry,
): TelemetryRuntime {
    val telemetry = when (mode) {
        Mode.Disabled -> NoopCacheTelemetry
        Mode.Micrometer -> metrics(registry)
        Mode.Unrecorded, Mode.Recording -> tracing()
        // Old adapter factories accepted three recorders. Compare the same two active sinks.
        Mode.Combined -> combined(NoopCacheTelemetry, metrics(registry), tracing())
    }
    return TelemetryRuntime(Kacheable(store, telemetry = telemetry))
}
