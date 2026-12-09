package com.tellex.cloud

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LimiterTest {
    @Test fun slidingWindowAndSweep() {
        val l = RateLimiter(3, 1_000)
        assertTrue(l.allow("a", 0)); assertTrue(l.allow("a", 10)); assertTrue(l.allow("a", 20))
        assertFalse("the 4th inside the window is refused", l.allow("a", 500))
        assertTrue("another key has its own count", l.allow("b", 500))
        assertTrue("the first hit left the window", l.allow("a", 1_001))
        l.sweep(10_000)
        assertEquals("idle keys are forgotten", 0, l.size())
        assertTrue(l.allow("a", 10_001))
    }

    @Test fun manyCallersBehindOneAddressAreCountedApart() = testApplication {
        routing { get("/k") { call.respondText(call.limitKey(trustProxy = false)) } }
        val a = client.get("/k") { header("Authorization", "Device token-of-counter-a") }.bodyAsText()
        val b = client.get("/k") { header("Authorization", "Device token-of-counter-b") }.bodyAsText()
        val c = client.get("/k") { header("Cookie", "tlx_portal=session-c") }.bodyAsText()
        val anon = client.get("/k").bodyAsText()
        assertNotEquals(a, b); assertNotEquals(a, c)
        assertTrue(a.startsWith("c:")); assertTrue(anon.startsWith("ip:"))
        assertFalse("tokens are never kept as keys", a.contains("token-of-counter-a"))
        assertEquals(a, client.get("/k") { header("Authorization", "Device token-of-counter-a") }.bodyAsText())
    }
}
