package com.tellex.pos.domain

import com.tellex.pos.core.L
import com.tellex.pos.core.LicensePolicy
import com.tellex.pos.core.LicenseStatus
import com.tellex.pos.core.PosError
import com.tellex.pos.data.db.AppDatabase
import com.tellex.pos.data.repo.LicenseRepository
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Blocks NEW business (start day, new orders, new bills) when the trial/plan has ended or the clock was
 * moved back. Everything else keeps working: settling bills already made, reports, backup, day end —
 * the restaurant's data is never held hostage.
 */
@Singleton
class LicenseGuard @Inject constructor(private val license: LicenseRepository, private val db: AppDatabase) {

    suspend fun requireCanStartDay() {
        val s = license.current()
        if (s.clockBack) throw clockError()
        if (!s.canSell) throw ended(s)
    }

    /** A day started while the plan was valid may finish service (up to 24 h after the plan ends). */
    suspend fun requireCanSell() {
        val s = license.current()
        if (s.clockBack) throw clockError()
        if (!LicensePolicy.canSell(s, db.workPeriods().current()?.openedAt)) throw ended(s)
    }

    companion object {
        fun clockError() = PosError(L(
            "The date/time on this device has gone back. Turn on 'Automatic date & time' in phone settings. If it is already correct, the owner can confirm it in More → License & plan.",
            "इस डिवाइस की तारीख/समय पीछे चला गया है। फ़ोन सेटिंग में 'Automatic date & time' चालू करें। अगर समय सही है तो मालिक More → लाइसेंस और प्लान में पुष्टि कर सकते हैं।",
        ))

        fun ended(s: LicenseStatus) = PosError(
            if (s.onTrial) L(
                "Your free trial has ended. Activate Tellex POS to continue billing. Reports and backup still work. Go to More → License & plan.",
                "आपका फ़्री ट्रायल खत्म हो गया है। बिलिंग जारी रखने के लिए Tellex POS चालू करें। रिपोर्ट और बैकअप चलते रहेंगे। More → लाइसेंस और प्लान पर जाएँ।",
            ) else L(
                "Your plan has ended. Renew to continue billing. Reports and backup still work. Go to More → License & plan.",
                "आपका प्लान खत्म हो गया है। बिलिंग जारी रखने के लिए रिन्यू करें। रिपोर्ट और बैकअप चलते रहेंगे। More → लाइसेंस और प्लान पर जाएँ।",
            )
        )
    }
}
