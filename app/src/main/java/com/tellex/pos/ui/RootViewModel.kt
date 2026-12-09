package com.tellex.pos.ui

import androidx.lifecycle.viewModelScope
import com.tellex.pos.core.Lang
import com.tellex.pos.data.DevicePrefs
import com.tellex.pos.data.repo.AuthRepository
import com.tellex.pos.data.repo.SettingsRepository
import com.tellex.pos.domain.Session
import com.tellex.pos.sync.DeviceMode
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

sealed interface StartState {
    data object Loading : StartState; data object ChooseMode : StartState; data object NeedsSetup : StartState; data object Ready : StartState
    data object Waiter : StartState; data class Failed(val msg: String) : StartState
}

@HiltViewModel
class RootViewModel @Inject constructor(
    private val auth: AuthRepository,
    private val settings: SettingsRepository,
    private val prefs: DevicePrefs,
    private val license: com.tellex.pos.data.repo.LicenseRepository,
    private val lan: com.tellex.pos.sync.LanPrefs,
    val session: Session,
    val approvals: ApprovalController,
    events: AppEvents,
) : BaseViewModel(events) {
    private val _start = MutableStateFlow<StartState>(StartState.Loading)
    val start: StateFlow<StartState> = _start.asStateFlow()
    val messages = events.messages
    val printerEvents = events.printerEvents

    init {
        viewModelScope.launch {
            try {
                session.setLang(prefs.langNow())
                val ready = auth.isSetupComplete()
                if (ready && lan.mode.value == DeviceMode.UNSET) lan.setMode(DeviceMode.MAIN) // installs from before v1.2
                _start.value = when {
                    lan.mode.value == DeviceMode.WAITER -> StartState.Waiter
                    ready -> { license.tick(); StartState.Ready }
                    lan.mode.value == DeviceMode.UNSET -> StartState.ChooseMode
                    else -> StartState.NeedsSetup
                }
            } catch (e: Exception) {
                android.util.Log.e("Tellex", "startup", e)
                _start.value = StartState.Failed(e.message ?: e.javaClass.simpleName)
            }
        }
        viewModelScope.launch { settings.pos.collect { session.ownerOnlyVoid = it.requireOwnerForAdminVoid } }
        // license clock guard: remember the highest time seen (only once the restaurant is set up)
        viewModelScope.launch {
            while (true) {
                delay(60_000)
                if (_start.value == StartState.Ready) license.tick()
            }
        }
        // idle auto-lock
        viewModelScope.launch {
            while (true) {
                delay(15_000)
                val u = session.user.value ?: continue
                val mins = runCatching { settings.posNow().idleLockMinutes }.getOrDefault(10)
                if (System.currentTimeMillis() - session.lastActivity > mins * 60_000L) {
                    android.util.Log.i("Tellex", "auto-lock ${u.id}")
                    session.logout()
                }
            }
        }
    }

    fun chooseMode(m: DeviceMode) {
        lan.setMode(m)
        _start.value = when (m) { DeviceMode.WAITER -> StartState.Waiter; DeviceMode.MAIN -> StartState.NeedsSetup; DeviceMode.UNSET -> StartState.ChooseMode }
    }

    fun setupDone() { viewModelScope.launch { license.tick() }; _start.value = StartState.Ready }

    fun setLang(l: Lang) { session.setLang(l); viewModelScope.launch { prefs.setLang(l) } }
}
