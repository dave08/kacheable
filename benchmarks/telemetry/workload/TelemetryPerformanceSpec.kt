package kacheable

import com.github.dave08.kacheable.Kacheable
import com.github.dave08.kacheable.cache
import com.github.dave08.kacheable.cacheKey
import com.github.dave08.kacheable.exact
import com.github.dave08.kacheable.keyPart
import com.github.dave08.kacheable.returns
import com.github.dave08.kacheable.store.InMemoryKacheableStore
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.context.Context
import io.opentelemetry.extension.kotlin.asContextElement
import io.opentelemetry.sdk.trace.ReadableSpan
import io.opentelemetry.sdk.trace.SdkTracerProvider
import io.opentelemetry.sdk.trace.SpanLimits
import java.lang.management.ManagementFactory
import java.util.Locale
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.math.abs
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

private const val WINDOW = 9
private const val MIN_WARMUPS = 4 * WINDOW
private const val MAX_WARMUPS = 10 * WINDOW
private const val SAMPLES = 15
private const val MAX_DRIFT = 0.10
private const val INSTRUMENTED_CALLS = 15_000
private const val DISABLED_CALLS = 100_000
private const val NAME = "telemetry-benchmark"
private const val VALUE = "cache-payload"

internal enum class Mode(val label: String, val recording: Boolean = false) {
    Disabled("disabled"),
    Micrometer("micrometer"),
    Unrecorded("otel-unrecorded"),
    Recording("otel-recording", true),
    Combined("combined", true),
}

internal class TelemetryRuntime(
    val cache: Kacheable,
    val context: CoroutineContext = EmptyCoroutineContext,
)

// Each scenario gets a fresh JVM. The mixed diagnostic deliberately keeps the original order.
fun main(args: Array<String>) = runBlocking {
    val selected = args.single()
    var ran = false
    SdkTracerProvider.builder()
        .setSpanLimits(SpanLimits.builder().setMaxNumberOfEvents(2 * INSTRUMENTED_CALLS).build())
        .build().use { provider ->
            for (miss in listOf(false, true)) {
                for (mode in Mode.entries) {
                    val name = "${mode.label}-" + if (miss) "miss" else "hit"
                    if (selected != "mixed" && selected != name) continue
                    measureAdapters(mode, provider, miss)
                    ran = true
                }
            }
        }
    check(ran) { "Unknown telemetry workload $selected" }
}

// The two warmup windows are disjoint. Never discard and retry a slow scored window.
private fun List<Double>.median(): Double = sorted()[size / 2]

private fun stable(previous: List<Double>, current: List<Double>): Boolean {
    val center = current.median()
    return center > 0 && abs(previous.median() - center) <= MAX_DRIFT * center &&
        current.map { abs(it - center) }.median() <= MAX_DRIFT * center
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
    val store = InMemoryKacheableStore()
    val key = cacheKey(NAME, returns<String>(), key = exact(keyPart<Int>("id")))
    val runtime = telemetryRuntime(mode, store, registry)
    val cache = runtime.cache
    // The uninstrumented hot-hit control needs the same warmup volume as the stored suite.
    val calls = if (!miss && mode == Mode.Disabled) DISABLED_CALLS else INSTRUMENTED_CALLS
    val refs = List(calls) { key(if (miss) it else 0) }
    if (!miss) Kacheable(store).cache(refs.first()) { VALUE }
    val tracer = provider.get("kacheable-benchmark")
    val times = mutableListOf<Double>()
    val cpu = mutableListOf<Double>()
    val allocations = mutableListOf<Long>()
    val bean = ManagementFactory.getThreadMXBean()
    val cpuEnabled = bean.isCurrentThreadCpuTimeSupported && bean.isThreadCpuTimeEnabled
    val allocator = (bean as? com.sun.management.ThreadMXBean)
        ?.takeIf { it.isThreadAllocatedMemorySupported && it.isThreadAllocatedMemoryEnabled }
    var warmups = 0
    var converged = false
    while (warmups == 0 || times.size < warmups + SAMPLES) {
        if (miss) store.map.clear()
        val span = if (mode.recording) tracer.spanBuilder(NAME).setNoParent().startSpan() else null
        val context = if (span == null) Context.root() else Context.root().with(span)
        var loads = 0
        try {
            withContext(context.asContextElement() + runtime.context) {
                val thread = Thread.currentThread()
                val cpuStart = if (cpuEnabled) bean.currentThreadCpuTime else null
                val before = allocator?.getThreadAllocatedBytes(thread.id)
                val started = System.nanoTime()
                for (ref in refs) check(cache.cache(ref) { loads++; VALUE } == VALUE)
                val elapsed = System.nanoTime() - started
                val after = allocator?.getThreadAllocatedBytes(thread.id)
                val cpuEnd = if (cpuEnabled) bean.currentThreadCpuTime else null
                check(thread === Thread.currentThread()) { "Benchmark moved between threads" }
                times += elapsed.toDouble() / calls
                if (cpuStart != null && cpuEnd != null && cpuStart >= 0 && cpuEnd >= cpuStart) {
                    cpu += (cpuEnd - cpuStart).toDouble() / calls
                }
                if (before != null && after != null && before >= 0 && after >= before) {
                    allocations += (after - before) / calls
                }
            }
        } finally {
            span?.end()
        }
        check(loads == if (miss) calls else 0)
        check(store.map.size == if (miss) calls else 1)
        if (span != null) {
            val events = (span as ReadableSpan).toSpanData().events
            val result = AttributeKey.stringKey("cache.result")
            val outcome = if (miss) "Loaded" else "CachedValue"
            check(events.size == calls + loads)
            check(events.count { it.name == "cache.operation" && it.attributes[result] == outcome } == calls)
            check(events.count { it.name == "cache.load" } == loads)
        }
        if (warmups == 0 && times.size >= MIN_WARMUPS && times.size % WINDOW == 0) {
            converged = stable(times.takeLast(2 * WINDOW).take(WINDOW), times.takeLast(WINDOW))
            if (converged || times.size == MAX_WARMUPS) warmups = times.size
        }
    }
    val expected = times.size.toLong() * calls
    if (mode == Mode.Combined || mode == Mode.Micrometer) {
        val outcome = if (miss) "loaded" else "cached_value"
        val count = registry.get("kacheable.cache.operations").tag("result", outcome).counters().sumOf { it.count() }
        check(count == expected.toDouble()) { "Expected $expected $outcome operations, saw $count" }
        val loads = registry.find("kacheable.cache.loads").counters().sumOf { it.count() }
        check(loads == if (miss) expected.toDouble() else 0.0)
    }
    val path = if (miss) "miss" else "hit"
    val samples = times.takeLast(SAMPLES)
    val settled = converged && stable(times.subList(warmups - WINDOW, warmups), samples)
    val median = String.format(Locale.ROOT, "%.1f", samples.median())
    val cpuNs = cpu.takeIf { it.size == times.size }?.takeLast(SAMPLES)?.median()
    val bytes = allocations.takeIf { it.size == times.size }?.takeLast(SAMPLES)?.sorted()?.get(SAMPLES / 2)
    println(
        "KACHEABLE_PERF telemetry-${mode.label}-$path ns_per_op=$median " +
            "sample_operations=$calls warmups=$warmups stable=$settled " +
            "thread_cpu_ns_per_op=${cpuNs ?: "unavailable"} thread_bytes_per_op=${bytes ?: "unavailable"} " +
            "samples=${samples.joinToString(",")}",
    )
}
