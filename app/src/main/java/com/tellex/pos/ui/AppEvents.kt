package com.tellex.pos.ui

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.tellex.pos.core.L
import com.tellex.pos.core.Perm
import com.tellex.pos.core.PosError
import com.tellex.pos.pos.Approval
import com.tellex.pos.pos.Person
import com.tellex.pos.pos.SignIn
import com.tellex.pos.pos.StaffSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

data class UiMessage(val text: L, val isError: Boolean, val id: Long = System.nanoTime())

/** Short messages shown at the bottom of the screen, from anywhere in the app. */
@Singleton
class AppEvents @Inject constructor() {
    private val _messages = MutableSharedFlow<UiMessage>(extraBufferCapacity = 16)
    val messages: SharedFlow<UiMessage> = _messages

    fun info(l: L) { _messages.tryEmit(UiMessage(l, false)) }
    fun error(l: L) { _messages.tryEmit(UiMessage(l, true)) }
}

/** Manager approval: any screen can ask for it; the root shows the dialog (pick a manager, they enter their PIN). */
@Singleton
class ApprovalController @Inject constructor(private val signIn: SignIn, private val session: StaffSession) {
    data class Request(val perm: Perm, val onApproved: (Approval) -> Unit)

    private val _request = MutableStateFlow<Request?>(null)
    val request: StateFlow<Request?> = _request.asStateFlow()

    /** Runs [action] at once (approval null) if the signed-in person may do [perm]; otherwise asks a manager first. */
    fun require(perm: Perm, action: (Approval?) -> Unit) {
        if (session.can(perm)) action(null) else ask(perm) { action(it) }
    }

    /** Always asks a manager (e.g. a discount above the cashier's limit). */
    fun ask(perm: Perm, onApproved: (Approval) -> Unit) { _request.value = Request(perm, onApproved) }

    fun dismiss() { _request.value = null }
    suspend fun approvers(perm: Perm): List<Person> = signIn.approvers(perm)
    suspend fun approve(p: Person, pin: String, perm: Perm): Approval = signIn.approve(p, pin, perm)
    fun complete(a: Approval) {
        val r = _request.value ?: return
        _request.value = null
        r.onApproved(a)
    }
}

abstract class BaseViewModel(protected val events: AppEvents) : ViewModel() {
    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    /** Runs a use case with uniform error handling. Double-taps are ignored while busy. */
    protected fun launchSafe(single: Boolean = true, onError: (Throwable) -> Unit = {}, block: suspend () -> Unit) {
        if (single && _busy.value) return
        if (single) _busy.value = true
        viewModelScope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: PosError) {
                events.error(e.msg); onError(e)
            } catch (e: Exception) {
                Log.e("Tellex", "Unexpected error", e)
                events.error(L("Something went wrong. Please try again. (${e.javaClass.simpleName})", "कुछ गड़बड़ हुई। कृपया दोबारा कोशिश करें। (${e.javaClass.simpleName})")); onError(e)
            } finally {
                if (single) _busy.value = false
            }
        }
    }
}
