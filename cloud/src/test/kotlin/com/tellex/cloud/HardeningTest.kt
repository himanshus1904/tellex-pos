package com.tellex.cloud

import com.tellex.pos.integrations.HttpMethod
import com.tellex.pos.integrations.HttpRequest
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.util.UUID
import kotlin.concurrent.thread

/** Phase 7 security fixes that need no database. */
class HardeningTest {
    private fun refused(t: SafeHttpTransport, url: String): String = runBlocking {
        try { t.execute(HttpRequest(HttpMethod.GET, url, emptyList(), null, null)); fail("$url should be refused"); "" } catch (e: OutboundError) { e.message.orEmpty() }
    }

    @Test fun outsideCallsReachOnlyThePublicInternet() {
        for (a in listOf("127.0.0.1", "10.1.2.3", "172.16.0.9", "192.168.1.60", "169.254.169.254", "100.64.0.1", "0.0.0.0", "::1", "fd00::1", "fe80::1",
                "::ffff:127.0.0.1", "64:ff9b::a9fe:a9fe", "2002:c0a8:0101::1", "224.0.0.1"))
            assertFalse(a, SafeHttpTransport.isPublic(InetAddress.getByName(a)))
        for (a in listOf("8.8.8.8", "142.250.183.14", "2404:6800:4009:80b::200e"))
            assertTrue(a, SafeHttpTransport.isPublic(InetAddress.getByName(a)))
        val t = SafeHttpTransport(allowPrivate = false)
        assertTrue(refused(t, "https://127.0.0.1/send").contains("public internet"))
        assertTrue(refused(t, "https://localhost:5432/").contains("public internet"))
        assertTrue(refused(t, "https://[::ffff:169.254.169.254]/latest/meta-data").contains("public internet"))
        assertTrue(refused(t, "http://sms.example.in/send").contains("https"))
    }

    @Test fun aServerThatNeverAnswersIsCutOffOnTime() {
        ServerSocket(0).use { s ->
            val held = ArrayList<java.net.Socket>()
            thread(isDaemon = true) { runCatching { while (true) held += s.accept() } }   // accepts, then says nothing
            val t = SafeHttpTransport(totalMs = 800, allowPrivate = true)
            val start = System.currentTimeMillis()
            val msg = refused(t, "https://127.0.0.1:${s.localPort}/slow")
            val took = System.currentTimeMillis() - start
            assertTrue("$msg after $took ms", took < 3_000 && (msg.contains("No answer") || msg.contains("Timed out")))
            held.forEach { runCatching { it.close() } }
        }
    }

    @Test fun aSealedKeyOpensOnlyForItsOwnOutlet() {
        val box = SecretBoxServer(CloudConfig("jdbc:postgresql://x/y", "u", "p", env = "test", pepper = "test-pepper-test-pepper-test-pepper-00"))
        val a = "agg:" + UUID.randomUUID(); val b = "agg:" + UUID.randomUUID()
        val sealed = box.seal("integrator-secret", a)
        assertEquals("integrator-secret", box.open(sealed, a))
        assertTrue("copied to another outlet it does not open", runCatching { box.open(sealed, b) }.isFailure)
    }

    @Test fun testModeNeverRunsOnAPublicAddress() {
        val base = mapOf("TELLEX_DB_URL" to "jdbc:postgresql://db/tellex", "TELLEX_DB_USER" to "tellex")
        assertTrue(runCatching { CloudConfig.fromEnv(base + mapOf("TELLEX_ENV" to "test", "TELLEX_PUBLIC_URL" to "https://api.example.in")) }.isFailure)
        assertTrue(runCatching { CloudConfig.fromEnv(base + mapOf("TELLEX_ENV" to "dev", "TELLEX_PUBLIC_URL" to "https://localhost.evil.in")) }.isFailure)
        assertEquals("test", CloudConfig.fromEnv(base + mapOf("TELLEX_ENV" to "test", "TELLEX_PUBLIC_URL" to "http://localhost:8080")).env)
        // phone lists are read in any format people type
        val listed = CloudConfig.fromEnv(base + mapOf("TELLEX_ENV" to "test", "TELLEX_ADMIN_PHONES" to "+91 98765 43210, 09123456789", "TELLEX_TEST_PHONES" to "919876500000"))
        assertEquals(setOf("9876543210", "9123456789"), listed.adminPhones); assertEquals(setOf("9876500000"), listed.testPhones)
        // a test server on the internet is "staging": allowed, but with real keys, and its test tools are on
        val pepper = mapOf("TELLEX_PEPPER" to "p".repeat(40), "TELLEX_PUBLIC_URL" to "https://tellex-api.example.app")
        assertTrue(runCatching { CloudConfig.fromEnv(base + mapOf("TELLEX_ENV" to "staging", "TELLEX_PUBLIC_URL" to "https://tellex-api.example.app")) }.isFailure)
        val staging = CloudConfig.fromEnv(base + pepper + mapOf("TELLEX_ENV" to "staging"))
        assertTrue(staging.staging && staging.testServer && !staging.dev)
        assertFalse(CloudConfig.fromEnv(base + pepper).testServer)
        assertTrue("a typo is not quietly production or test", runCatching { CloudConfig.fromEnv(base + pepper + mapOf("TELLEX_ENV" to "stage")) }.isFailure)
    }

    @Test fun aDeviceKeepsOnlyItsNewestLiveSockets() {
        val hub = LiveHub(); val outlet = UUID.randomUUID(); val device = UUID.randomUUID()
        val sockets = (1..5).map { LiveHub.Session(outlet, device, null).also { s -> hub.add(s); Thread.sleep(2) } }
        assertEquals(LiveHub.PER_DEVICE, hub.connected(outlet))
        assertTrue("the oldest were closed", sockets.take(2).all { it.closed } && sockets.drop(2).none { it.closed })
        hub.onNotify("revoke|$device")
        assertEquals("revoked on every server through the database", 0, hub.connected(outlet))
    }

    @Test fun theClientAddressIsTheOneOurProxySaw() = testApplication {
        routing { get("/ip") { call.respondText(call.ip(trustProxy = true)) } }
        assertEquals("the left entry was written by the client", "5.6.7.8",
            client.get("/ip") { header("X-Forwarded-For", "6.6.6.6, 5.6.7.8") }.bodyAsText())
        assertEquals("5.6.7.8", client.get("/ip") { header("X-Forwarded-For", "5.6.7.8") }.bodyAsText())
    }
}
