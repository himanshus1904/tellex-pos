plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    application
}

kotlin { jvmToolchain(17) }

application {
    mainClass.set("com.tellex.cloud.ServerKt")
    applicationName = "tellex-cloud"
}

// The app's pure-Kotlin rules (GST engine, money, licence codec, messaging engine, settlement maths) are compiled
// here unchanged, so the cloud and the restaurant device can never disagree. None of these files import Android.
val shared = listOf("core", "integrations", "recon", "cloudproto").map { "../app/src/main/java/com/tellex/pos/$it" }
sourceSets { main { kotlin { shared.forEach { srcDir(it) } } } }

// One source for the dashboard charts, the AI chat widget and the Inter font: the tablet's web assets are copied into
// the portal at build time, so the owner portal and the PC/TV dashboard can never drift apart.
val webShared = "../app/src/main/assets/web"
tasks.processResources {
    from(webShared) { include("charts.js", "charts.css", "ai-chat.js", "ai-chat.css"); into("portal") }
    from("$webShared/fonts") { include("*.woff2"); into("portal") }
}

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
    environment("TELLEX_ENV", "test")
    // CI sets TELLEX_TEST_REQUIRE_DB=1 so the database tests can never be skipped there
    System.getenv("TELLEX_TEST_REQUIRE_DB")?.let { environment("TELLEX_TEST_REQUIRE_DB", it) }
}
