package com.tellex.pos.ui

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.tellex.pos.core.L
import com.tellex.pos.core.PosError
import com.tellex.pos.data.repo.AuthRepository
import com.tellex.pos.core.Perm
import com.tellex.pos.domain.Session
import com.tellex.pos.print.PrintManager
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

@Singleton
class AppEvents @Inject constructor(print: PrintManager) {
    private val _messages = MutableSharedFlow<UiMessage>(extraBufferCapacity = 16)
    val messages: SharedFlow<UiMessage> = _messages
    val printerEvents = print.events

    fun info(l: L) { _messages.tryEmit(UiMessage(l, false)) }
    fun error(l: L) { _messages.tryEmit(UiMessage(l, true)) }
}

/** Global "manager PIN" override flow. Any ViewModel can request approval; the root UI shows the dialog. */
@Singleton
class ApprovalController @Inject constructor(private val auth: AuthRepository, private val session: Session) {
    data class Request(val perm: Perm, val onApproved: (String) -> Unit)

    private val _request = MutableStateFlow<Request?>(null)
    val request: StateFlow<Request?> = _request.asStateFlow()

    /** Runs [action] immediately if the current user holds [perm]; otherwise asks for a manager PIN first. */
    fun require(perm: Perm, action: (String?) -> Unit) {
        if (session.can(perm)) action(null) else _request.value = Request(perm) { action(it) }
    }

    fun dismiss() { _request.value = null }
    suspend fun approvers(perm: Perm) = auth.approvers(perm)
    suspend fun approve(userId: Long, pin: String, perm: Perm): String = auth.approve(userId, pin, perm)
    fun complete(token: String) {
        val r = _request.value ?: return
        _request.value = null
        r.onApproved(token)
    }
}

abstract class BaseViewModel(protected val events: AppEvents) : ViewModel() {
    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    /** Runs a use case with uniform error handling. Double-taps are ignored while busy. */
    protected fun launchSafe(single: Boolean = true, onError: (Throwable) -> Unit = {}, block: suspend () -> Unit) {
        if (single && _busy.value) return
        viewModelScope.launch {
            if (single) _busy.value = true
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
