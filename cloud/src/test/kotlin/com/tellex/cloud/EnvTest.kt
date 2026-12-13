package com.tellex.cloud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Settings made before the DineX rename (TELLEX_*) keep working next to the new names (DINEX_*). */
class EnvTest {
    @Test fun anOldNameAnswersToTheNewOne() {
        assertEquals("staging", Env.normalize(mapOf("TELLEX_ENV" to "staging"))["DINEX_ENV"])
    }

    @Test fun aNewNameWinsOverTheOldOne() {
        val e = Env.normalize(mapOf("TELLEX_ENV" to "staging", "DINEX_ENV" to "prod"))
        assertEquals("prod", e["DINEX_ENV"])
    }

    @Test fun anEmptyNewNameDoesNotHideTheOldValue() {
        // a host that creates every setting, empty, must not blank the real pepper that is still stored under the old name
        assertEquals("secret", Env.normalize(mapOf("TELLEX_PEPPER" to "secret", "DINEX_PEPPER" to ""))["DINEX_PEPPER"])
    }

    @Test fun otherNamesAreLeftAlone() {
        val e = Env.normalize(mapOf("PORT" to "8080", "TELLEX_ENV" to "test"))
        assertEquals("8080", e["PORT"]); assertNull(e["DINEX_PORT"])
    }

    @Test fun theServerConfigReadsEitherSpelling() {
        val db = mapOf("DINEX_DB_URL" to "jdbc:postgresql://db/x", "DINEX_DB_USER" to "u")
        assertEquals("test", CloudConfig.fromEnv(db + mapOf("TELLEX_ENV" to "test")).env)      // old name only
        assertEquals("test", CloudConfig.fromEnv(db + mapOf("DINEX_ENV" to "test")).env)       // new name only
        assertEquals("test", CloudConfig.fromEnv(db + mapOf("TELLEX_ENV" to "staging", "DINEX_ENV" to "test")).env)
    }
}

/** Which browser pages count as our own website for the same-origin guard. */
class WebsiteOriginTest {
    private val cfg = CloudConfig.fromEnv(mapOf(
        "DINEX_DB_URL" to "jdbc:postgresql://db/x", "DINEX_DB_USER" to "u", "DINEX_PEPPER" to "p".repeat(40), "DINEX_WEB_URL" to "https://tellex-pos.vercel.app",
        "DINEX_WEB_ORIGINS" to "https://app.example.in"))

    @Test fun theConfiguredAddressesAreOurs() {
        org.junit.Assert.assertTrue(cfg.isOurWebsite("https://tellex-pos.vercel.app"))
        org.junit.Assert.assertTrue(cfg.isOurWebsite("https://tellex-pos.vercel.app/"))
        org.junit.Assert.assertTrue(cfg.isOurWebsite("https://app.example.in"))
    }

    @Test fun otherAddressesOfTheSameVercelProjectAreOurs() {
        org.junit.Assert.assertTrue(cfg.isOurWebsite("https://tellex-pos-git-main-someone.vercel.app"))
        org.junit.Assert.assertTrue(cfg.isOurWebsite("https://tellex-pos-9x8y7z-someone.vercel.app"))
    }

    @Test fun otherSitesAreNot() {
        org.junit.Assert.assertFalse(cfg.isOurWebsite("https://evil.example"))
        org.junit.Assert.assertFalse(cfg.isOurWebsite("https://tellex-posx.vercel.app"))          // no dash: a different project
        org.junit.Assert.assertFalse(cfg.isOurWebsite("https://tellex-pos-x.vercel.app.evil.example"))
        org.junit.Assert.assertFalse(cfg.isOurWebsite("http://tellex-pos-x.vercel.app"))           // not https
        org.junit.Assert.assertFalse(CloudConfig.fromEnv(mapOf("DINEX_DB_URL" to "jdbc:postgresql://db/x", "DINEX_DB_USER" to "u", "DINEX_PEPPER" to "p".repeat(40))).isOurWebsite("https://tellex-pos-x.vercel.app"))
    }

    @Test fun theSameHostCallIsOurs() {
        org.junit.Assert.assertTrue(cfg.isOurWebsite("http://localhost:8080", "localhost:8080"))
        org.junit.Assert.assertFalse(cfg.isOurWebsite("http://localhost:9999", "localhost:8080"))
    }

    @Test fun theBlockedMessageNamesTheRightAddress() {
        org.junit.Assert.assertTrue(cfg.blockedMessage.contains("https://tellex-pos.vercel.app"))
    }
}
