package com.tellex.pos.data.repo

import android.annotation.SuppressLint
import android.content.Context
import android.provider.Settings
import androidx.room.withTransaction
import com.tellex.pos.BuildConfig
import com.tellex.pos.core.BrandConfig
import com.tellex.pos.core.KeyCheck
import com.tellex.pos.core.KeyProblem
import com.tellex.pos.core.L
import com.tellex.pos.core.LicenseCodec
import com.tellex.pos.core.LicenseFacts
import com.tellex.pos.core.LicenseKey
import com.tellex.pos.core.LicensePolicy
import com.tellex.pos.core.LicenseStatus
import com.tellex.pos.core.PosError
import com.tellex.pos.core.TimeUtil
import com.tellex.pos.data.db.AppDatabase
import com.tellex.pos.data.db.LicenseState
import com.tellex.pos.domain.AuditLogger
import com.tellex.pos.core.Perm
import com.tellex.pos.domain.Session
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import java.security.PublicKey
import java.time.LocalDate
import java.time.ZoneId
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Trial, activation and the clock guard. Keys are verified offline against the public keys in
 * [BrandConfig]; the stored key is re-verified for THIS device every time it is read, so a database
 * copied from another device (or edited) never unlocks anything.
 */
@Singleton
class LicenseRepository @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val db: AppDatabase,
    private val auth: AuthRepository,
    private val audit: AuditLogger,
    private val session: Session,
) {
    val deviceHash: ByteArray by lazy { LicenseCodec.deviceHash(androidId()) }
    val deviceCode: String by lazy { LicenseCodec.deviceCode(deviceHash) }
    private val publicKeys: Map<Int, PublicKey> by lazy { BrandConfig.LICENSE_PUBLIC_KEYS.mapValues { LicenseCodec.publicKey(it.value) } }
    private val verified = HashMap<String, LicenseKey?>()

    @SuppressLint("HardwareIds")
    private fun androidId(): String = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ANDROID_ID) ?: "unknown"

    private fun keyOf(s: LicenseState): LicenseKey? {
        val text = s.keyText ?: return null
        return synchronized(verified) {
            verified.getOrPut(text) { (LicenseCodec.check(text, publicKeys, deviceHash) as? KeyCheck.Valid)?.key }
        }
    }

    fun statusOf(s: LicenseState, rawNow: Long = System.currentTimeMillis()): LicenseStatus =
        LicensePolicy.status(LicenseFacts(s.trialStartedAt, keyOf(s), s.lastSeenAt, s.clockOffsetMs), rawNow, ZoneId.systemDefault())

    private val ticker = flow { while (true) { emit(Unit); delay(30_000) } }

    /** Live status for banners and screens (re-evaluated every 30 s so day changes show up). */
    val status: Flow<LicenseStatus> = combine(db.license().flow(), ticker) { s, _ -> statusOf(s ?: fresh()) }

    private fun fresh(now: Long = System.currentTimeMillis()) = LicenseState(trialStartedAt = now, lastSeenAt = now)

    /** Creates the row on first use: the trial starts when the restaurant is set up (or on upgrade from v1.0). */
    suspend fun ensure(): LicenseState {
        db.license().get()?.let { return it }
        db.license().insertIfMissing(fresh())
        return db.license().get()!!
    }

    /** Current status; also moves the "highest time seen" forward. */
    suspend fun current(): LicenseStatus {
        val s = ensure()
        val st = statusOf(s)
        if (!st.clockBack && st.effectiveNow > s.lastSeenAt) db.license().bumpSeen(st.effectiveNow)
        return st
    }

    suspend fun tick() { runCatching { current() } }

    /** [fromCloud]: the key came from Tellex's cloud for this outlet; applied without a logged-in person (audited as system). */
    suspend fun activate(text: String, fromCloud: Boolean = false): LicenseKey {
        val actor = if (fromCloud) null else session.requireUser()
        val check = LicenseCodec.check(text, publicKeys, deviceHash)
        val valid = when (check) {
            is KeyCheck.Valid -> check
            is KeyCheck.Invalid -> throw PosError(problemText(check.problem))
        }
        val k = valid.key
        val today = TimeUtil.today().toEpochDay()
        if (k.issuedEpochDay > today + 1)
            throw PosError(L("The date on this device is behind. Turn on 'Automatic date & time' in phone settings and try again.", "इस डिवाइस की तारीख पीछे है। फ़ोन सेटिंग में 'Automatic date & time' चालू करें और दोबारा कोशिश करें।"))
        if (!k.lifetime && k.expiryEpochDay < today)
            throw PosError(L("This key has already expired. Please ask your Account Manager for a new key.", "यह की पहले ही खत्म हो चुकी है। अपने अकाउंट मैनेजर से नई की माँगें।"))
        db.withTransaction {
            val s = ensure()
            val cur = keyOf(s)
            if (cur != null) {
                if (cur.serial == k.serial) throw PosError(L("This key is already active on this device.", "यह की इस डिवाइस पर पहले से चालू है।"))
                if (cur.lifetime) throw PosError(L("This device already has a lifetime plan.", "इस डिवाइस पर पहले से लाइफ़टाइम प्लान है।"))
                if (!k.lifetime && k.expiryEpochDay <= cur.expiryEpochDay) {
                    val d = TimeUtil.date(TimeUtil.startOfDay(LocalDate.ofEpochDay(cur.expiryEpochDay)))
                    throw PosError(L("This key is older than your current plan (valid till $d).", "यह की आपके मौजूदा प्लान से पुरानी है ($d तक मान्य)।"))
                }
            }
            val now = System.currentTimeMillis()
            // A genuine key proves today is at least its issue date, so any earlier clock correction can be cleared.
            db.license().update(s.copy(keyText = valid.canonical, activatedAt = now, lastSeenAt = now, clockOffsetMs = 0))
            audit.log(actor, "LICENSE_ACTIVATE", "license", k.serial, "plan=${k.planCode} till=${k.expiryDate ?: "lifetime"} kid=${k.keyId}")
        }
        return k
    }

    /**
     * Owner confirms the device time is now correct after it went backwards. The difference is kept as an
     * offset so the plan/trial still ends on time (moving the date back can never extend it).
     */
    suspend fun acceptCurrentTime() {
        val (actor, _) = auth.authorize(Perm.COMPANY_SETTINGS, null)
        db.withTransaction {
            val s = ensure()
            val eff = System.currentTimeMillis() + s.clockOffsetMs
            if (eff >= s.lastSeenAt - LicensePolicy.CLOCK_TOLERANCE_MS) return@withTransaction
            val back = s.lastSeenAt - eff
            db.license().update(s.copy(clockOffsetMs = s.clockOffsetMs + back))
            audit.log(actor, "CLOCK_ACCEPT", "license", 1, "device time went back by ${back / 60_000} min; last seen ${TimeUtil.dateTime(s.lastSeenAt)}")
        }
    }

    /** Debug builds only: move license time forward to test reminders and expiry. */
    suspend fun debugShift(days: Int) {
        check(BuildConfig.DEBUG)
        val s = ensure()
        db.license().update(s.copy(clockOffsetMs = s.clockOffsetMs + days * LicensePolicy.DAY_MS))
    }

    companion object {
        fun problemText(p: KeyProblem): L = when (p) {
            KeyProblem.NOT_FOUND -> L("No activation key found. Paste the full key that starts with TLX1.", "एक्टिवेशन की नहीं मिली। TLX1 से शुरू होने वाली पूरी की पेस्ट करें।")
            KeyProblem.DAMAGED -> L("This key is incomplete or damaged. Copy the full key again from the message.", "यह की अधूरी या खराब है। मैसेज से पूरी की दोबारा कॉपी करें।")
            KeyProblem.UNKNOWN_SIGNER, KeyProblem.BAD_SIGNATURE -> L("This key is not valid. Please contact your Account Manager.", "यह की सही नहीं है। अपने अकाउंट मैनेजर से संपर्क करें।")
            KeyProblem.OTHER_DEVICE -> L("This key is for a different device. Send this device's code to your Account Manager.", "यह की किसी दूसरे डिवाइस की है। इस डिवाइस का कोड अपने अकाउंट मैनेजर को भेजें।")
        }
    }
}
