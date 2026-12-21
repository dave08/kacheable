package com.github.dave08.kacheable.opentelemetry

import com.github.dave08.kacheable.*
import com.github.dave08.kacheable.blocking.BlockingKacheable
import com.github.dave08.kacheable.blocking.cache as blockingCache
import com.github.dave08.kacheable.store.CacheCodec
import com.github.dave08.kacheable.store.InMemoryKacheableStore
import com.github.dave08.kacheable.blocking.store.BlockingKacheableStore
import com.github.dave08.kacheable.micrometer.MicrometerCacheTelemetry
import de.infix.testBalloon.framework.core.testSuite
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.api.trace.Span
import io.opentelemetry.api.trace.SpanContext
import io.opentelemetry.api.trace.TraceFlags
import io.opentelemetry.api.trace.TraceState
import io.opentelemetry.api.trace.StatusCode
import io.opentelemetry.api.trace.Tracer
import io.opentelemetry.context.Context
import io.opentelemetry.context.ContextKey
import io.opentelemetry.extension.kotlin.asContextElement
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter
import io.opentelemetry.sdk.trace.SdkTracerProvider
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor
import kotlin.coroutines.CoroutineContext
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlinx.coroutines.*

private class BlockingStore : BlockingKacheableStore {
    private val entries = mutableMapOf<String, String>()
    override fun get(key: String) = entries[key]
    override fun set(key: String, value: String) { entries[key] = value }
    override fun setExpire(key: String, expiry: Duration) = Unit
    override fun delete(key: String) = error("unexpected delete")
    override fun deleteHashValue(key: String, field: String) = error("unexpected hash")
    override fun setHashValue(key: String, field: String, value: String) = error("unexpected hash")
    override fun getHashValue(key: String, field: String) = error("unexpected hash")
}

private fun SimpleMeterRegistry.operations(cache: String, result: String) =
    get("kacheable.cache.operations").tags("cache", cache, "result", result).counter().count()

private class Queue : CoroutineDispatcher() {
    private val work = ArrayDeque<Runnable>()
    override fun dispatch(context: CoroutineContext, block: Runnable) { work.addLast(block) }
    fun drain() { while (work.isNotEmpty()) work.removeFirst().run() }
}

private suspend fun detached(tracer: Tracer, sink: InMemorySpanExporter, children: Boolean, cancel: Boolean) {
    sink.reset()
    val registry = SimpleMeterRegistry()
    val driver = OpenTelemetryCacheTelemetry(if (children) tracer else null, decorate = MicrometerCacheTelemetry(registry)::wrap)
    val marker = ContextKey.named<String>("private")
    val http = tracer.spanBuilder("http").setNoParent().startSpan()
    val worker = tracer.spanBuilder("worker").setNoParent().startSpan()
    val queue = Queue()
    val job = SupervisorJob()
    val workerContext = Context.root().with(worker).with(marker, "worker")
    val scope = CoroutineScope(queue + job + workerContext.asContextElement() + OpenTelemetryCacheTelemetry(tracer).binding)
    val cache = Kacheable(InMemoryKacheableStore(), backgroundScope = scope)
    val ref = cacheKey("detached", returns<String>(), key = exact(keyPart<Int>("id")))(1)
    var calls = 0
    var seen: String? = "unstarted"
    withContext(Context.root().with(http).with(marker, "request").asContextElement() + driver.binding) {
        check(cache.cache(ref, missPolicy = CacheMissPolicy.loadInBackground { "fallback" }) {
            calls++
            seen = Context.current()[marker]
            tracer.spanBuilder("late-java").startSpan().end()
            cache.cache("nested", 1) { "nested" }
            "loaded"
        } == "fallback")
        check(Span.current() === http)
    }
    check(calls == 0)
    http.end()
    if (cancel) job.cancel()
    queue.drain()
    check(job.children.none())
    job.cancel()
    worker.end()
    assertEquals(1.0, registry.operations("detached", "background_fallback"))
    assertEquals(if (cancel) 1.0 else 2.0, registry.find("kacheable.cache.operations").counters().sumOf { it.count() })
    if (!cancel) {
        assertEquals(1.0, registry.operations("nested", "loaded"))
        assertEquals(1.0, registry.get("kacheable.cache.loads").tags("cache", "detached", "execution", "background").counter().count())
    }
    val all = sink.finishedSpanItems
    check(all.single { it.name == "worker" }.events.isEmpty())
    check(all.none { it.parentSpanId == worker.spanContext.spanId })
    if (cancel) {
        check(calls == 0 && all.none { it.name == "cache.background" })
    } else {
        check(calls == 1 && seen == null)
        check(cache.cache<String>(ref) { error("lost write") } == "loaded")
        val late = all.single { it.name == "late-java" }
        if (children) {
            val bg = all.single { it.name == "cache.background" }
            val foreground = all.single { it.parentSpanId == http.spanContext.spanId }
            check(foreground.name == "cache.operation" && bg.parentSpanId == foreground.spanId)
            check(bg.endEpochNanos > foreground.endEpochNanos && late.parentSpanId == bg.spanId)
            check(bg.events.single().name == "cache.load")
            check(all.single { it.name == "cache.operation" && it !== foreground }.parentSpanId == bg.spanId)
        } else {
            check(!late.parentSpanContext.isValid && all.none { it.name == "cache.background" })
        }
    }
}

private suspend fun nested(tracer: Tracer, sink: InMemorySpanExporter) {
    sink.reset()
    val cache = Kacheable(InMemoryKacheableStore())
    val http = tracer.spanBuilder("http").setNoParent().startSpan()
    val request = Context.root().with(http)
    val codec = object : CacheCodec<String> {
        override fun encode(value: String) = value
        override fun decode(value: String): String {
            tracer.spanBuilder("java-decode").startSpan().end()
            return value
        }
    }
    withContext(request.asContextElement() + OpenTelemetryCacheTelemetry(tracer).binding) {
        check(cache.invoke("outer", codec, 1) {
            val before = Span.current()
            check(before !== http)
            withContext(Dispatchers.Default) {
                yield()
                check(Span.current() === before)
                cache.cache("inner", 1) {
                    tracer.spanBuilder("database").startSpan().end()
                    "loaded"
                }
            }
            check(Span.current() === before)
            "loaded"
        } == "loaded")
        check(Span.current() === http)
        check(cache.invoke("outer", codec, 1) { error("unexpected miss") } == "loaded")
        check(Span.current() === http)
        for ((i,t) in listOf(IllegalStateException("business"), CancellationException("cancelled")).withIndex()) {
            var calls = 0
            val thrown = runCatching { cache.cache<String>("fault", i) { calls++; yield(); throw t } }.exceptionOrNull()
            // Coroutine debug stack recovery can rethrow a copy with the original as its cause.
            checkNotNull(thrown)
            check(thrown === t || (thrown::class == t::class && thrown.message == t.message && thrown.cause === t))
            check(calls == 1)
            check(Span.current() === http)
        }
    }
    http.end()
    val all = sink.finishedSpanItems
    val byId = all.associateBy { it.spanId }
    fun path(name: String) = generateSequence(all.single { it.name == name }) { byId[it.parentSpanId] }.map { it.name }.toList()
    check(path("database") == listOf("database", "cache.operation", "cache.operation", "http"))
    check(path("java-decode") == listOf("java-decode", "cache.operation", "http"))
    check(all.count { it.name == "cache.operation" } == 5)
}

private suspend fun inactive(tracer: Tracer, sink: InMemorySpanExporter) = coroutineScope {
    sink.reset()
    val http = tracer.spanBuilder("http").setNoParent().startSpan()
    val descriptor = CacheOperationDescriptor("inactive", CacheStorageKind.String)
    for (mode in listOf(tracer, null)) {
        val binding = OpenTelemetryCacheTelemetry(mode).binding
        var calls = 0
        launch(binding + Context.root().with(http).asContextElement()) {
            currentCoroutineContext().job.cancel()
            val observation = binding.observer
            check(observation.span(descriptor) {
                calls++
                it.event(CacheOutcome.Failed)
                "already-cancelled"
            } == "already-cancelled")
            check(Span.current() === http && http.isRecording)
        }.join()
        check(calls == 1)
    }
    http.end()
    val exported = sink.finishedSpanItems.single()
    check(exported.name == "http" && exported.attributes.isEmpty && exported.events.isEmpty())
    check(exported.status.statusCode == StatusCode.UNSET)
}

private suspend fun broken(tracer: Tracer, sink: InMemorySpanExporter) {
    sink.reset()
    val cache = Kacheable(InMemoryKacheableStore())
    val http = tracer.spanBuilder("http").startSpan()
    val brokenTracer = object : Tracer by tracer {
        override fun spanBuilder(spanName: String) = error("recorder failed")
    }
    val brokenSpan = object : Span by http {
        override fun addEvent(name: String, attributes: io.opentelemetry.api.common.Attributes) = error("recorder failed")
    }
    val registry = SimpleMeterRegistry()
    val metrics = MicrometerCacheTelemetry(registry)
    for ((i, mode) in listOf(brokenTracer, null).withIndex()) {
        val driver = OpenTelemetryCacheTelemetry(mode, decorate = metrics::wrap)
        var calls = 0
        val context = Context.root().with(brokenSpan)
        withContext(context.asContextElement() + driver.binding) {
            check(cache.cache("guarded", i) { calls++; yield(); "loaded" } == "loaded")
            check(calls == 1)
        }
    }
    assertEquals(2.0, registry.operations("guarded", "loaded"))
    check(http.isRecording)
    http.end()
    val exported = sink.finishedSpanItems.single()
    check(exported.name == "http" && exported.attributes.isEmpty && exported.events.isEmpty())
    check(exported.status.statusCode == StatusCode.UNSET)
}

private fun blocking(tracer: Tracer, sink: InMemorySpanExporter) {
    sink.reset()
    val http = tracer.spanBuilder("http").setNoParent().startSpan()
    val registry = SimpleMeterRegistry()
    val cache = BlockingKacheable(BlockingStore())
    val previous = Context.current()
    http.makeCurrent().use {
        OpenTelemetryCacheTelemetry(tracer, decorate = MicrometerCacheTelemetry(registry)::wrap).blocking {
            check(cache.blockingCache("outer", 1) {
                val outer = Span.current()
                check(outer !== http)
                cache.blockingCache("inner", 1) {
                    tracer.spanBuilder("java-block").startSpan().end()
                    "value"
                }
                check(Span.current() === outer)
                "value"
            } == "value")
            check(Span.current() === http)
        }
    }
    http.end()
    check(Context.current() === previous)
    assertEquals(1.0, registry.operations("outer", "loaded"))
    assertEquals(1.0, registry.operations("inner", "loaded"))
    val all = sink.finishedSpanItems
    val byId = all.associateBy { it.spanId }
    val ancestry = generateSequence(all.single { it.name == "java-block" }) { byId[it.parentSpanId] }
    check(ancestry.map { it.name }.toList() == listOf("java-block", "cache.operation", "cache.operation", "http"))
}

private suspend fun checkTrace(body: suspend (Tracer, InMemorySpanExporter) -> Unit) {
    val sink = InMemorySpanExporter.create()
    SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(sink)).build().use { provider ->
        body(provider.get("cache-tests"), sink)
    }
}

val OpenTelemetryCacheTelemetrySpec by testSuite {
    test("blocking children restore Java context") { checkTrace { tracer, sink -> blocking(tracer, sink) } }
    test("warm and cold Java calls use their own operation") {
        // This test switches real dispatchers, so its timeout must also use real time.
        runBlocking { checkTrace(::nested) }
    }
    test("a cancelled caller never writes to a borrowed span") { checkTrace(::inactive) }
    test("recorder failures never replay the loader") { checkTrace(::broken) }
    for (children in listOf(true, false)) for (cancel in listOf(true, false)) {
        test("queued work with children=$children and cancellation=$cancel") {
            checkTrace { tracer, sink -> detached(tracer, sink, children, cancel) }
        }
    }
    for (batch in listOf(false, true)) {
        test("failed background write marks only its worker span, batch=$batch") {
            checkTrace { tracer, sink ->
                val registry = SimpleMeterRegistry()
                val driver = OpenTelemetryCacheTelemetry(tracer, decorate = MicrometerCacheTelemetry(registry)::wrap)
                val entries = object : HashMap<String, String>() {
                    override fun put(key: String, value: String): String? = error("storage unavailable")
                }
                val queue = Queue()
                val worker = CoroutineScope(queue + SupervisorJob())
                val cache = Kacheable(InMemoryKacheableStore(map = entries), backgroundScope = worker)
                val key = cacheKey("publish", returns<String>(), exact(keyPart<Int>("id")))
                val policy = CacheMissPolicy.loadInBackground { "fallback" }
                val request = tracer.spanBuilder("http").startSpan()
                try {
                    withContext(Context.root().with(request).asContextElement() + driver.binding) {
                        if (batch) {
                            val result = cache.cache(key.many(1, 2), missPolicy = policy) { keys, _ ->
                                keys.associateWith { "loaded" }
                            }
                            assertEquals(mapOf(1 to "fallback", 2 to "fallback"), result)
                        } else {
                            assertEquals("fallback", cache.cache(key(1), missPolicy = policy) { "loaded" })
                        }
                    }
                    request.end()
                    queue.drain()
                    assertTrue(worker.isActive && worker.coroutineContext.job.children.none())
                } finally {
                    worker.cancel()
                }
                assertEquals(1.0, registry.operations("publish", "background_fallback"))
                val spans = sink.finishedSpanItems
                val background = spans.single { it.name == "cache.background" }
                assertEquals("Success", background.events.single { it.name == "cache.load" }
                    .attributes[AttributeKey.stringKey("cache.result")])
                assertEquals(StatusCode.ERROR, background.status.statusCode)
                assertTrue(spans.filter { it.name != "cache.background" }.all { it.status.statusCode == StatusCode.UNSET })
            }
        }
    }

    test("event names, durations, labels and safe values follow the cache contract") {
        checkTrace { tracer, sink ->
            val request = tracer.spanBuilder("request").startSpan()
            val operation = CacheOperationDescriptor("songs", CacheStorageKind.HashMap, "reporting")
            withContext(Context.root().with(request).asContextElement()) {
                OpenTelemetryCacheTelemetry().binding.observer.span(operation) { cache ->
                    cache.span(CacheStep.Wait(CacheWaitReason.ConcurrencyLimit, CacheLoadRole.Leader)) {}
                    cache.span(CacheStep.Load(CacheLoadTrigger.Miss, CacheExecution.Foreground)) { "private-request" }
                    cache.event(CacheEvent.PartitionConflict(attempt = 2, willRetry = true))
                    cache.event(CacheEvent.ResilienceFailure(CacheResilienceStage.Cleanup, CacheResilienceResult.Timeout))
                    cache.event(CacheOutcome.Loaded)
                }
            }
            request.end()
            val events = sink.finishedSpanItems.single().events
            assertEquals(
                listOf("cache.wait", "cache.load", "cache.partition.conflict", "cache.resilience.failure", "cache.operation"),
                events.map { it.name },
            )
            for (event in events) {
                assertEquals("songs", event.attributes[AttributeKey.stringKey("cache.name")])
                assertEquals("HashMap", event.attributes[AttributeKey.stringKey("cache.storage")])
                assertEquals("reporting", event.attributes[AttributeKey.stringKey("cache.concurrency_group")])
                assertFalse(event.attributes.toString().contains("private-request"))
            }
            assertEquals("ConcurrencyLimit", events[0].attributes[AttributeKey.stringKey("cache.wait.reason")])
            assertEquals("Leader", events[0].attributes[AttributeKey.stringKey("cache.load.role")])
            assertTrue(requireNotNull(events[0].attributes[AttributeKey.longKey("cache.duration_ns")]) >= 0)
            assertEquals("Miss", events[1].attributes[AttributeKey.stringKey("cache.load.trigger")])
            assertEquals("Success", events[1].attributes[AttributeKey.stringKey("cache.result")])
            assertEquals(2L, events[2].attributes[AttributeKey.longKey("cache.partition.attempt")])
            assertEquals(true, events[2].attributes[AttributeKey.booleanKey("cache.partition.will_retry")])
            assertEquals("Cleanup", events[3].attributes[AttributeKey.stringKey("cache.resilience.stage")])
            assertEquals("Timeout", events[3].attributes[AttributeKey.stringKey("cache.result")])
            assertEquals("Loaded", events[4].attributes[AttributeKey.stringKey("cache.result")])
        }
    }

    test("only bound calls emit events, and summarizing hits never hides metrics") {
        checkTrace { tracer, sink ->
            val key = ContextKey.named<CacheHitSummary>("summary")
            val registry = SimpleMeterRegistry()
            val metrics = MicrometerCacheTelemetry(registry)
            val driver = OpenTelemetryCacheTelemetry(hitSummaryKey = key, decorate = metrics::wrap)
            val cache = Kacheable(InMemoryKacheableStore())
            val request = tracer.spanBuilder("request").startSpan()
            var hits = 0
            val summary = CacheHitSummary { name, storage, duration ->
                check(name == "songs" && storage == "String" && duration >= 0)
                ++hits == 1
            }
            withContext(Context.root().with(request).with(key, summary).asContextElement()) {
                cache.cache("unbound", "private-key") { "private-value" }
                withContext(driver.binding) {
                    repeat(3) { cache.cache("songs", "private-key") { "private-value" } }
                }
            }
            request.end()
            assertEquals(2, hits)
            assertEquals(2.0, registry.operations("songs", "cached_value"))
            assertEquals(1.0, registry.operations("songs", "loaded"))
            assertTrue(registry.find("kacheable.cache.operations").tag("cache", "unbound").counters().isEmpty())
            val events = sink.finishedSpanItems.single().events
            assertEquals(listOf("Loaded", "CachedValue"), events.filter { it.name == "cache.operation" }
                .map { it.attributes[AttributeKey.stringKey("cache.result")] })
            assertTrue(events.all { !it.attributes.toString().contains("private-") })
        }
    }

    test("concurrent requests sharing both adapters keep independent trace parents") {
        checkTrace { tracer, sink ->
            val registry = SimpleMeterRegistry()
            val driver = OpenTelemetryCacheTelemetry(tracer, decorate = MicrometerCacheTelemetry(registry)::wrap)
            val cache = Kacheable(InMemoryKacheableStore())
            val entered = List(2) { CompletableDeferred<Unit>() }
            coroutineScope {
                for (id in entered.indices) launch {
                    val request = tracer.spanBuilder("http-$id").setNoParent().startSpan()
                    try {
                        withContext(Context.root().with(request).asContextElement() + driver.binding) {
                            cache.cache("items", id) {
                                entered[id].complete(Unit)
                                entered[1 - id].await()
                                tracer.spanBuilder("java-$id").startSpan().end()
                                "value"
                            }
                            assertTrue(Span.current() === request)
                        }
                    } finally {
                        request.end()
                    }
                }
            }
            assertEquals(2.0, registry.operations("items", "loaded"))
            val spans = sink.finishedSpanItems
            for (id in entered.indices) {
                val http = spans.single { it.name == "http-$id" }
                val call = spans.single { it.name == "java-$id" }
                val operation = spans.single { it.spanId == call.parentSpanId }
                assertEquals("cache.operation", operation.name)
                assertEquals(http.spanId, operation.parentSpanId)
            }
        }
    }

    test("metrics survive absent and non-recording spans in either tracing mode") {
        checkTrace { tracer, sink ->
            val registry = SimpleMeterRegistry()
            val metrics = MicrometerCacheTelemetry(registry)
            val cache = Kacheable(InMemoryKacheableStore())
            val unsampled = SpanContext.createFromRemoteParent(
                "1".repeat(32), "2".repeat(16), TraceFlags.getDefault(), TraceState.getDefault(),
            )
            val unrecorded = Span.wrap(unsampled)
            for (mode in listOf(null, tracer)) {
                val driver = OpenTelemetryCacheTelemetry(mode, decorate = metrics::wrap)
                withContext(Context.root().asContextElement() + driver.binding) {
                    cache.cache("untraced", 1) { "loaded" }
                }
                withContext(Context.root().with(unrecorded).asContextElement() + driver.binding) {
                    cache.cache<String>("untraced", 1) { error("unexpected miss") }
                }
            }
            assertEquals(1.0, registry.operations("untraced", "loaded"))
            assertEquals(3.0, registry.operations("untraced", "cached_value"))
            assertTrue(sink.finishedSpanItems.isEmpty())
        }
    }
}
