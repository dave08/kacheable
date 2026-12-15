package kacheable

import com.github.dave08.kacheable.InMemoryCacheTelemetry
import com.github.dave08.kacheable.Kacheable
import com.github.dave08.kacheable.NoopCacheTelemetry
import com.github.dave08.kacheable.cache
import com.github.dave08.kacheable.cacheKey
import com.github.dave08.kacheable.exact
import com.github.dave08.kacheable.keyPart
import com.github.dave08.kacheable.returns
import com.github.dave08.kacheable.store.InMemoryKacheableStore
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import io.opentelemetry.context.Context
import io.opentelemetry.extension.kotlin.asContextElement
import io.opentelemetry.sdk.trace.ReadableSpan
import io.opentelemetry.sdk.trace.SdkTracerProvider
import io.opentelemetry.sdk.trace.SpanLimits
import java.lang.management.ManagementFactory
import java.util.Locale
import kotlinx.coroutines.withContext

private const val WARMUPS = 5
private const val SAMPLES = 7
private const val INSTRUMENTED_CALLS = 15_000
private const val DISABLED_CALLS = 100_000
private const val NAME = "telemetry-benchmark"
private const val VALUE = "cache-payload"

private enum class Mode(val label: String, val recording: Boolean = false) {
    Disabled("disabled"),
    Micrometer("micrometer"),
    Unrecorded("otel-unrecorded"),
    Recording("otel-recording", true),
    Combined("combined", true),
}

val TelemetryPerformanceSpec by testSuite(testConfig = TestConfig.testScope(isEnabled = false)) {
    test("real registry and recording spans report every timed cache operation") {
        // Include the real span event cost. A default 128-event limit would discard most samples.
        SdkTracerProvider.builder()
            .setSpanLimits(SpanLimits.builder().setMaxNumberOfEvents(2 * INSTRUMENTED_CALLS).build())
            .build().use { provider ->
                for (mode in Mode.entries) measureAdapters(mode, provider, miss = false)
                measureAdapters(Mode.Combined, provider, miss = true)
            }
    }
}

private suspend fun measureAdapters(
    mode: Mode,
    provider: SdkTracerProvider,
    miss: Boolean,
) {
    val registry = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)
    try {
        runSamples(mode, provider, registry, miss)
    } finally {
        registry.close()
    }
}

private suspend fun runSamples(
    mode: Mode,
    provider: SdkTracerProvider,
    registry: PrometheusMeterRegistry,
    miss: Boolean,
) {
    val memory = InMemoryCacheTelemetry()
    val hook = when (mode) {
        Mode.Disabled -> NoopCacheTelemetry
        Mode.Micrometer -> metrics(registry)
        Mode.Unrecorded, Mode.Recording -> tracing()
        Mode.Combined -> combined(memory, metrics(registry), tracing())
    }
    val store = InMemoryKacheableStore()
    val key = cacheKey(NAME, returns<String>(), key = exact(keyPart<Int>("id")))
    val cache = Kacheable(store, telemetry = hook)
    // The uninstrumented control needs the same warmup volume as the stored hot-hit suite.
    val calls = if (mode == Mode.Disabled) DISABLED_CALLS else INSTRUMENTED_CALLS
    val refs = List(calls) { key(if (miss) it else 0) }
    if (!miss) Kacheable(store).cache(refs.first()) { VALUE }
    val tracer = provider.get("kacheable-benchmark")
    val sampleCount = WARMUPS + SAMPLES
    val times = mutableListOf<Double>()
    val allocations = mutableListOf<Long>()
    val bean = (ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean)
        ?.takeIf { it.isThreadAllocatedMemorySupported && it.isThreadAllocatedMemoryEnabled }

    repeat(sampleCount) { round ->
        if (miss) store.map.clear()
        val span = if (mode.recording) tracer.spanBuilder(NAME).setNoParent().startSpan() else null
        val context = if (span == null) Context.root() else Context.root().with(span)
        var loads = 0
        try {
            withContext(context.asContextElement()) {
                val thread = Thread.currentThread()
                val before = bean?.getThreadAllocatedBytes(thread.id)
                val started = System.nanoTime()
                for (ref in refs) {
                    check(cache.cache(ref) { loads++; VALUE } == VALUE)
                }
                val elapsed = System.nanoTime() - started
                if (round >= WARMUPS) {
                    if (before != null && before >= 0 && thread === Thread.currentThread()) {
                        allocations += (bean.getThreadAllocatedBytes(thread.id) - before) / calls
                    }
                    times += elapsed.toDouble() / calls
                }
            }
        } finally {
            span?.end()
        }
        check(loads == if (miss) calls else 0)
        if (span != null) {
            val events = (span as ReadableSpan).toSpanData().events
            check(events.count { it.name == "cache.operation" } == calls)
            check(events.count { it.name == "cache.load" } == loads)
        }
    }
    val expected = sampleCount.toLong() * calls
    if (mode == Mode.Combined || mode == Mode.Micrometer) {
        val count = registry.get("kacheable.cache.operations").counters().sumOf { it.count() }
        check(count == expected.toDouble()) { "Expected $expected recorded operations, saw $count" }
    }
    if (mode == Mode.Combined) {
        check(memory.snapshot()[NAME].single().operations.values.sum() == expected)
    }
    val path = if (miss) "miss" else "hit"
    val median = String.format(Locale.ROOT, "%.1f", times.sorted()[SAMPLES / 2])
    val bytes = allocations.sorted().getOrNull(SAMPLES / 2).takeIf { allocations.size == SAMPLES }
    println(
        "KACHEABLE_PERF telemetry-${mode.label}-$path ns_per_op=$median " +
            "sample_operations=$calls thread_bytes_per_op=${bytes ?: "unavailable"} samples=${times.joinToString(",")}",
    )
}
