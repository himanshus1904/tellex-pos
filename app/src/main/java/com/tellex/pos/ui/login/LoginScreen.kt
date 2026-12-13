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
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.tellex.pos.R
import com.tellex.pos.core.L
import com.tellex.pos.core.Lang
import com.tellex.pos.core.PosError
import com.tellex.pos.core.Role
import com.tellex.pos.core.label
import com.tellex.pos.device.DeviceStore
import com.tellex.pos.pos.Person
import com.tellex.pos.pos.SignIn
import com.tellex.pos.ui.AppEvents
import com.tellex.pos.ui.BaseViewModel
import com.tellex.pos.ui.LocalLang
import com.tellex.pos.ui.T
import com.tellex.pos.ui.components.BigButton
import com.tellex.pos.ui.components.BtnKind
import com.tellex.pos.ui.components.ChoiceRow
import com.tellex.pos.ui.components.CopyrightLine
import com.tellex.pos.ui.components.EmptyState
import com.tellex.pos.ui.components.PinPad
import com.tellex.pos.ui.theme.LocalBrand
import com.tellex.pos.ui.theme.TxColors
import com.tellex.pos.ui.tr
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import javax.inject.Inject

@HiltViewModel
class LoginViewModel @Inject constructor(private val signIn: SignIn, device: DeviceStore, events: AppEvents) : BaseViewModel(events) {
    val people = MutableStateFlow<List<Person>?>(null)
    val offline = MutableStateFlow(false)
    val loadError = MutableStateFlow<L?>(null)
    val error = MutableStateFlow<L?>(null)
    val attempt = MutableStateFlow(0)
    val registration = device.registration

    fun load() = launchSafe(onError = { loadError.value = (it as? PosError)?.msg ?: L("Could not load. Try again.", "लोड नहीं हुआ। दोबारा कोशिश करें।") }) {
        loadError.value = null
        val (list, off) = signIn.people()
        people.value = list; offline.value = off
    }

    fun login(p: Person, pin: String) {
        launchSafe(onError = { e -> error.value = (e as? PosError)?.msg; attempt.value++ }) {
            signIn.signIn(p, pin); error.value = null
        }
    }
}

/** Who is using this device: tap your name, enter your PIN. Works without internet on a counter. */
@Composable
fun LoginScreen(onLang: (Lang) -> Unit, vm: LoginViewModel = hiltViewModel()) {
    val people by vm.people.collectAsState()
    val offline by vm.offline.collectAsState()
    val loadError by vm.loadError.collectAsState()
    val error by vm.error.collectAsState()
    val attempt by vm.attempt.collectAsState()
    val busy by vm.busy.collectAsState()
    val reg by vm.registration.collectAsState()
    var selected by remember { mutableStateOf<Person?>(null) }
    val lang = LocalLang.current
    LaunchedEffect(Unit) { vm.load() }

    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Image(painterResource(R.drawable.dinex_logo), "DineX", Modifier.height(28.dp), contentScale = ContentScale.Fit)
                Spacer(Modifier.weight(1f))
                ChoiceRow(listOf(Lang.EN to "English", Lang.HI to "हिंदी"), lang, onLang)
            }
            // which outlet and device this is, on its own line so "No internet" never squeezes into a narrow column
            Row(Modifier.padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(reg?.outletName.orEmpty(), Modifier.weight(1f, fill = false), style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(" · " + reg?.label.orEmpty() + if (offline) " · " + tr(L("No internet", "इंटरनेट नहीं")) else "", style = MaterialTheme.typography.bodyMedium,
                    color = if (offline) TxColors.Danger else TxColors.Muted, maxLines = 1)
            }
        }
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            val wide = maxWidth > 700.dp
            val list: @Composable (Modifier) -> Unit = { m ->
                Column(m.padding(16.dp)) {
                    Text(tr(T.whoAreYou), style = MaterialTheme.typography.headlineSmall)
                    Spacer(Modifier.height(12.dp))
                    when {
                        loadError != null -> EmptyState(tr(loadError!!), action = { BigButton(tr(T.retry), { vm.load() }, kind = BtnKind.NEUTRAL) })
                        people == null -> Text("…")
                        people!!.isEmpty() -> EmptyState(tr(L("No staff can sign in here yet. Add staff in the website: People.", "अभी यहाँ कोई स्टाफ़ साइन इन नहीं कर सकता। वेबसाइट में स्टाफ़ जोड़ें: लोग।")),
                            action = { BigButton(tr(T.retry), { vm.load() }, kind = BtnKind.NEUTRAL) })
                        else -> LazyVerticalGrid(GridCells.Adaptive(150.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            items(people!!, key = { it.id }) { u -> PersonTile(u, u.id == selected?.id) { selected = u; vm.error.value = null } }
                        }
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
                        PinPad(u.pinLength, { vm.login(u, it) }, error = error?.get(lang), resetKey = "${u.id}-$attempt", enabled = !busy)
                        if (!wide) BigButton(tr(T.back), { selected = null }, Modifier.fillMaxWidth(), kind = BtnKind.NEUTRAL)
                    }
                }
            }
            if (wide) Row(Modifier.fillMaxSize()) { list(Modifier.weight(1.2f)); pad(Modifier.weight(1f)) }
            else if (selected == null) list(Modifier.fillMaxSize()) else pad(Modifier.fillMaxSize())
        }
        CopyrightLine()
    }
}

@Composable
private fun PersonTile(u: Person, selected: Boolean, onClick: () -> Unit) {
    val brand = LocalBrand.current
    Surface(
        onClick = onClick, shape = MaterialTheme.shapes.large,
        color = if (selected) brand.primarySoft else TxColors.Surface,
        border = BorderStroke(if (selected) 2.5.dp else 1.dp, if (selected) brand.primaryText else TxColors.Line),
    ) {
        Column(Modifier.fillMaxWidth().padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Box(Modifier.size(64.dp).clip(CircleShape).background(roleColor(u.role, brand)), contentAlignment = Alignment.Center) {
                Text(u.name.trim().take(1).uppercase(), style = MaterialTheme.typography.headlineMedium, color = if (u.role == Role.OWNER) brand.onPrimary else Color.White)
            }
            Spacer(Modifier.height(8.dp))
            Text(u.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, textAlign = TextAlign.Center)
            Text(tr(u.role.label()), style = MaterialTheme.typography.bodyMedium, color = TxColors.Muted)
        }
    }
}

private fun roleColor(r: Role, brand: com.tellex.pos.ui.theme.BrandColors) = when (r) { Role.OWNER -> brand.primary; Role.ADMIN -> TxColors.Info; Role.CASHIER -> TxColors.Pay; Role.WAITER -> TxColors.Running }
