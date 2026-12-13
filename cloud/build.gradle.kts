plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    application
}

kotlin { jvmToolchain(17) }

application {
    mainClass.set("com.tellex.cloud.ServerKt")
    applicationName = "dinex-cloud"
}

// The app's pure-Kotlin rules (GST engine, money, licence codec, messaging engine, settlement maths) are compiled
// here unchanged, so the cloud and the restaurant device can never disagree. None of these files import Android.
val shared = listOf("core", "integrations", "recon", "cloudproto").map { "../app/src/main/java/com/tellex/pos/$it" }
sourceSets { main { kotlin { shared.forEach { srcDir(it) } } } }

dependencies {
    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.cio)
    implementation(libs.ktor.server.websockets)
    implementation(libs.serialization.json)
    implementation(libs.coroutines.core)
    implementation(libs.postgres)
    implementation(libs.hikari)
    implementation(libs.logback)
    implementation(libs.zxing.core)
    testImplementation(libs.junit)
    testImplementation(libs.ktor.server.test.host)
    testImplementation(libs.coroutines.test)
}

tasks.test {
    // integration tests need a PostgreSQL; see cloud/README.md
    environment("DINEX_ENV", "test")
    // CI sets DINEX_TEST_REQUIRE_DB=1 (the older TELLEX_TEST_REQUIRE_DB=1 works too) so the database tests can never be skipped there
    (System.getenv("DINEX_TEST_REQUIRE_DB") ?: System.getenv("TELLEX_TEST_REQUIRE_DB"))?.let { environment("DINEX_TEST_REQUIRE_DB", it) }
}
