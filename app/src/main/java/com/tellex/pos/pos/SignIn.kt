package com.tellex.pos.pos

import com.tellex.pos.core.L
import com.tellex.pos.core.Perm
import com.tellex.pos.core.Permissions
import com.tellex.pos.core.PinHasher
import com.tellex.pos.core.PosError
import com.tellex.pos.core.Role
import com.tellex.pos.device.DeviceStore
import com.tellex.pos.net.Cloud
import com.tellex.pos.net.NetworkException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/** Someone who can sign in on this device (or approve something on it). */
data class Person(val id: UUID, val name: String, val role: Role) {
    val pinLength: Int get() = StaffSession.pinLength(role)
}

/** A manager's approval: a single-use cloud token online, or just who approved when the counter is offline. */
data class Approval(val token: String?, val approverId: UUID, val approverName: String)

/**
 * Staff sign-in and manager approvals. Online, the cloud checks the PIN (with its own lockout). A counter that cannot
 * reach the cloud checks the PIN against the hashes in its offline copy, with a lockout of its own, so billing goes on
 * through an internet outage. Waiter phones need the internet.
 */
@Singleton
class SignIn @Inject constructor(
    @dagger.hilt.android.qualifiers.ApplicationContext ctx: android.content.Context,
    private val api: PosApi,
    private val cloud: Cloud,
    private val device: DeviceStore,
    private val store: CounterStore,
    private val session: StaffSession,
) {
    /**
     * Wrong offline PIN tries, kept on disk so closing the app does not reset them: 5 wrong locks that person out for
     * 5 minutes, and each further lock doubles it (up to an hour).
     */
    private val tries = ctx.getSharedPreferences("tellex_pin_tries", android.content.Context.MODE_PRIVATE)
    private class Tries(val wrong: Int, val until: Long, val locks: Int)
    private fun triesOf(id: UUID): Tries = tries.getString(id.toString(), null)?.split('|')?.takeIf { it.size == 3 }
        ?.let { runCatching { Tries(it[0].toInt(), it[1].toLong(), it[2].toInt()) }.getOrNull() } ?: Tries(0, 0, 0)
    private fun setTries(id: UUID, t: Tries?) {
        if (t == null) tries.edit().remove(id.toString()).commit() else tries.edit().putString(id.toString(), "${t.wrong}|${t.until}|${t.locks}").commit()
    }

    private fun rule(en: String, hi: String): Nothing = throw PosError(L(en, hi))
    private fun role(s: String) = runCatching { Role.valueOf(s) }.getOrDefault(Role.WAITER)
    private val offlineAllowed get() = device.current?.isCounter == true && store.pack.value != null

    /** Who can sign in here. [offline] is true when the list came from the counter's copy. */
    suspend fun people(): Pair<List<Person>, Boolean> = try {
        api.staff().map { Person(UUID.fromString(it.id), it.name, role(it.role)) } to false
    } catch (e: NetworkException) {
        if (!offlineAllowed) throw e
        store.pack.value!!.staff.map { Person(it.id, it.name, role(it.role)) }.sortedBy { it.name.lowercase() } to true
    }

    suspend fun signIn(p: Person, pin: String): SignedIn {
        try {
            val r = api.login(p.id.toString(), pin)
            val perms = r.perms.mapNotNull { runCatching { Perm.valueOf(it) }.getOrNull() }.toSet()
            return SignedIn(UUID.fromString(r.staff.id), r.staff.name, role(r.staff.role), perms, r.token, r.idleMinutes, offline = false)
                .also { setTries(p.id, null); session.signIn(it) }
        } catch (e: NetworkException) {
            if (!offlineAllowed) throw e
        }
        val pack = store.pack.value!!
        checkPinOffline(p.id, pin)
        val s = pack.staff.first { it.id == p.id }
        val r = role(s.role)
        return SignedIn(s.id, s.name, r, StaffSession.offlinePerms(r, pack.rules.ownerOnlyVoid), null, 10, offline = true).also { session.signIn(it) }
    }

    /** Checks a PIN against the offline copy, locking that person out for 5 minutes after 5 wrong tries. */
    private suspend fun checkPinOffline(id: UUID, pin: String) {
        val s = store.pack.value?.staff?.firstOrNull { it.id == id }
            ?: rule("This person cannot sign in here without internet.", "यह व्यक्ति इंटरनेट के बिना यहाँ साइन इन नहीं कर सकता।")
        val t = triesOf(id)
        val now = System.currentTimeMillis()
        if (t.until > now) rule("Too many wrong PINs. Try again in ${((t.until - now) / 60_000) + 1} min.", "बहुत बार गलत PIN। ${((t.until - now) / 60_000) + 1} मिनट बाद कोशिश करें।")
        val ok = s.pinHash.isNotBlank() && pin.all(Char::isDigit) && withContext(Dispatchers.Default) { PinHasher.verify(pin, s.pinHash, s.pinSalt) }
        if (!ok) {
            val wrong = t.wrong + 1
            if (wrong >= 5) setTries(id, Tries(0, now + (5 * 60_000L shl t.locks.coerceAtMost(4)).coerceAtMost(3_600_000L), t.locks + 1))
            else setTries(id, Tries(wrong, t.until, t.locks))
            rule("Wrong PIN.", "गलत PIN।")
        }
        setTries(id, null)
    }

    suspend fun signOut(why: L? = null) {
        val wasOnline = session.current?.token != null
        session.signOut(why)
        if (wasOnline) try { api.logout() } catch (e: CancellationException) { throw e } catch (_: Exception) { /* the session expires on its own */ }
    }

    /** People who may approve [perm] here, except the person asking. */
    suspend fun approvers(perm: Perm): List<Person> {
        val me = session.current?.id
        val list = try {
            api.approvers(perm.name).map { Person(UUID.fromString(it.id), it.name, role(it.role)) }
        } catch (e: NetworkException) {
            if (!offlineAllowed) throw e
            val pack = store.pack.value!!
            pack.staff.map { Person(it.id, it.name, role(it.role)) }.filter { Permissions.has(it.role, perm, pack.rules.ownerOnlyVoid) }
        }
        return list.filter { it.id != me }
    }

    suspend fun approve(p: Person, pin: String, perm: Perm): Approval {
        try {
            val r = api.approve(p.id.toString(), pin, perm.name)
            return Approval(r.approval, p.id, r.approver)
        } catch (e: NetworkException) {
            if (!offlineAllowed) throw e
        }
        val pack = store.pack.value!!
        if (!Permissions.has(p.role, perm, pack.rules.ownerOnlyVoid)) rule("${p.name} cannot approve this.", "${p.name} इसकी मंज़ूरी नहीं दे सकते।")
        checkPinOffline(p.id, pin)
        return Approval(null, p.id, p.name)
    }

    /** True when the cloud can be used now (the last call reached it). */
    val online: Boolean get() = cloud.online.value
}
