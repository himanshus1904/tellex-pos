package com.tellex.pos.device

import android.content.Context
import android.net.Uri
import com.tellex.pos.BuildConfig
import com.tellex.pos.cloudproto.DeviceKinds
import com.tellex.pos.cloudproto.DeviceRegisterRes
import com.tellex.pos.cloudproto.ThemeTokens
import com.tellex.pos.core.L
import com.tellex.pos.core.PosError
import com.tellex.pos.data.SecretBox
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/** This device's registration with DineX: which outlet it belongs to, what it is for, and its secret token. */
data class Registration(
    val server: String, val token: String, val deviceId: String, val kind: String, val label: String,
    val outletId: String, val outletName: String, val businessName: String,
) {
    val isCounter get() = kind == DeviceKinds.COUNTER
    val isWaiter get() = kind == DeviceKinds.WAITER
}

/** A scanned or typed registration: the server to talk to and the one-time code from the website. */
data class RegisterCode(val server: String, val code: String)

/**
 * Keeps the registration. The token is sealed with a hardware-backed key (SecretBox), so a copy of the app's files is
 * of no use on another phone. Removing the device in the website makes the next call fail and the app asks to
 * register again.
 */
@Singleton
class DeviceStore @Inject constructor(@ApplicationContext ctx: Context) {
    private val prefs = ctx.getSharedPreferences("dinex_device", Context.MODE_PRIVATE)
    private val _reg = MutableStateFlow(load())
    val registration: StateFlow<Registration?> = _reg.asStateFlow()
    val current: Registration? get() = _reg.value

    private val _entitlement = MutableStateFlow<com.tellex.pos.cloudproto.Entitlement?>(null)
    /** The outlet's plan and add-ons as the cloud last said (memory only; refreshed on every hello). */
    val entitlement: StateFlow<com.tellex.pos.cloudproto.Entitlement?> = _entitlement.asStateFlow()
    fun setEntitlement(e: com.tellex.pos.cloudproto.Entitlement) { _entitlement.value = e }
    fun hasAddon(a: String) = _entitlement.value?.addons?.contains(a) == true

    private val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
    private val _theme = MutableStateFlow(loadTheme())
    /**
     * The restaurant's colour as the cloud last said (null = the DineX default). Kept on the device so a counter or
     * waiter that starts without internet still shows its own colour; refreshed on hello, on the "theme" live ping and
     * with the counter pack.
     */
    val theme: StateFlow<ThemeTokens?> = _theme.asStateFlow()
    fun setTheme(t: ThemeTokens?) {
        val cur = _theme.value
        if (cur == null && t == null) return
        if (cur != null && t != null && json.encodeToString(ThemeTokens.serializer(), cur) == json.encodeToString(ThemeTokens.serializer(), t)) return
        prefs.edit().apply { if (t == null) remove("theme") else putString("theme", json.encodeToString(ThemeTokens.serializer(), t)) }.apply()
        _theme.value = t
    }
    private fun loadTheme(): ThemeTokens? = runCatching { json.decodeFromString(ThemeTokens.serializer(), prefs.getString("theme", null) ?: return null) }.getOrNull()

    private fun load(): Registration? = runCatching {
        val token = SecretBox.open(prefs.getString("token", null) ?: return null)
        if (token.isEmpty()) return null
        Registration(prefs.getString("server", null) ?: return null, token, prefs.getString("deviceId", "")!!, prefs.getString("kind", "")!!,
            prefs.getString("label", "")!!, prefs.getString("outletId", "")!!, prefs.getString("outletName", "")!!, prefs.getString("businessName", "")!!)
    }.getOrNull()

    fun save(server: String, r: DeviceRegisterRes) {
        val reg = Registration(normalizeServer(server), r.token, r.deviceId, r.kind, r.label, r.outletId, r.outletName, r.businessName)
        prefs.edit()
            .putString("server", reg.server).putString("token", SecretBox.seal(reg.token)).putString("deviceId", reg.deviceId)
            .putString("kind", reg.kind).putString("label", reg.label).putString("outletId", reg.outletId)
            .putString("outletName", reg.outletName).putString("businessName", reg.businessName)
            .remove("theme") // another business may own this device now; hello brings the right colour
            .commit()
        _theme.value = null
        _reg.value = reg
    }

    /** The server told us its new address (DineX moved domains). Only https addresses are accepted. */
    fun moveServer(server: String) {
        val cur = _reg.value ?: return
        val s = runCatching { normalizeServer(server) }.getOrNull() ?: return
        if (s == cur.server) return
        prefs.edit().putString("server", s).apply()
        _reg.value = cur.copy(server = s)
    }

    fun updateNames(outletName: String, businessName: String, label: String) {
        val cur = _reg.value ?: return
        if (cur.outletName == outletName && cur.businessName == businessName && cur.label == label) return
        prefs.edit().putString("outletName", outletName).putString("businessName", businessName).putString("label", label).apply()
        _reg.value = cur.copy(outletName = outletName, businessName = businessName, label = label)
    }

    fun clear() {
        prefs.edit().clear().commit()
        _theme.value = null
        _reg.value = null
    }

    companion object {
        private val badLink = L("This is not a DineX device code. Make a new one in the website: Devices → Add device.",
            "यह डाइनएक्स डिवाइस कोड नहीं है। वेबसाइट में नया बनाएँ: डिवाइस → डिवाइस जोड़ें।")

        /** The QR shows dinex://register?server=https://api…&code=ABCD2345; a code made before the rename starts with tellexpos:// and still works. */
        fun parseQr(text: String): RegisterCode {
            val u = runCatching { Uri.parse(text.trim()) }.getOrNull() ?: throw PosError(badLink)
            if ((u.scheme != "dinex" && u.scheme != "tellexpos") || u.host != "register") throw PosError(badLink)
            val server = u.getQueryParameter("server").orEmpty()
            val code = u.getQueryParameter("code").orEmpty()
            if (server.isBlank() || code.isBlank()) throw PosError(badLink)
            return RegisterCode(normalizeServer(server), cleanCode(code))
        }

        fun cleanCode(raw: String): String = raw.uppercase().filter { it.isLetterOrDigit() }

        /**
         * https only. Test builds may also use http on a local network address (a developer's laptop or emulator), so
         * nothing secret ever travels in the clear in the shipped app.
         */
        fun normalizeServer(raw: String): String {
            val t = raw.trim().trimEnd('/')
            val u = runCatching { Uri.parse(if ("://" in t) t else "https://$t") }.getOrNull()
            val host = u?.host.orEmpty().lowercase()
            val bad = PosError(L("Enter the server address shown in the website (it starts with https://).", "वेबसाइट में दिखा सर्वर पता डालें (https:// से शुरू)।"))
            if (u == null || host.isEmpty() || !u.path.isNullOrEmpty() && u.path != "/") throw bad
            val local = host == "localhost" || host == "10.0.2.2" || host.startsWith("192.168.") || host.startsWith("10.") || host.endsWith(".local")
            when (u.scheme) {
                "https" -> {}
                "http" -> if (!(BuildConfig.DEBUG && local)) throw bad
                else -> throw bad
            }
            return "${u.scheme}://${u.encodedAuthority}"
        }
    }
}
