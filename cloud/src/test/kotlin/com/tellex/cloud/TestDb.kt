package com.tellex.cloud

import org.junit.Assume

/**
 * Database tests skip on a laptop without PostgreSQL, but must never skip in CI:
 * with TELLEX_TEST_REQUIRE_DB=1 a missing database fails the build instead of passing it silently.
 */
fun assumeDb(available: Boolean, message: String = "PostgreSQL not available") {
    if (!available && System.getenv("TELLEX_TEST_REQUIRE_DB") == "1") throw AssertionError("$message (TELLEX_TEST_REQUIRE_DB=1)")
    Assume.assumeTrue(message, available)
}
