package kacheable

import com.github.dave08.kacheable.Kacheable
import com.github.dave08.kacheable.micrometer.MicrometerCacheTelemetry
import com.github.dave08.kacheable.opentelemetry.OpenTelemetryCacheTelemetry
import com.github.dave08.kacheable.store.InMemoryKacheableStore
import io.micrometer.core.instrument.MeterRegistry
import kotlin.coroutines.EmptyCoroutineContext

internal fun telemetryRuntime(
    mode: Mode,
    store: InMemoryKacheableStore,
    registry: MeterRegistry,
): TelemetryRuntime {
    val context = when (mode) {
        Mode.Disabled -> EmptyCoroutineContext
        Mode.Micrometer -> MicrometerCacheTelemetry(registry).binding
        Mode.Unrecorded, Mode.Recording -> OpenTelemetryCacheTelemetry().binding
        Mode.Combined -> OpenTelemetryCacheTelemetry(decorate = MicrometerCacheTelemetry(registry)::wrap).binding
    }
    return TelemetryRuntime(Kacheable(store), context)
}
