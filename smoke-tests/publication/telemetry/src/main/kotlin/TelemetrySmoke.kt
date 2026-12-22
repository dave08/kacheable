import com.github.dave08.kacheable.*
import com.github.dave08.kacheable.micrometer.MicrometerCacheTelemetry
import com.github.dave08.kacheable.opentelemetry.OpenTelemetryCacheTelemetry
import com.github.dave08.kacheable.store.InMemoryKacheableStore
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.opentelemetry.context.Context
import io.opentelemetry.extension.kotlin.asContextElement
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

fun main() = runBlocking {
    val cache = Kacheable(InMemoryKacheableStore())
    val key = cacheKey("smoke", returns<Int>(), exact(keyPart<Int>("id")))
    val registry = SimpleMeterRegistry()
    try {
        val metrics = MicrometerCacheTelemetry(registry)
        val telemetry = OpenTelemetryCacheTelemetry(decorate = metrics::wrap)
        withContext(Context.current().asContextElement() + telemetry.binding) {
            check(cache(key(1)) { 42 } == 42)
            check(cache(key(1)) { error("Unexpected cache miss") } == 42)
        }
        for (result in listOf("loaded", "cached_value")) {
            check(registry.get("kacheable.cache.operations").tag("result", result).counter().count() == 1.0)
        }
    } finally {
        registry.close()
    }
    println("Published telemetry smoke checks passed.")
}
