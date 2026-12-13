package com.tellex.cloud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.sql.DriverManager
import java.util.Base64

/** Settings a hosted server gets from its environment: the database address, the database user's rights, the secret key. */
class DeployConfigTest {
    private val base = mapOf("TELLEX_ENV" to "test")

    private fun failure(block: () -> Unit): String = try { block(); fail("should have been refused"); "" } catch (e: IllegalStateException) { e.message.orEmpty() } catch (e: IllegalArgumentException) { e.message.orEmpty() }

    @Test fun aManagedHostsPostgresAddressIsRead() {
        val c = CloudConfig.fromEnv(base + ("TELLEX_DB_URL" to "postgresql://tellex_app:s3cret@dpg-abc123-a:5432/tellex"))
        assertEquals("jdbc:postgresql://dpg-abc123-a:5432/tellex", c.dbUrl)
        assertEquals("tellex_app", c.dbUser)
        assertEquals("s3cret", c.dbPassword)
        // "postgres://", no port (5432), and a query that must survive
        val d = CloudConfig.fromEnv(base + ("TELLEX_DB_URL" to "postgres://u:p@db.example.com/app?sslmode=require"))
        assertEquals("jdbc:postgresql://db.example.com:5432/app?sslmode=require", d.dbUrl)
        // IPv6 host
        assertEquals("jdbc:postgresql://[::1]:6543/app", CloudConfig.fromEnv(base + ("TELLEX_DB_URL" to "postgres://u:p@[::1]:6543/app")).dbUrl)
    }

    @Test fun aPasswordWithSpecialCharactersSurvives() {
        // @ / : % + and a space, as a host would percent-encode them
        val pw = "p@ss/w:rd%+ x"
        val enc = java.net.URLEncoder.encode(pw, "UTF-8").replace("+", "%20").replace("%2B", "%2B")
        val c = CloudConfig.fromEnv(base + ("TELLEX_DB_URL" to "postgres://us%40er:$enc@h.example:5432/db"))
        assertEquals("us@er", c.dbUser)
        assertEquals(pw, c.dbPassword)
        assertEquals("jdbc:postgresql://h.example:5432/db", c.dbUrl)
    }

    @Test fun theJdbcFormStillWorksAndExplicitCredentialsWin() {
        val c = CloudConfig.fromEnv(base + mapOf("TELLEX_DB_URL" to "jdbc:postgresql://localhost:55432/x", "TELLEX_DB_USER" to "tellex", "TELLEX_DB_PASSWORD" to "tellex"))
        assertEquals("jdbc:postgresql://localhost:55432/x", c.dbUrl); assertEquals("tellex", c.dbUser); assertEquals("tellex", c.dbPassword)
        // variables override what the address carries
        val d = CloudConfig.fromEnv(base + mapOf("TELLEX_DB_URL" to "postgres://a:b@h:5432/db", "TELLEX_DB_USER" to "other", "TELLEX_DB_PASSWORD" to "pw2"))
        assertEquals("other", d.dbUser); assertEquals("pw2", d.dbPassword)
        // the JDBC form still needs a user
        assertTrue(failure { CloudConfig.fromEnv(base + ("TELLEX_DB_URL" to "jdbc:postgresql://localhost/x")) }.contains("TELLEX_DB_USER"))
    }

    @Test fun aBadAddressIsRefusedWithoutRepeatingThePassword() {
        for (bad in listOf("mysql://u:TopSecret99@h/db", "postgres://u:TopSecret99@/db", "postgres://u:TopSecret99@h:5432", "postgres://u:TopSecret99@h:5432/a/b", "postgres://u:Top Secret99@h/db", "localhost:5432/db")) {
            val msg = failure { CloudConfig.fromEnv(base + ("TELLEX_DB_URL" to bad)) }
            assertTrue("$bad -> $msg", msg.contains("TELLEX_DB_URL must look like"))
            assertFalse("the password must not appear in: $msg", msg.contains("TopSecret99"))
        }
    }

    @Test fun aDatabaseUserThatSkipsRowSecurityIsNamedAsTheProblem() {
        assertNull(RoleCheck.problem("tellex_app", superuser = false, bypassRls = false))
        assertTrue(RoleCheck.problem("postgres", superuser = true, bypassRls = true)!!.contains("superuser"))
        assertTrue(RoleCheck.problem("svc", superuser = false, bypassRls = true)!!.contains("BYPASSRLS"))
    }

    @Test fun theSecretKeyIsReadInEitherBase64Alphabet() {
        // the first six bytes encode to "++++" and "////" in the standard alphabet, "----" and "____" in the URL-safe one
        val raw = ByteArray(32) { (it * 7 + 250).toByte() }.also { b -> byteArrayOf(0xfb.toByte(), 0xef.toByte(), 0xbe.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte()).copyInto(b) }
        val std = Base64.getEncoder().encodeToString(raw)
        val url = Base64.getUrlEncoder().withoutPadding().encodeToString(raw)
        assertTrue("the sample must use the characters that differ", '+' in std && '/' in std && '-' in url && '_' in url)
        assertTrue(raw.contentEquals(decodeSecretKey(std)))
        assertTrue(raw.contentEquals(decodeSecretKey(url)))
        assertTrue(raw.contentEquals(decodeSecretKey("  $std\n")))
        assertTrue(failure { decodeSecretKey(Base64.getEncoder().encodeToString(ByteArray(16))) }.contains("32 bytes"))
        assertTrue(failure { decodeSecretKey("not base64 !!!") }.contains("base64"))
    }

    @Test fun theTestDatabaseUserKeepsRowSecurityOn() {
        assumeTrue("needs the test database", PosTest.also { }.let { runCatching { DriverManager.getConnection(PosTest.url, PosTest.user, PosTest.pass).use { true } }.getOrDefault(false) })
        val db = Db(CloudConfig(PosTest.url, PosTest.user, PosTest.pass, env = "staging", pepper = PosTest.PEPPER))
        try {
            db.requireRowSecurity(strict = true)                       // the tests' own role is an ordinary one: no exception
            assertNotNull(db)
        } finally { db.ds.close() }
    }
}
