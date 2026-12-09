package com.tellex.pos.ui.login

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.tellex.pos.R
import com.tellex.pos.core.L
import com.tellex.pos.core.Lang
import com.tellex.pos.core.TimeUtil
import com.tellex.pos.core.Role
import com.tellex.pos.data.db.User
import com.tellex.pos.data.repo.AuthRepository
import com.tellex.pos.data.repo.LoginResult
import com.tellex.pos.core.label
import com.tellex.pos.ui.AppEvents
import com.tellex.pos.ui.BaseViewModel
import com.tellex.pos.ui.LocalLang
import com.tellex.pos.ui.T
import com.tellex.pos.ui.components.BigButton
import com.tellex.pos.ui.components.BtnKind
import com.tellex.pos.ui.components.ChoiceRow
import com.tellex.pos.ui.components.PinPad
import com.tellex.pos.ui.components.TxField
import com.tellex.pos.ui.theme.TxColors
import com.tellex.pos.ui.tr
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import androidx.lifecycle.viewModelScope
import javax.inject.Inject

@HiltViewModel
class LoginViewModel @Inject constructor(private val auth: AuthRepository, events: AppEvents) : BaseViewModel(events) {
    val users = auth.activeUsers.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)
    val error = MutableStateFlow<L?>(null)
    val attempt = MutableStateFlow(0)

    fun login(u: User, pin: String) = launchSafe {
        when (val r = auth.login(u.id, pin)) {
            is LoginResult.Success -> error.value = null
            is LoginResult.WrongPin -> { error.value = L(T.wrongPin.en.format(r.attemptsLeft), T.wrongPin.hi.format(r.attemptsLeft)); attempt.value++ }
            is LoginResult.Locked -> { val t = TimeUtil.time(r.untilMs); error.value = L(T.locked.en.format(t), T.locked.hi.format(t)); attempt.value++ }
        }
    }

    fun recover(code: String, pin: String, onOk: () -> Unit) = launchSafe {
        if (auth.resetOwnerPinWithRecovery(code, pin)) { events.info(L("Owner PIN changed. Please log in.", "मालिक का PIN बदल गया। लॉग इन करें।")); onOk() }
        else events.error(L("Recovery code is wrong.", "रिकवरी कोड गलत है।"))
    }
}

@Composable
fun LoginScreen(onLang: (Lang) -> Unit, vm: LoginViewModel = hiltViewModel()) {
    val users by vm.users.collectAsState()
    val error by vm.error.collectAsState()
    val attempt by vm.attempt.collectAsState()
    val busy by vm.busy.collectAsState()
    var selected by remember { mutableStateOf<User?>(null) }
    var showRecovery by remember { mutableStateOf(false) }
    val lang = LocalLang.current

    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Image(painterResource(R.drawable.tellex_logo), "Tellex", Modifier.height(56.dp).weight(1f).padding(end = 12.dp), contentScale = ContentScale.Fit, alignment = Alignment.CenterStart)
            ChoiceRow(listOf(Lang.EN to "English", Lang.HI to "हिंदी"), lang, onLang)
        }
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val wide = maxWidth > 700.dp
            val list: @Composable (Modifier) -> Unit = { m ->
                Column(m.padding(16.dp)) {
                    Text(tr(T.whoAreYou), style = MaterialTheme.typography.headlineSmall)
                    Spacer(Modifier.height(12.dp))
                    LazyVerticalGrid(GridCells.Adaptive(150.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        items(users.orEmpty(), key = { it.id }) { u -> UserTile(u, u.id == selected?.id) { selected = u; vm.error.value = null } }
                    }
                }
            }
            val pad: @Composable (Modifier) -> Unit = { m ->
                Column(m.verticalScroll(rememberScrollState()).padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    val u = selected
                    if (u == null) {
                        Spacer(Modifier.height(40.dp))
                        Text(tr(L("Tap your name", "अपना नाम दबाएँ")), style = MaterialTheme.typography.titleLarge, color = TxColors.Muted)
                    } else {
                        Text(u.name, style = MaterialTheme.typography.headlineMedium)
                        Text(tr(T.enterPin), style = MaterialTheme.typography.titleMedium, color = TxColors.Muted)
                        Spacer(Modifier.height(12.dp))
                        PinPad(AuthRepository.pinLength(u.role), { vm.login(u, it) }, error = error?.get(lang), resetKey = "${u.id}-$attempt", enabled = !busy)
                        if (u.role == Role.OWNER) TextButton(onClick = { showRecovery = true }, Modifier.height(56.dp)) { Text(tr(T.forgotPin), style = MaterialTheme.typography.titleSmall) }
                        if (!wide) BigButton(tr(T.back), { selected = null }, Modifier.fillMaxWidth(), kind = BtnKind.NEUTRAL)
                    }
                }
            }
            if (wide) Row(Modifier.fillMaxSize()) { list(Modifier.weight(1.2f)); pad(Modifier.weight(1f)) }
            else if (selected == null) list(Modifier.fillMaxSize()) else pad(Modifier.fillMaxSize())
        }
    }

    if (showRecovery) RecoveryDialog(onDismiss = { showRecovery = false }, onSubmit = { c, p -> vm.recover(c, p) { showRecovery = false } })
}

@Composable
private fun UserTile(u: User, selected: Boolean, onClick: () -> Unit) {
    Surface(
        onClick = onClick, shape = MaterialTheme.shapes.large,
        color = if (selected) TxColors.BrandSoft else TxColors.Surface,
        border = BorderStroke(if (selected) 2.5.dp else 1.dp, if (selected) TxColors.Brand else TxColors.Line),
    ) {
        Column(Modifier.fillMaxWidth().padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Box(Modifier.size(64.dp).clip(CircleShape).background(roleColor(u.role)), contentAlignment = Alignment.Center) {
                Text(u.name.trim().take(1).uppercase(), style = MaterialTheme.typography.headlineMedium, color = Color.White)
            }
            Spacer(Modifier.height(8.dp))
            Text(u.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, textAlign = TextAlign.Center)
            Text(tr(u.role.label()), style = MaterialTheme.typography.bodyMedium, color = TxColors.Muted)
        }
    }
}

private fun roleColor(r: Role) = when (r) { Role.OWNER -> TxColors.Brand; Role.ADMIN -> TxColors.Info; Role.CASHIER -> TxColors.Pay; Role.WAITER -> TxColors.Running }

@Composable
private fun RecoveryDialog(onDismiss: () -> Unit, onSubmit: (String, String) -> Unit) {
    var code by remember { mutableStateOf("") }
    var pin by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr(T.forgotPin)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(tr(L("Enter the recovery code you wrote down during setup, and a new 6-digit PIN.", "सेटअप के समय लिखा रिकवरी कोड और नया 6 अंकों का PIN डालें।")))
                TxField(code, { code = it.uppercase() }, tr(L("Recovery code", "रिकवरी कोड")), maxLen = 24)
                TxField(pin, { pin = it.filter(Char::isDigit).take(6) }, tr(L("New 6-digit PIN", "नया 6 अंकों का PIN")), keyboard = androidx.compose.ui.text.input.KeyboardType.NumberPassword)
            }
        },
        confirmButton = { BigButton(tr(T.save), { onSubmit(code, pin) }, enabled = code.length >= 16 && pin.length == 6, height = 52.dp) },
        dismissButton = { BigButton(tr(T.close), onDismiss, kind = BtnKind.NEUTRAL, height = 52.dp) },
    )
}

@Suppress("unused") private val w = Modifier.width(0.dp)
