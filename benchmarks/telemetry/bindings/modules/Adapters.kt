package kacheable

import com.github.dave08.kacheable.CacheTelemetry
import com.github.dave08.kacheable.micrometer.MicrometerCacheTelemetry
import com.github.dave08.kacheable.opentelemetry.OpenTelemetryCacheTelemetry
import io.micrometer.core.instrument.MeterRegistry

internal fun metrics(registry: MeterRegistry): CacheTelemetry = MicrometerCacheTelemetry(registry)
internal fun tracing(): CacheTelemetry = OpenTelemetryCacheTelemetry()
internal fun combined(memory: CacheTelemetry, metrics: CacheTelemetry, traces: CacheTelemetry): CacheTelemetry =
    CacheTelemetry.combine(memory, metrics, traces)
