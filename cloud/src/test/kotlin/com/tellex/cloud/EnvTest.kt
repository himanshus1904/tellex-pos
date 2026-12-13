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
