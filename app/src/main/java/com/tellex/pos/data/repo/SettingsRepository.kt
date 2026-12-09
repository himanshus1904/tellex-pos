package com.tellex.pos.data.repo

import androidx.room.withTransaction
import com.tellex.pos.core.L
import com.tellex.pos.core.PosError
import com.tellex.pos.core.Validators
import com.tellex.pos.data.db.AppDatabase
import com.tellex.pos.data.db.PosSettings
import com.tellex.pos.data.db.RestaurantProfile
import com.tellex.pos.domain.AuditLogger
import com.tellex.pos.core.Perm
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class SettingsRepository @Inject constructor(
    private val db: AppDatabase,
    private val auth: AuthRepository,
    private val audit: AuditLogger,
) {
    val profile: Flow<RestaurantProfile?> = db.settings().profileFlow()
    val pos: Flow<PosSettings> = db.settings().posFlow().map { it ?: PosSettings() }

    suspend fun profileNow(): RestaurantProfile = db.settings().profile() ?: throw PosError(L("Setup not done.", "सेटअप नहीं हुआ।"))
    suspend fun posNow(): PosSettings = db.settings().pos() ?: PosSettings()

    fun validateProfile(p: RestaurantProfile) {
        if (p.name.isBlank()) throw PosError(L("Enter restaurant name.", "रेस्टोरेंट का नाम लिखें।"))
        if (p.gstin.isNotBlank() && !Validators.isValidGstin(p.gstin)) throw PosError(L("GSTIN is not valid. Please check it.", "GSTIN सही नहीं है। कृपया जाँचें।"))
        if (p.fssai.isNotBlank() && !Validators.isValidFssai(p.fssai)) throw PosError(L("FSSAI number must be 14 digits.", "FSSAI नंबर 14 अंकों का होना चाहिए।"))
        if (p.upiId.isNotBlank() && !Validators.isValidUpiId(p.upiId)) throw PosError(L("UPI ID is not valid (example: shopname@okaxis).", "UPI ID सही नहीं है (जैसे: shopname@okaxis)।"))
        if (p.billStartNo < 1) throw PosError(L("Bill starting number must be 1 or more.", "बिल शुरुआती नंबर 1 या उससे ज़्यादा हो।"))
        if (p.defaultTaxBps !in 0..2800) throw PosError(L("GST rate must be between 0% and 28%.", "GST दर 0% से 28% के बीच हो।"))
    }

    suspend fun saveProfile(p: RestaurantProfile) {
        val (actor, _) = auth.authorize(Perm.COMPANY_SETTINGS, null)
        val clean = p.copy(gstin = p.gstin.trim().uppercase(), upiId = p.upiId.trim(), name = Validators.cleanName(p.name, 80), billPrefix = p.billPrefix.trim().take(10))
        validateProfile(clean)
        db.withTransaction {
            val old = db.settings().profile()
            // recovery secret is never editable from the UI; always keep the stored one
            db.settings().upsertProfile(clean.copy(id = 1, setupComplete = true, recoveryHash = old?.recoveryHash ?: "", recoverySalt = old?.recoverySalt ?: "", updatedAt = System.currentTimeMillis()))
            audit.log(actor, "COMPANY_UPDATE", "restaurant", 1, diff(old, clean))
        }
    }

    suspend fun savePos(p: PosSettings) {
        val (actor, _) = auth.authorize(Perm.MANAGE_MASTERS, null)
        if (p.cashierMaxDiscountBps !in 0..10000) throw PosError(L("Discount limit must be 0–100%.", "छूट सीमा 0–100% हो।"))
        if (p.idleLockMinutes !in 1..240) throw PosError(L("Auto-lock must be 1–240 minutes.", "ऑटो-लॉक 1–240 मिनट हो।"))
        if (p.billCopies !in 1..3 || p.kotCopies !in 1..3) throw PosError(L("Copies must be 1–3.", "कॉपी 1–3 हों।"))
        fun badCharge(t: com.tellex.pos.data.db.ChargeType, v: Long) = v < 0 || (t == com.tellex.pos.data.db.ChargeType.PERCENT && v > 10000) || (t == com.tellex.pos.data.db.ChargeType.FIXED && v > 1_000_000)
        if (badCharge(p.parcelChargeType, p.parcelChargeValue) || badCharge(p.deliveryChargeType, p.deliveryChargeValue)) throw PosError(L("Enter a valid charge amount / percent.", "सही चार्ज राशि / प्रतिशत लिखें।"))
        if (p.walletBonusBps !in 0..5000) throw PosError(L("Wallet bonus must be 0–50%.", "वॉलेट बोनस 0–50% हो।"))
        if (p.avgBillTarget !in 0..10_000_000) throw PosError(L("Average bill target must be ₹0–₹1,00,000.", "औसत बिल लक्ष्य ₹0–₹1,00,000 हो।"))
        if (p.discountCapBps !in 0..10000) throw PosError(L("Discount alert must be 0–100%.", "छूट अलर्ट 0–100% हो।"))
        db.withTransaction {
            val old = db.settings().pos()
            if ((old?.requireOwnerForAdminVoid ?: true) != p.requireOwnerForAdminVoid) auth.authorize(Perm.COMPANY_SETTINGS, null)
            db.settings().upsertPos(p.copy(id = 1))
            audit.log(actor, "POS_SETTINGS_UPDATE", "pos_settings", 1, diff(old, p))
        }
    }

    private fun diff(a: Any?, b: Any): String {
        if (a == null) return "created"
        val ap = a.toString().substringAfter("(").removeSuffix(")").split(", ")
        val bp = b.toString().substringAfter("(").removeSuffix(")").split(", ")
        return ap.zip(bp).filter { it.first != it.second && !it.first.startsWith("updatedAt") && !it.first.contains("Enc=") && !it.first.startsWith("recovery") }
            .joinToString("; ") { "${it.first} -> ${it.second.substringAfter("=")}" }.take(1500)
    }
}
