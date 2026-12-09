package com.tellex.pos.domain

import com.tellex.pos.core.Lang
import com.tellex.pos.core.PosError
import com.tellex.pos.core.L
import com.tellex.pos.core.Perm
import com.tellex.pos.core.Permissions
import com.tellex.pos.data.db.User
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class Session @Inject constructor() {
    private val _user = MutableStateFlow<User?>(null)
    val user: StateFlow<User?> = _user.asStateFlow()

    private val _lang = MutableStateFlow(Lang.EN)
    val lang: StateFlow<Lang> = _lang.asStateFlow()

    @Volatile var lastActivity: Long = System.currentTimeMillis()
        private set

    @Volatile var ownerOnlyVoid: Boolean = true

    fun login(u: User) { _user.value = u; touch() }
    fun logout() { _user.value = null }
    fun touch() { lastActivity = System.currentTimeMillis() }
    fun setLang(l: Lang) { _lang.value = l }

    /** The acting user: a remote staff member (see [ActorElement]) or whoever is logged in on this device. */
    suspend fun requireUser(): User {
        val remote = kotlinx.coroutines.currentCoroutineContext()[ActorElement]
        if (remote != null) return remote.user ?: throw PosError(L("Please log in with your PIN.", "कृपया अपने PIN से लॉग इन करें।"))
        return _user.value ?: throw PosError(L("Please log in again.", "कृपया दोबारा लॉग इन करें।"))
    }

    fun can(perm: Perm): Boolean = _user.value?.let { Permissions.has(it.role, perm, ownerOnlyVoid) } ?: false
}
