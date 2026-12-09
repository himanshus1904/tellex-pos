package com.tellex.pos.pos

import com.tellex.pos.core.L
import com.tellex.pos.core.Lang
import com.tellex.pos.core.Perm
import com.tellex.pos.core.Permissions
import com.tellex.pos.core.Role
import com.tellex.pos.net.Cloud
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The person using this device. Online they hold a cloud session [token]; a counter that signed someone in while
 * offline has no token ([offline]) and checks permissions itself with the shared matrix, then signs in to the cloud
 * again when it is back.
 */
data class SignedIn(val id: UUID, val name: String, val role: Role, val perms: Set<Perm>, val token: String?, val idleMinutes: Int, val offline: Boolean) {
    fun can(p: Perm) = p in perms
}

@Singleton
class StaffSession @Inject constructor(private val cloud: Cloud) {
    private val _user = MutableStateFlow<SignedIn?>(null)
    val user: StateFlow<SignedIn?> = _user.asStateFlow()
    val current: SignedIn? get() = _user.value

    private val _lang = MutableStateFlow(Lang.EN)
    val lang: StateFlow<Lang> = _lang.asStateFlow()

    /** Why the last person was signed out (shown on the sign-in screen). */
    private val _signedOut = MutableSharedFlow<L>(extraBufferCapacity = 4)
    val signedOut: SharedFlow<L> = _signedOut

    @Volatile var lastActivity: Long = System.currentTimeMillis(); private set

    init {
        cloud.staffToken = com.tellex.pos.net.StaffToken { _user.value?.token }
        cloud.onStaffSignedOut = { why -> if (_user.value?.offline != true) signOut(why) }
    }

    fun signIn(s: SignedIn) { _user.value = s; touch() }
    fun signOut(why: L? = null) { _user.value = null; why?.let { _signedOut.tryEmit(it) } }
    fun touch() { lastActivity = System.currentTimeMillis() }
    fun setLang(l: Lang) { _lang.value = l }

    fun can(p: Perm) = _user.value?.can(p) == true

    /** Signed in for too long without a touch: the device locks itself (website setting, default 10 minutes). */
    fun idleExpired(now: Long = System.currentTimeMillis()): Boolean {
        val u = _user.value ?: return false
        return now - lastActivity > u.idleMinutes.coerceIn(1, 240) * 60_000L
    }

    companion object {
        /** Permissions of a role when the cloud cannot be asked (offline sign-in on a counter). */
        fun offlinePerms(role: Role, ownerOnlyVoid: Boolean): Set<Perm> = Perm.entries.filter { Permissions.has(role, it, ownerOnlyVoid) }.toSet()
        fun pinLength(role: Role) = if (role == Role.OWNER) 6 else 4
    }
}
