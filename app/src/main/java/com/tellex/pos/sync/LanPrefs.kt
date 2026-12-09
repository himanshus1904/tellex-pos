package com.tellex.pos.sync

import android.content.Context
import com.tellex.pos.core.Crypto
import com.tellex.pos.data.SecretBox
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

enum class DeviceMode { UNSET, MAIN, WAITER }

/** Per-device network settings. The waiter's AES key is kept Keystore-encrypted (SecretBox). */
@Singleton
class LanPrefs @Inject constructor(@ApplicationContext ctx: Context) {
    private val p = ctx.getSharedPreferences("lan", Context.MODE_PRIVATE)

    private val _mode = MutableStateFlow(readMode())
    val mode: StateFlow<DeviceMode> = _mode.asStateFlow()
    private fun readMode() = runCatching { DeviceMode.valueOf(p.getString("mode", "")!!) }.getOrDefault(DeviceMode.UNSET)
    fun setMode(m: DeviceMode) { p.edit().putString("mode", m.name).apply(); _mode.value = m }

    /** Main device: share with other devices (start the server automatically). */
    var serverEnabled: Boolean
        get() = p.getBoolean("server", false)
        set(v) { p.edit().putBoolean("server", v).apply() }

    /** Random id of this main device, advertised on the network so waiter phones find it again after an IP change. */
    val boxId: String
        get() = p.getString("box", null) ?: Crypto.hex(Crypto.randomBytes(8)).also { p.edit().putString("box", it).apply() }

    // ----- waiter phone side -----
    class WaiterLink(val host: String, val port: Int, val deviceId: Long, val key: ByteArray, val boxId: String, val restaurant: String)

    fun waiterLink(): WaiterLink? {
        val enc = p.getString("w_key", null) ?: return null
        val key = runCatching { LanCrypto.dec(SecretBox.open(enc)) }.getOrNull() ?: return null
        return WaiterLink(p.getString("w_host", "")!!, p.getInt("w_port", 8686), p.getLong("w_dev", 0), key, p.getString("w_box", "")!!, p.getString("w_rest", "")!!)
    }

    fun saveWaiterLink(l: WaiterLink) {
        p.edit().putString("w_host", l.host).putInt("w_port", l.port).putLong("w_dev", l.deviceId).putString("w_key", SecretBox.seal(LanCrypto.enc(l.key)))
            .putString("w_box", l.boxId).putString("w_rest", l.restaurant).apply()
    }

    fun updateHost(host: String) { p.edit().putString("w_host", host).apply() }
    fun clearWaiterLink() { p.edit().remove("w_key").remove("w_dev").remove("w_host").remove("w_box").remove("w_rest").remove("w_ctr").apply() }

    /** Strictly increasing request counter (replay protection); survives restarts and never goes backwards. */
    @Synchronized fun nextCounter(): Long {
        val n = maxOf(p.getLong("w_ctr", 0) + 1, System.currentTimeMillis())
        p.edit().putLong("w_ctr", n).commit()
        return n
    }
}
