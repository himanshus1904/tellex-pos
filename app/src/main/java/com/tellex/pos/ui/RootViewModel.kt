package com.tellex.pos.ui

import android.util.Log
import androidx.lifecycle.viewModelScope
import com.tellex.pos.cloudproto.DeviceKinds
import com.tellex.pos.cloudproto.Entitlement
import com.tellex.pos.core.L
import com.tellex.pos.core.Lang
import com.tellex.pos.data.DevicePrefs
import com.tellex.pos.device.DeviceStore
import com.tellex.pos.device.Registration
import com.tellex.pos.net.Cloud
import com.tellex.pos.net.Live
import com.tellex.pos.net.NetworkException
import com.tellex.pos.pos.CounterStore
import com.tellex.pos.pos.CounterSync
import com.tellex.pos.pos.OnlineAlarm
import com.tellex.pos.pos.PosApi
import com.tellex.pos.pos.SignIn
import com.tellex.pos.pos.StaffSession
import com.tellex.pos.station.PrintStation
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

sealed interface StartState {
    data object Loading : StartState
    data object Register : StartState
    data object Counter : StartState
    data object Waiter : StartState
    /** Registered as a kitchen screen, display or print helper: those run in a browser or the Windows helper. */
    data class Other(val kind: String) : StartState
}

@HiltViewModel
class RootViewModel @Inject constructor(
    private val device: DeviceStore,
    private val api: PosApi,
    private val cloud: Cloud,
    private val live: Live,
    private val sync: CounterSync,
    private val alarm: OnlineAlarm,
    private val station: PrintStation,
    private val store: CounterStore,
    private val signIn: SignIn,
    private val prefs: DevicePrefs,
    val session: StaffSession,
    val approvals: ApprovalController,
    events: AppEvents,
) : BaseViewModel(events) {
    val start: StateFlow<StartState> = device.registration.map { stateOf(it) }.stateIn(viewModelScope, SharingStarted.Eagerly, StartState.Loading)
    val messages = events.messages
    val online: StateFlow<Boolean> = cloud.online
    /** Null until the cloud has answered; [Entitlement.usable] false = billing is paused for this outlet. */
    val entitlement: StateFlow<Entitlement?> get() = device.entitlement
    /** The restaurant's colour (null = DineX purple). */
    val theme: StateFlow<com.tellex.pos.cloudproto.ThemeTokens?> get() = device.theme
    /** Zomato / Swiggy orders nobody has answered yet (counter only), and whether the alarm is sounding. */
    val onlineWaiting = alarm.waiting
    val onlineRinging = alarm.ringing
    fun muteOnline() = alarm.mute()

    private fun stateOf(r: Registration?): StartState = when {
        r == null -> StartState.Register
        r.kind == DeviceKinds.COUNTER -> StartState.Counter
        r.kind == DeviceKinds.WAITER -> StartState.Waiter
        else -> StartState.Other(r.kind)
    }

    init {
        viewModelScope.launch { session.setLang(prefs.langNow()) }
        viewModelScope.launch {
            device.registration.map { it?.deviceId to it?.kind }.distinctUntilChanged().collect { (id, _) ->
                val r = device.current
                if (id == null || r == null) { stopAll(); session.signOut(); return@collect }
                if (r.isCounter) { store.load(); store.bindOutlet(r.outletId); sync.start(); station.start(); alarm.start() } else { sync.stop(); station.stop(); alarm.stop() }
                if (r.isCounter || r.isWaiter) live.start() else live.stop()
                hello()
            }
        }
        // back online: check the outlet and this device again
        viewModelScope.launch { cloud.online.filter { it }.collect { if (device.current != null) hello() } }
        // the owner changed the colour in the website: hello brings the new set
        viewModelScope.launch { live.changes.filter { "theme" in it }.collect { if (device.current != null) hello() } }
        viewModelScope.launch { sync.notes.collect { events.info(it) } }
        viewModelScope.launch { station.problems.collect { events.error(it) } }
        // idle lock
        viewModelScope.launch {
            while (true) {
                delay(15_000)
                if (session.idleExpired()) signIn.signOut(L("Locked after no use. Sign in again.", "इस्तेमाल न होने पर लॉक हुआ। फिर से साइन इन करें।"))
            }
        }
    }

    private fun stopAll() { sync.stop(); station.stop(); alarm.stop(); live.stop() }

    private suspend fun hello() {
        try {
            val h = api.hello(store.queue.value.size.takeIf { device.current?.isCounter == true })
            device.updateNames(h.outletName, h.businessName, h.label)
            if (h.server.isNotBlank()) device.moveServer(h.server)
            device.setEntitlement(h.entitlement)
            device.setTheme(h.theme)
        } catch (e: CancellationException) { throw e } catch (e: NetworkException) {
            // offline: the counter keeps billing from its copy; the next reconnect says hello again
        } catch (e: Exception) { Log.w("DineX", "hello failed", e) }
    }

    fun setLang(l: Lang) { session.setLang(l); viewModelScope.launch { prefs.setLang(l) } }

    /** Signed in without internet and the internet is back: sign in again to work online. */
    fun signInAgain() = launchSafe { signIn.signOut() }
}
