plugins {
    id("org.jetbrains.kotlin.jvm")
    application
}

kotlin { jvmToolchain(17) }

val kacheableVersion: String by project
dependencies {
    implementation("com.github.dave08.kacheable:kacheable-micrometer:$kacheableVersion")
    implementation("com.github.dave08.kacheable:kacheable-opentelemetry:$kacheableVersion")
}

application { mainClass.set("TelemetrySmokeKt") }
