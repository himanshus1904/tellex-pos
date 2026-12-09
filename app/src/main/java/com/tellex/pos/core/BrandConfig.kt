package com.tellex.pos.core

/**
 * Everything Tellex may want to change without touching app logic.
 * Account Manager numbers are placeholders until Tellex confirms them.
 */
object BrandConfig {
    const val ACCOUNT_MANAGER_WHATSAPP = "919887345575"      // country code + number, digits only
    const val ACCOUNT_MANAGER_CALL = "+919099070474"
    const val ACCOUNT_MANAGER_CALL_DISPLAY = "+91 90990 70474"
    const val ACCOUNT_MANAGER_WHATSAPP_DISPLAY = "+91 98873 45575"

    /** Tellex Cloud address shown by default when turning the cloud on (blank until the domain is decided). */
    const val CLOUD_URL = ""

    const val TRIAL_DAYS = 7
    const val GRACE_DAYS = 3
    const val REMIND_DAYS = 7

    /**
     * Public keys that may sign activation keys, by key number (X.509 SubjectPublicKeyInfo, base64).
     * The private halves live only with Tellex (TellexPOS/keys/, used by tools/license-manager.html).
     * To rotate: create key #2 in the License Manager, add it here, ship an update. Never remove a key
     * while restaurants still use activation keys signed by it.
     */
    val LICENSE_PUBLIC_KEYS: Map<Int, String> = mapOf(
        1 to "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAE9CQgGDpuz2RwL34vltMsTHqdYk2koZpox92hAlnRaZtuNNwGiYctF5xaNNQ4EC9s7oCn2lh7KerbC5wpvF19gA==",
    )
}
