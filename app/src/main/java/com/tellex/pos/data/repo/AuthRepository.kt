package com.tellex.pos.data.repo

import androidx.room.withTransaction
import com.tellex.pos.core.Crypto
import com.tellex.pos.core.L
import com.tellex.pos.core.PinHasher
import com.tellex.pos.core.PosError
import com.tellex.pos.core.Validators
import com.tellex.pos.data.db.AppDatabase
import com.tellex.pos.data.db.PosSettings
import com.tellex.pos.data.db.RestaurantProfile
import com.tellex.pos.core.Role
import com.tellex.pos.data.db.User
import com.tellex.pos.domain.AuditLogger
import com.tellex.pos.core.Perm
import com.tellex.pos.core.Permissions
import com.tellex.pos.domain.Session
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

sealed interface LoginResult {
    data class Success(val user: User) : LoginResult
    data class WrongPin(val attemptsLeft: Int) : LoginResult
    data class Locked(val untilMs: Long) : LoginResult
}

@Singleton
class AuthRepository @Inject constructor(
    private val db: AppDatabase,
    private val session: Session,
    private val audit: AuditLogger,
) {
    private data class Approval(val approver: User, val perm: Perm, val expires: Long)
    private val approvals = ConcurrentHashMap<String, Approval>()

    val activeUsers: Flow<List<User>> = db.users().activeFlow()
    val allUsers: Flow<List<User>> = db.users().allFlow()

    companion object {
        const val MAX_ATTEMPTS = 5
        const val OWNER_PIN_LEN = 6
        const val STAFF_PIN_LEN = 4
        fun pinLength(role: Role) = if (role == Role.OWNER) OWNER_PIN_LEN else STAFF_PIN_LEN
        /** Lockout grows: 30s, 1m, 2m, 4m... capped at 30m. */
        fun lockMillis(failed: Int): Long = (30_000L shl (failed - MAX_ATTEMPTS).coerceIn(0, 6)).coerceAtMost(30 * 60_000L)
    }

    suspend fun isSetupComplete(): Boolean = db.settings().profile()?.setupComplete == true

    /**
     * First-run setup. Creates the restaurant profile, POS settings and the owner, atomically.
     * Returns a one-time recovery code (shown once, never stored in plain text).
     */
    suspend fun completeSetup(profile: RestaurantProfile, ownerName: String, ownerPhone: String, pin: String): String = withContext(Dispatchers.IO) {
        if (isSetupComplete()) throw PosError(L("Setup is already done.", "सेटअप पहले ही हो चुका है।"))
        if (!PinHasher.isValidPin(pin, OWNER_PIN_LEN)) throw PosError(L("Choose a 6-digit PIN that is not easy to guess.", "6 अंकों का ऐसा PIN चुनें जो आसानी से न पहचाना जाए।"))
        val name = Validators.cleanName(ownerName)
        if (name.isEmpty()) throw PosError(L("Enter owner name.", "मालिक का नाम लिखें।"))
        val recovery = Crypto.hex(Crypto.randomBytes(8)).uppercase().chunked(4).joinToString("-")
        val h = PinHasher.hash(pin)
        val r = PinHasher.hash(recovery.replace("-", ""))
        db.withTransaction {
            db.settings().upsertProfile(profile.copy(id = 1, setupComplete = true, recoveryHash = r.hashHex, recoverySalt = r.saltHex, updatedAt = System.currentTimeMillis()))
            if (db.settings().pos() == null) db.settings().upsertPos(PosSettings())
            val owner = User(name = name, phone = ownerPhone.trim(), role = Role.OWNER, pinHash = h.hashHex, pinSalt = h.saltHex, createdAt = System.currentTimeMillis())
            val id = db.users().insert(owner)
            audit.log(owner.copy(id = id), "SETUP_COMPLETE", "restaurant", 1, profile.name)
        }
        recovery
    }

    suspend fun login(userId: Long, pin: String): LoginResult {
        val r = checkPin(userId, pin)
        if (r is LoginResult.Success) session.login(r.user)
        return r
    }

    /** PIN check with lockout and audit, without changing who is logged in on this device (used for LAN logins too). */
    suspend fun checkPin(userId: Long, pin: String): LoginResult = withContext(Dispatchers.IO) {
        val u = db.users().get(userId) ?: throw PosError(L("User not found.", "यूज़र नहीं मिला।"))
        if (!u.active) throw PosError(L("This user is disabled.", "यह यूज़र बंद है।"))
        val now = System.currentTimeMillis()
        if (u.lockedUntil > now) return@withContext LoginResult.Locked(u.lockedUntil)
        // after a restore from the cloud, PINs are not copied (they never leave the device); the owner sets new ones
        if (u.pinHash.isBlank() || u.pinSalt.isBlank()) throw PosError(L("${u.name}'s PIN is not set on this device. Ask the owner to set it in Staff & PINs.", "${u.name} का PIN इस डिवाइस पर सेट नहीं है। मालिक से स्टाफ़ और PIN में सेट करवाएँ।"))
        if (PinHasher.verify(pin, u.pinHash, u.pinSalt)) {
            db.users().setLock(u.id, 0, 0)
            val fresh = u.copy(failedAttempts = 0, lockedUntil = 0)
            db.withTransaction { audit.log(fresh, "LOGIN", "user", u.id) }
            LoginResult.Success(fresh)
        } else {
            val failed = u.failedAttempts + 1
            if (failed >= MAX_ATTEMPTS) {
                val until = now + lockMillis(failed)
                db.users().setLock(u.id, failed, until)
                db.withTransaction { audit.log(u, "LOGIN_LOCKED", "user", u.id, "failed=$failed") }
                LoginResult.Locked(until)
            } else {
                db.users().setLock(u.id, failed, 0)
                LoginResult.WrongPin(MAX_ATTEMPTS - failed)
            }
        }
    }

    fun logout() {
        session.logout()
    }

    /** Owner forgot PIN: verify recovery code and set a new owner PIN. */
    suspend fun resetOwnerPinWithRecovery(code: String, newPin: String): Boolean = withContext(Dispatchers.IO) {
        if (!PinHasher.isValidPin(newPin, OWNER_PIN_LEN)) throw PosError(L("Choose a 6-digit PIN that is not easy to guess.", "6 अंकों का ऐसा PIN चुनें जो आसानी से न पहचाना जाए।"))
        val clean = code.uppercase().replace("-", "").replace(" ", "")
        val prof = db.settings().profile() ?: return@withContext false
        if (prof.recoveryHash.isEmpty() || !PinHasher.verify(clean, prof.recoveryHash, prof.recoverySalt)) return@withContext false
        val owner = db.users().byRoles(listOf(Role.OWNER)).firstOrNull() ?: return@withContext false
        val h = PinHasher.hash(newPin)
        db.withTransaction {
            db.users().update(owner.copy(pinHash = h.hashHex, pinSalt = h.saltHex, failedAttempts = 0, lockedUntil = 0))
            audit.log(owner, "OWNER_PIN_RESET_RECOVERY", "user", owner.id)
        }
        true
    }

    // ---------- Manager override (one-time approvals) ----------

    /** Verify an approver's PIN for [perm]. Returns a one-time approval token valid for 2 minutes. */
    suspend fun approve(approverId: Long, pin: String, perm: Perm): String {
        val u = db.users().get(approverId) ?: throw PosError(L("User not found.", "यूज़र नहीं मिला।"))
        if (!u.active || u.role !in Permissions.approverRoles(perm, session.ownerOnlyVoid)) throw PosError(L("This person cannot approve this.", "यह व्यक्ति इसकी अनुमति नहीं दे सकता।"))
        when (val r = verifyWithLockout(u, pin)) {
            null -> {}
            else -> throw r
        }
        val token = UUID.randomUUID().toString()
        approvals[token] = Approval(u, perm, System.currentTimeMillis() + 120_000)
        return token
    }

    private suspend fun verifyWithLockout(u: User, pin: String): PosError? = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        if (u.lockedUntil > now) return@withContext PosError(L("Too many wrong PINs. Try again later.", "बहुत बार गलत PIN। थोड़ी देर बाद कोशिश करें।"))
        if (PinHasher.verify(pin, u.pinHash, u.pinSalt)) { db.users().setLock(u.id, 0, 0); null }
        else {
            val failed = u.failedAttempts + 1
            db.users().setLock(u.id, failed, if (failed >= MAX_ATTEMPTS) now + lockMillis(failed) else 0)
            PosError(L("Wrong PIN.", "गलत PIN।"))
        }
    }

    /**
     * Resolve who is authorising [perm]: the logged-in user if they hold it, otherwise the approver
     * behind a valid one-time [approvalToken]. Throws if neither.
     */
    suspend fun authorize(perm: Perm, approvalToken: String?): Pair<User, User?> {
        val actor = session.requireUser()
        if (Permissions.has(actor.role, perm, session.ownerOnlyVoid)) return actor to null
        val a = approvalToken?.let { approvals.remove(it) }
        if (a == null || a.perm != perm || a.expires < System.currentTimeMillis())
            throw PosError(L("Manager approval needed for: ", "मैनेजर की अनुमति चाहिए: ").let { L(it.en + perm.label.en, it.hi + perm.label.hi) })
        return actor to a.approver
    }

    suspend fun approvers(perm: Perm): List<User> =
        db.users().byRoles(Permissions.approverRoles(perm, session.ownerOnlyVoid))

    // ---------- Staff management ----------

    suspend fun saveUser(id: Long?, name: String, phone: String, role: Role, newPin: String?, active: Boolean) = withContext(Dispatchers.IO) {
        val (actor, _) = authorize(Perm.MANAGE_MASTERS, null)
        val clean = Validators.cleanName(name)
        if (clean.isEmpty()) throw PosError(L("Enter a name.", "नाम लिखें।"))
        if (role == Role.OWNER && actor.role != Role.OWNER) throw PosError(L("Only the owner can do this.", "यह सिर्फ़ मालिक कर सकते हैं।"))
        if (newPin != null && !PinHasher.isValidPin(newPin, pinLength(role)))
            throw PosError(L("PIN must be ${pinLength(role)} digits and not easy to guess (no 1234 / 1111).", "PIN ${pinLength(role)} अंकों का हो और आसान न हो (1234 / 1111 नहीं)।"))
        db.withTransaction {
            if (id == null) {
                if (newPin == null) throw PosError(L("Set a PIN.", "PIN सेट करें।"))
                if (role == Role.OWNER) throw PosError(L("There can be only one owner.", "मालिक सिर्फ़ एक हो सकता है।"))
                val h = PinHasher.hash(newPin)
                val newId = db.users().insert(User(name = clean, phone = phone.trim(), role = role, pinHash = h.hashHex, pinSalt = h.saltHex, active = active, createdAt = System.currentTimeMillis()))
                audit.log(actor, "USER_CREATE", "user", newId, "$clean ${role.name}")
            } else {
                val old = db.users().get(id) ?: throw PosError(L("User not found.", "यूज़र नहीं मिला।"))
                if (old.role == Role.OWNER && actor.role != Role.OWNER) throw PosError(L("Only the owner can change the owner.", "मालिक की जानकारी सिर्फ़ मालिक बदल सकते हैं।"))
                if (old.role == Role.OWNER && (role != Role.OWNER || !active)) throw PosError(L("Owner cannot be removed or changed to another role.", "मालिक को हटाया या बदला नहीं जा सकता।"))
                if (old.role != Role.OWNER && role == Role.OWNER) throw PosError(L("There can be only one owner.", "मालिक सिर्फ़ एक हो सकता है।"))
                var u = old.copy(name = clean, phone = phone.trim(), role = role, active = active)
                if (newPin != null) { val h = PinHasher.hash(newPin); u = u.copy(pinHash = h.hashHex, pinSalt = h.saltHex, failedAttempts = 0, lockedUntil = 0) }
                db.users().update(u)
                audit.log(actor, "USER_UPDATE", "user", id, "${old.name}->${clean} ${old.role}->${role} active=$active pinChanged=${newPin != null}")
            }
        }
    }

    suspend fun changeOwnPin(oldPin: String, newPin: String) = withContext(Dispatchers.IO) {
        val me = session.requireUser()
        val u = db.users().get(me.id)!!
        verifyWithLockout(u, oldPin)?.let { throw it }
        if (!PinHasher.isValidPin(newPin, pinLength(u.role))) throw PosError(L("PIN must be ${pinLength(u.role)} digits and not easy to guess.", "PIN ${pinLength(u.role)} अंकों का हो और आसान न हो।"))
        val h = PinHasher.hash(newPin)
        db.withTransaction {
            db.users().update(u.copy(pinHash = h.hashHex, pinSalt = h.saltHex))
            audit.log(u, "PIN_CHANGE", "user", u.id)
        }
    }
}
