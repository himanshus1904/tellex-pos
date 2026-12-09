package com.tellex.pos.data.repo

import android.content.Context
import androidx.room.withTransaction
import com.tellex.pos.BuildConfig
import com.tellex.pos.cloudproto.MeRes
import com.tellex.pos.cloudproto.NewOutletReq
import com.tellex.pos.cloudproto.OtpReq
import com.tellex.pos.cloudproto.OtpRes
import com.tellex.pos.cloudproto.OutletDto
import com.tellex.pos.cloudproto.RegisterReq
import com.tellex.pos.cloudproto.RegisterRes
import com.tellex.pos.cloudproto.RowsPage
import com.tellex.pos.cloudproto.SessionRes
import com.tellex.pos.cloudproto.VerifyReq
import com.tellex.pos.core.L
import com.tellex.pos.core.PinHasher
import com.tellex.pos.core.PosError
import com.tellex.pos.data.SecretBox
import com.tellex.pos.data.db.AppDatabase
import com.tellex.pos.core.Role
import com.tellex.pos.data.db.SyncSchema
import com.tellex.pos.data.db.SyncState
import com.tellex.pos.domain.AuditLogger
import com.tellex.pos.core.Perm
import com.tellex.pos.sync.cloud.CloudClient
import com.tellex.pos.sync.cloud.CloudError
import com.tellex.pos.sync.cloud.CloudSync
import com.tellex.pos.sync.cloud.RowCodec
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Cloud on / off and restore. The owner signs in with their mobile number (one-time code); the signed-in token is
 * kept only in memory for these steps. The device then gets its own long-lived token, sealed by the Keystore.
 */
@Singleton
class CloudRepository @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val db: AppDatabase,
    private val auth: AuthRepository,
    private val audit: AuditLogger,
    private val sync: CloudSync,
    private val license: LicenseRepository,
) {
    val state = db.sync().stateFlow()
    fun pending(after: Long) = db.sync().pendingFlow(after)
    val status = sync.status

    private var url: String = ""
    private var accountToken: String? = null

    private fun err(e: CloudError): Nothing = throw PosError(L(e.message, e.message))

    private suspend fun <T> cloud(block: suspend () -> T): T = try { block() } catch (e: CloudError) { err(e) }

    /** Setting up the cloud from the restaurant: owner only; on a fresh device (restore) nobody is signed in yet. */
    private suspend fun guard() {
        if (auth.isSetupComplete()) auth.authorize(Perm.MANAGE_CLOUD, null)
    }

    suspend fun requestOtp(server: String, phone: String): OtpRes = cloud {
        guard()
        url = CloudClient.normalize(server)
        CloudClient(url).post("/v1/auth/otp", OtpReq(phone), OtpReq.serializer(), OtpRes.serializer())
    }

    suspend fun verify(phone: String, code: String, name: String): MeRes = cloud {
        guard()
        val s = CloudClient(url).post("/v1/auth/verify", VerifyReq(phone, code, name), VerifyReq.serializer(), SessionRes.serializer())
        accountToken = s.token
        me()
    }

    private fun account(): CloudClient = CloudClient(url, "Bearer " + (accountToken ?: throw PosError(L("Please sign in again.", "कृपया दोबारा साइन इन करें।"))))

    suspend fun me(): MeRes = cloud { account().get("/v1/me", MeRes.serializer()) }

    suspend fun createOutlet(name: String): OutletDto = cloud { guard(); account().post("/v1/outlets", NewOutletReq(name), NewOutletReq.serializer(), OutletDto.serializer()) }

    class HasDevice(msg: String) : Exception(msg)

    private suspend fun register(outletId: String, takeover: Boolean): RegisterRes = try {
        account().post("/v1/outlets/$outletId/devices", RegisterReq("${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}".take(60), license.deviceCode, BuildConfig.VERSION_NAME, takeover),
            RegisterReq.serializer(), RegisterRes.serializer())
    } catch (e: CloudError) { if (e.code == "HAS_DEVICE") throw HasDevice(e.message) else err(e) }

    /** Turns the cloud on for this device and [outletId]. Everything is uploaded once, then only changes. */
    suspend fun connect(outletId: String, takeover: Boolean) {
        guard()
        val r = register(outletId, takeover)
        val actor = runCatching { auth.authorize(Perm.MANAGE_CLOUD, null).first }.getOrNull()
        db.withTransaction {
            db.sync().clear()
            db.sync().upsertState(SyncState(enabled = true, cloudUrl = url, outletId = r.outletId, outletName = r.outletName, deviceTokenEnc = SecretBox.seal(r.token),
                epoch = r.epoch, confirmedSeq = 0, backfillDone = false, updatedAt = System.currentTimeMillis()))
            audit.log(actor, "CLOUD_ON", "cloud", r.outletId, "${r.outletName} epoch=${r.epoch} takeover=$takeover")
        }
        accountToken = null
        sync.kick()
    }

    suspend fun disconnect() {
        val (actor, _) = auth.authorize(Perm.MANAGE_CLOUD, null)
        db.withTransaction {
            val s = db.sync().state() ?: return@withTransaction
            db.sync().upsertState(s.copy(enabled = false, deviceTokenEnc = "", lastError = "", snapshot = "", updatedAt = System.currentTimeMillis()))
            db.sync().clear()
            audit.log(actor, "CLOUD_OFF", "cloud", s.outletId, s.outletName)
        }
    }

    fun syncNow() = sync.kick()

    /**
     * Replaces this device's data with the outlet's copy in the cloud, makes this the main device, and sets a new
     * owner PIN (PINs are never uploaded). Other staff get their PINs set again by the owner. The app then restarts.
     */
    suspend fun restore(outletId: String, ownerPin: String, progress: (Int) -> Unit) = withContext(Dispatchers.IO) {
        guard()
        if (!PinHasher.isValidPin(ownerPin, AuthRepository.OWNER_PIN_LEN)) throw PosError(L("Choose a 6-digit owner PIN that is not easy to guess.", "6 अंकों का ऐसा मालिक PIN चुनें जो आसानी से न पहचाना जाए।"))
        val r = register(outletId, takeover = true)
        val device = CloudClient(url, "Device ${r.token}")
        // download everything first; only then touch local data (all-or-nothing)
        val rows = ArrayList<com.tellex.pos.cloudproto.RowDto>()
        var after: String? = null
        try {
            do {
                val page = device.get("/v1/sync/rows?limit=1000" + (after?.let { "&after=" + java.net.URLEncoder.encode(it, "UTF-8") } ?: ""), RowsPage.serializer())
                rows += page.rows; after = page.next; progress(rows.size)
            } while (after != null)
        } catch (e: CloudError) { err(e) }
        if (rows.none { it.t == "restaurant_profile" }) throw PosError(L("The cloud has no data for this outlet yet.", "क्लाउड पर इस आउटलेट का डेटा अभी नहीं है।"))
        val h = PinHasher.hash(ownerPin)
        db.withTransaction {
            val w = db.openHelper.writableDatabase
            val codec = RowCodec(w)
            codec.clearForRestore()
            val local = codec.syncedTables().toSet()
            rows.filter { it.t in local && it.d != null }.forEach { codec.insert(it.t, it.d!!) }
            w.execSQL("UPDATE users SET pinHash = ?, pinSalt = ?, failedAttempts = 0, lockedUntil = 0 WHERE role = ?", arrayOf(h.hashHex, h.saltHex, Role.OWNER.name))
            SyncSchema.install(w)
            db.sync().clear()
            db.sync().upsertState(SyncState(enabled = true, cloudUrl = url, outletId = r.outletId, outletName = r.outletName, deviceTokenEnc = SecretBox.seal(r.token),
                epoch = r.epoch, backfillDone = false, updatedAt = System.currentTimeMillis()))
            audit.log(null, "CLOUD_RESTORE", "cloud", r.outletId, "${r.outletName} rows=${rows.size} epoch=${r.epoch}")
        }
        accountToken = null
    }
}
