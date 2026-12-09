package com.tellex.pos.sync.server

import androidx.room.withTransaction
import com.tellex.pos.core.Crypto
import com.tellex.pos.core.L
import com.tellex.pos.core.PosError
import com.tellex.pos.core.Validators
import com.tellex.pos.data.SecretBox
import com.tellex.pos.data.db.AppDatabase
import com.tellex.pos.data.db.DeviceKind
import com.tellex.pos.data.db.PairedDevice
import com.tellex.pos.data.db.User
import com.tellex.pos.data.repo.AuthRepository
import com.tellex.pos.data.repo.LoginResult
import com.tellex.pos.domain.ActorElement
import com.tellex.pos.domain.AuditLogger
import com.tellex.pos.domain.Session
import com.tellex.pos.sync.LanCrypto
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Who may talk to this main device, and as whom.
 *  - Pairing: the owner/manager opens "Add device" on the main device, which shows a one-time code (5 min, 3 tries).
 *  - Browsers get a random 256-bit token in an HttpOnly cookie; only its SHA-256 is stored.
 *  - Waiter phones get an AES key through an ECDH exchange (see LanCrypto); it is stored Keystore-encrypted.
 *  - Staff then log in with their own PIN (same lockout as on the main device). Sessions live in memory,
 *    expire after the idle-lock time, and end when the device is revoked or the app restarts.
 */
@Singleton
class DeviceAuth @Inject constructor(
    private val db: AppDatabase,
    private val auth: AuthRepository,
    private val audit: AuditLogger,
    private val session: Session,
) {
    class Pairing(val code: String, val qrSecret: String, val expiresAt: Long, val createdBy: User?) {
        @Volatile var failures = 0
    }
    class StaffSession(val token: String, val userId: Long, val deviceId: Long) { @Volatile var lastActive = System.currentTimeMillis() }

    private val _pairing = MutableStateFlow<Pairing?>(null)
    val pairing: StateFlow<Pairing?> = _pairing.asStateFlow()
    /** Bumped when a device pairs, so the "Add device" dialog can close itself. */
    val paired = MutableStateFlow(0)

    private val sessions = ConcurrentHashMap<String, StaffSession>()
    private val waiterKeys = ConcurrentHashMap<Long, ByteArray>()
    private val ipFailures = ConcurrentHashMap<String, Pair<Int, Long>>()

    companion object {
        const val PAIR_MS = 5 * 60_000L
        const val MAX_CODE_TRIES = 3
        private const val IP_MAX_FAILS = 10
        private const val IP_BLOCK_MS = 10 * 60_000L
        fun hashToken(t: String) = Crypto.hex(Crypto.sha256(t.toByteArray()))
        fun newToken() = Crypto.hex(Crypto.randomBytes(32))
    }

    /** Owner/manager starts pairing on the main device. */
    suspend fun startPairing(): Pairing {
        val user = auth.authorize(com.tellex.pos.core.Perm.MANAGE_MASTERS, null).first
        var code: String
        do { code = (Crypto.randomBytes(4).fold(0L) { a, b -> (a shl 8) or (b.toLong() and 0xFF) } % 1_000_000).toString().padStart(6, '0') }
        while (code.toSet().size < 3) // avoid 000000 / 121212 style codes
        val secret = com.tellex.pos.core.Crockford.encode(Crypto.randomBytes(16))
        return Pairing(code, secret, System.currentTimeMillis() + PAIR_MS, user).also { _pairing.value = it }
    }

    fun cancelPairing() { _pairing.value = null }

    fun checkIp(ip: String) {
        val (n, until) = ipFailures[ip] ?: return
        if (n >= IP_MAX_FAILS && until > System.currentTimeMillis()) throw PosError(L("Too many wrong tries from this device. Wait 10 minutes.", "इस डिवाइस से बहुत गलत कोशिशें। 10 मिनट रुकें।"))
    }

    private fun failIp(ip: String) {
        val (n, _) = ipFailures[ip] ?: (0 to 0L)
        ipFailures[ip] = (n + 1) to System.currentTimeMillis() + IP_BLOCK_MS
    }

    private val noPairing = PosError(L("No pairing code is active. On the main device open More → Devices & screens → Add device.", "कोई पेयरिंग कोड चालू नहीं। मुख्य डिवाइस पर More → डिवाइस और स्क्रीन → डिवाइस जोड़ें खोलें।"))

    /** Returns which secret the caller proved, or throws (and burns a try). */
    private fun usePairing(ip: String, matches: (Pairing) -> String?): Pairing {
        checkIp(ip)
        val p = _pairing.value?.takeIf { it.expiresAt > System.currentTimeMillis() } ?: throw noPairing
        if (matches(p) == null) {
            failIp(ip)
            p.failures++
            if (p.failures >= MAX_CODE_TRIES) _pairing.value = null
            throw PosError(L("Wrong code. Check the code on the main device.", "गलत कोड। मुख्य डिवाइस पर कोड देखें।"))
        }
        _pairing.value = null // one-time
        ipFailures.remove(ip)
        return p
    }

    private fun cleanName(name: String, fallback: String) = Validators.cleanName(name, 30).ifBlank { fallback }

    /** Browser pairing with the 6-digit code (or the QR's secret). Returns the device and its raw token (cookie). */
    suspend fun pairBrowser(code: String, name: String, ip: String): Pair<PairedDevice, String> {
        val c = code.trim()
        val p = usePairing(ip) { if (c.isNotEmpty() && (Crypto.constantTimeEquals(c.toByteArray(), it.code.toByteArray()) || Crypto.constantTimeEquals(c.uppercase().toByteArray(), it.qrSecret.toByteArray()))) c else null }
        val token = newToken()
        val d = PairedDevice(name = cleanName(name, "Computer"), kind = DeviceKind.BROWSER, tokenHash = hashToken(token), createdAt = System.currentTimeMillis(), createdBy = p.createdBy?.id, lastIp = ip)
        val id = db.withTransaction { db.devices().insert(d).also { audit.log(p.createdBy, "DEVICE_PAIR", "device", it, "${d.name} browser $ip") } }
        paired.value++
        return d.copy(id = id) to token
    }

    class WaiterPairResult(val deviceId: Long, val serverPublic: String, val proof: String)

    suspend fun pairWaiter(name: String, clientPublic: String, proofB64: String, ip: String): WaiterPairResult {
        val cleanNm = cleanName(name, "Waiter phone")
        val proof = runCatching { LanCrypto.dec(proofB64) }.getOrDefault(ByteArray(0))
        val p = usePairing(ip) { pr ->
            listOf(pr.qrSecret, pr.code).firstOrNull { s -> Crypto.constantTimeEquals(LanCrypto.clientProof(s, clientPublic, name), proof) }
        }
        val secret = if (Crypto.constantTimeEquals(LanCrypto.clientProof(p.qrSecret, clientPublic, name), proof)) p.qrSecret else p.code
        val kp = LanCrypto.newKeyPair()
        val shared = LanCrypto.ecdh(kp.private, clientPublic)
        val tokenSeed = newToken()
        val id = db.withTransaction {
            val id = db.devices().insert(PairedDevice(name = cleanNm, kind = DeviceKind.WAITER_APP, tokenHash = hashToken(tokenSeed), createdAt = System.currentTimeMillis(), createdBy = p.createdBy?.id, lastIp = ip))
            val key = LanCrypto.sessionKey(shared, secret, id)
            db.devices().setKey(id, SecretBox.seal(LanCrypto.enc(key)))
            waiterKeys[id] = key
            audit.log(p.createdBy, "DEVICE_PAIR", "device", id, "$cleanNm waiter $ip")
            id
        }
        paired.value++
        val pubB = LanCrypto.publicB64(kp)
        return WaiterPairResult(id, pubB, LanCrypto.enc(LanCrypto.serverProof(secret, pubB, clientPublic, id)))
    }

    suspend fun browserDevice(token: String?): PairedDevice? =
        token?.takeIf { it.length == 64 }?.let { db.devices().byTokenHash(hashToken(it)) }

    suspend fun waiterKey(deviceId: Long): Pair<PairedDevice, ByteArray>? {
        val d = db.devices().active(deviceId)?.takeIf { it.kind == DeviceKind.WAITER_APP } ?: return null
        val key = waiterKeys[deviceId] ?: runCatching { LanCrypto.dec(SecretBox.open(d.keyEnc)) }.getOrNull()?.also { waiterKeys[deviceId] = it } ?: return null
        return d to key
    }

    suspend fun seen(d: PairedDevice, ip: String) {
        if (System.currentTimeMillis() - d.lastSeenAt > 60_000 || d.lastIp != ip) db.devices().seen(d.id, System.currentTimeMillis(), ip)
    }

    // ---------- staff sessions ----------

    sealed interface LoginOutcome {
        class Ok(val session: StaffSession, val user: User) : LoginOutcome
        class Wrong(val attemptsLeft: Int) : LoginOutcome
        class Locked(val until: Long) : LoginOutcome
    }

    suspend fun login(device: PairedDevice, userId: Long, pin: String): LoginOutcome =
        when (val r = withContext(ActorElement(null, device.name)) { auth.checkPin(userId, pin) }) {
            is LoginResult.Success -> {
                sessions.values.removeIf { it.deviceId == device.id } // one person per device at a time
                val s = StaffSession(newToken(), r.user.id, device.id)
                sessions[s.token] = s
                LoginOutcome.Ok(s, r.user)
            }
            is LoginResult.WrongPin -> LoginOutcome.Wrong(r.attemptsLeft)
            is LoginResult.Locked -> LoginOutcome.Locked(r.untilMs)
        }

    /** The staff member behind [token] on [device], or null if logged out / idle too long / disabled. */
    suspend fun staff(token: String?, device: PairedDevice): User? {
        val s = token?.let { sessions[it] }?.takeIf { it.deviceId == device.id } ?: return null
        val idleMin = (db.settings().pos()?.idleLockMinutes ?: 10).coerceIn(2, 240)
        if (System.currentTimeMillis() - s.lastActive > idleMin * 60_000L) { sessions.remove(s.token); return null }
        val u = db.users().get(s.userId)?.takeIf { it.active } ?: run { sessions.remove(s.token); return null }
        s.lastActive = System.currentTimeMillis()
        return u
    }

    fun logout(token: String?) { token?.let { sessions.remove(it) } }

    suspend fun revoke(deviceId: Long) {
        val actor = auth.authorize(com.tellex.pos.core.Perm.MANAGE_MASTERS, null).first
        db.withTransaction {
            db.devices().revoke(deviceId)
            audit.log(actor, "DEVICE_REVOKE", "device", deviceId)
        }
        sessions.values.removeIf { it.deviceId == deviceId }
        waiterKeys.remove(deviceId)
    }

    fun activeSessions(): Int = sessions.size
}
