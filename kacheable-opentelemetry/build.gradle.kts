plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.ksp)
    alias(libs.plugins.testballoon)
    `java-library`
    `maven-publish`
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    api(projects.kacheableCore)
    api(libs.opentelemetry.api)
    api(libs.opentelemetry.kotlin)

    testImplementation(projects.kacheableMicrometer)
    testImplementation(libs.testballoon.framework.core)
    testImplementation(libs.kotlin.test)
    testImplementation(libs.opentelemetry.sdk)
    testImplementation(libs.opentelemetry.testing)
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
}

publishing {
    publications {
        create<MavenPublication>("adapter") {
            groupId = rootProject.group.toString()
            artifactId = project.name
            version = rootProject.version.toString()
            from(components["java"])
        }
    }
}
