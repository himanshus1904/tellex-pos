package com.tellex.pos.ui.components

import android.view.HapticFeedbackConstants
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Backspace
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.draw.clip
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.tellex.pos.core.L
import com.tellex.pos.core.PosError
import com.tellex.pos.pos.Person
import com.tellex.pos.core.label
import com.tellex.pos.ui.ApprovalController
import com.tellex.pos.ui.LocalLang
import com.tellex.pos.ui.T
import com.tellex.pos.ui.theme.TxColors
import com.tellex.pos.ui.tr
import kotlinx.coroutines.launch

/** Big numeric keypad with dots. Calls [onComplete] once [length] digits are entered. */
@Composable
fun PinPad(length: Int, onComplete: (String) -> Unit, modifier: Modifier = Modifier, error: String? = null, resetKey: Any? = null, enabled: Boolean = true) {
    var pin by remember(resetKey) { mutableStateOf("") }
    val view = LocalView.current
    Column(modifier.widthIn(max = 360.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            repeat(length) { i ->
                Box(Modifier.size(20.dp).clip(CircleShape).background(if (i < pin.length) TxColors.Ink else TxColors.Surface).border(2.dp, TxColors.Ink, CircleShape))
            }
        }
        Spacer(Modifier.height(10.dp))
        Text(error ?: " ", color = TxColors.Danger, style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center, modifier = Modifier.height(48.dp))
        val keys = listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "C", "0", "⌫")
        keys.chunked(3).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.padding(vertical = 6.dp)) {
                row.forEach { k ->
                    Surface(
                        onClick = {
                            if (!enabled) return@Surface
                            view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                            when (k) {
                                "C" -> pin = ""
                                "⌫" -> pin = pin.dropLast(1)
                                else -> if (pin.length < length) {
                                    pin += k
                                    if (pin.length == length) { val p = pin; pin = ""; onComplete(p) }
                                }
                            }
                        },
                        modifier = Modifier.size(84.dp),
                        shape = CircleShape,
                        color = if (k == "C" || k == "⌫") TxColors.Paper else TxColors.Surface,
                        border = BorderStroke(1.5.dp, TxColors.Line),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            if (k == "⌫") Icon(Icons.AutoMirrored.Filled.Backspace, "delete", Modifier.size(30.dp))
                            else Text(k, style = MaterialTheme.typography.headlineMedium)
                        }
                    }
                }
            }
        }
    }
}

/** Manager override dialog: pick an approver, they enter their PIN. */
/** Manager approval: pick an approver, they enter their PIN (checked by the cloud, or on this counter when offline). */
@Composable
fun ApprovalDialog(controller: ApprovalController) {
    val req = controller.request.collectAsState().value ?: return
    val lang = LocalLang.current
    var approvers by remember(req) { mutableStateOf<List<Person>?>(null) }
    var loadError by remember(req) { mutableStateOf<String?>(null) }
    var chosen by remember(req) { mutableStateOf<Person?>(null) }
    var error by remember(req) { mutableStateOf<String?>(null) }
    var attempt by remember(req) { mutableStateOf(0) }
    var checking by remember(req) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(req) {
        try { approvers = controller.approvers(req.perm); if (approvers?.size == 1) chosen = approvers!!.first() }
        catch (e: PosError) { loadError = e.msg.get(lang) }
        catch (e: Exception) { loadError = L("Could not load the list. Try again.", "सूची नहीं खुली। दोबारा कोशिश करें।").get(lang) }
    }
    AlertDialog(
        onDismissRequest = { controller.dismiss() },
        title = { Column { Text(tr(T.managerApproval), style = MaterialTheme.typography.titleLarge); Text(tr(req.perm.label), style = MaterialTheme.typography.bodyLarge, color = TxColors.Muted) } },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally) {
                val list = approvers
                when {
                    loadError != null -> Text(loadError!!, color = TxColors.Danger)
                    list == null -> Text("…")
                    list.isEmpty() -> Text(tr(T.noApprovers), color = TxColors.Danger)
                    chosen == null -> {
                        Text(tr(T.approverPick), style = MaterialTheme.typography.titleMedium)
                        Spacer(Modifier.height(8.dp))
                        list.forEach { u -> ListRow(u.name, tr(u.role.label()), Modifier.padding(vertical = 4.dp), onClick = { chosen = u }) }
                    }
                    else -> {
                        val who = chosen!!
                        Text("${who.name} — ${tr(T.enterPin)}", style = MaterialTheme.typography.titleMedium)
                        Spacer(Modifier.height(8.dp))
                        PinPad(
                            length = who.pinLength, error = error, resetKey = attempt, enabled = !checking,
                            onComplete = { pin ->
                                checking = true
                                scope.launch {
                                    try { controller.complete(controller.approve(who, pin, req.perm)) }
                                    catch (e: PosError) { error = e.msg.get(lang); attempt++ }
                                    catch (e: Exception) { error = L("Could not verify. Try again.", "जाँच नहीं हो पाई। दोबारा कोशिश करें।").get(lang); attempt++ }
                                    finally { checking = false }
                                }
                            },
                        )
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { BigButton(tr(T.cancel), { controller.dismiss() }, kind = BtnKind.NEUTRAL, height = 52.dp) },
    )
}
