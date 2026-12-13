package com.tellex.pos.ui.counter

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AssistChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.viewModelScope
import com.tellex.pos.cloudproto.AiChatReq
import com.tellex.pos.cloudproto.AiFeedbackReq
import com.tellex.pos.core.L
import com.tellex.pos.core.Lang
import com.tellex.pos.core.PosError
import com.tellex.pos.net.Cloud
import com.tellex.pos.net.wireJson
import com.tellex.pos.pos.StaffSession
import com.tellex.pos.ui.AppEvents
import com.tellex.pos.ui.BaseViewModel
import com.tellex.pos.ui.components.BigButton
import com.tellex.pos.ui.components.BtnKind
import com.tellex.pos.ui.theme.LocalBrand
import com.tellex.pos.ui.theme.TxColors
import com.tellex.pos.ui.tr
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import javax.inject.Inject

/** One question and its streamed answer. */
data class AiTurn(
    val id: Long, val question: String, val text: String = "", val steps: List<Pair<String, String>> = emptyList(),
    val state: State = State.ASKING, val error: L? = null, val messageId: String? = null, val rated: Int = 0,
) { enum class State { ASKING, DONE, ERROR, STOPPED } }

@HiltViewModel
class AskAiViewModel @Inject constructor(private val cloud: Cloud, private val session: StaffSession, events: AppEvents) : BaseViewModel(events) {
    val turns = MutableStateFlow<List<AiTurn>>(emptyList())
    private var conversation: String? = null
    private var job: Job? = null
    val asking get() = turns.value.any { it.state == AiTurn.State.ASKING }

    private fun update(id: Long, f: (AiTurn) -> AiTurn) { turns.value = turns.value.map { if (it.id == id) f(it) else it } }
    private fun JsonObject.s(k: String) = (this[k] as? JsonPrimitive)?.contentOrNull

    fun ask(question: String) {
        val q = question.trim().take(2000)
        if (q.isEmpty() || asking) return
        val id = System.nanoTime()
        turns.value = turns.value + AiTurn(id, q)
        val body = wireJson.encodeToString(AiChatReq.serializer(), AiChatReq(conversation, q, if (session.lang.value == Lang.HI) "hi" else "en", mapOf("surface" to "counter app")))
        job = viewModelScope.launch {
            var ended = false
            try {
                cloud.stream("/v1/pos/ai/chat", body) { ev, d ->
                    when (ev) {
                        "start" -> d.s("conversationId")?.let { conversation = it }
                        "delta" -> update(id) { it.copy(text = it.text + (d.s("text") ?: "")) }
                        "tool" -> update(id) { t ->
                            val key = d.s("id") ?: d.s("label").orEmpty(); val step = key to ((when (d.s("state")) { "done" -> "✓ "; "error" -> "! "; else -> "… " }) + d.s("label").orEmpty())
                            t.copy(steps = if (t.steps.any { it.first == key }) t.steps.map { if (it.first == key) step else it } else t.steps + step)
                        }
                        "done" -> { ended = true; update(id) { it.copy(state = AiTurn.State.DONE, messageId = d.s("messageId")) } }
                        "error" -> {
                            ended = true
                            val stopped = d.s("code") == "STOPPED"
                            update(id) { it.copy(state = if (stopped) AiTurn.State.STOPPED else AiTurn.State.ERROR,
                                error = if (stopped) null else L(d.s("message") ?: "Something went wrong. Please try again.", d.s("message") ?: "कुछ गड़बड़ हुई। फिर कोशिश करें।")) }
                        }
                    }
                }
                if (!ended) update(id) { if (it.text.isNotEmpty()) it.copy(state = AiTurn.State.DONE) else it.copy(state = AiTurn.State.ERROR, error = L("No answer came back. Please try again.", "जवाब नहीं आया। फिर कोशिश करें।")) }
            } catch (e: CancellationException) {
                update(id) { it.copy(state = AiTurn.State.STOPPED) }; throw e
            } catch (e: PosError) {
                update(id) { it.copy(state = AiTurn.State.ERROR, error = e.msg) }
            } catch (e: Exception) {
                update(id) { it.copy(state = AiTurn.State.ERROR, error = L("Could not reach the assistant. Check the internet.", "सहायक से संपर्क नहीं हुआ। इंटरनेट देखें।")) }
            }
        }
    }

    fun stop() { job?.cancel(); job = null }
    fun newChat() { stop(); conversation = null; turns.value = emptyList() }

    fun rate(t: AiTurn, rating: Int) {
        val id = t.messageId ?: return
        if (t.rated != 0) return
        update(t.id) { it.copy(rated = rating) }
        viewModelScope.launch { runCatching { cloud.postOk("/v1/pos/ai/feedback", AiFeedbackReq(id, rating)) } }
    }

    override fun onCleared() { stop(); super.onCleared() }
}

private val SUGGEST = listOf(
    L("How are sales today?", "आज की बिक्री कैसी है?"),
    L("Which items sold most this week?", "इस हफ़्ते कौन से आइटम सबसे ज़्यादा बिके?"),
    L("Which KOTs are late?", "कौन से KOT देर से हैं?"),
    L("How do I add a kitchen screen?", "किचन स्क्रीन कैसे जोड़ें?"),
)

/** Ask AI in the counter app: the same assistant as the website, for the staff member signed in here. */
@Composable
fun AskAiTab(vm: AskAiViewModel = hiltViewModel()) {
    val turns by vm.turns.collectAsState()
    var input by remember { mutableStateOf("") }
    val list = rememberLazyListState()
    val asking = turns.any { it.state == AiTurn.State.ASKING }
    LaunchedEffect(turns.size, turns.lastOrNull()?.text?.length) { if (turns.isNotEmpty()) list.animateScrollToItem(turns.size - 1) }
    Column(Modifier.fillMaxSize()) {
        LazyColumn(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 16.dp), state = list, verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (turns.isEmpty()) item {
                Column(Modifier.padding(vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(tr(L("Ask about sales, bills, items, cash or the kitchen, or how to do something in DineX. Hindi, English or Hinglish.",
                        "बिक्री, बिल, आइटम, कैश या किचन के बारे में पूछें, या डाइनएक्स में कोई काम कैसे करें। हिंदी, English या Hinglish।")), color = TxColors.Muted)
                    SUGGEST.forEach { s -> val q = tr(s); AssistChip(onClick = { vm.ask(q) }, label = { Text(q) }) }
                }
            }
            items(turns, key = { it.id }) { t -> TurnView(t) { r -> vm.rate(t, r) } }
        }
        Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(input, { input = it.take(2000) }, Modifier.weight(1f), placeholder = { Text(tr(L("Type your question", "अपना सवाल लिखें"))) }, maxLines = 4)
            if (asking) BigButton(tr(L("Stop", "रोकें")), { vm.stop() }, kind = BtnKind.NEUTRAL)
            else BigButton(tr(L("Send", "भेजें")), { vm.ask(input); input = "" }, enabled = input.isNotBlank())
        }
        if (turns.isNotEmpty() && !asking) TextButton({ vm.newChat() }, Modifier.align(Alignment.End).padding(end = 12.dp)) { Text(tr(L("New chat", "नई चैट"))) }
    }
}

@Composable
private fun TurnView(t: AiTurn, rate: (Int) -> Unit) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
            Text(t.question, color = LocalBrand.current.onPrimary, modifier = Modifier.widthIn(max = 560.dp).clip(RoundedCornerShape(12.dp)).background(LocalBrand.current.primary).padding(10.dp))
        }
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.surfaceVariant).padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (t.steps.isNotEmpty()) Text(t.steps.joinToString("   ") { it.second }, color = TxColors.Muted, style = MaterialTheme.typography.bodySmall)
            if (t.text.isNotEmpty()) AiMarkdown(t.text)
            else if (t.state == AiTurn.State.ASKING) Text("…", color = TxColors.Muted)
            if (t.state == AiTurn.State.STOPPED) Text(tr(L("Stopped.", "रोक दिया।")), color = TxColors.Muted)
            t.error?.let { Text(tr(it), color = TxColors.Danger) }
            if (t.state == AiTurn.State.DONE && t.messageId != null) Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton({ rate(1) }, enabled = t.rated == 0) { Text(if (t.rated == 1) "👍 ✓" else "👍") }
                TextButton({ rate(-1) }, enabled = t.rated == 0) { Text(if (t.rated == -1) "👎 ✓" else "👎") }
            }
        }
    }
}

// ---------------------------------------------------------------- a small Markdown subset (bold, lists, tables), as plain text styles

private fun inline(s: String): AnnotatedString = buildAnnotatedString {
    var i = 0
    val re = Regex("\\*\\*([^*]+)\\*\\*|`([^`]+)`")
    for (m in re.findAll(s)) {
        append(s.substring(i, m.range.first))
        withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(m.groupValues[1].ifEmpty { m.groupValues[2] }) }
        i = m.range.last + 1
    }
    append(s.substring(i))
}

private fun cells(line: String) = line.trim().removePrefix("|").removeSuffix("|").split('|').map { it.trim() }

@Composable
fun AiMarkdown(text: String) {
    val lines = text.replace("\r", "").split('\n')
    var i = 0
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        while (i < lines.size) {
            val line = lines[i]
            val isRow = { l: String -> Regex("^\\s*\\|.*\\|\\s*$").matches(l) }
            if (isRow(line) && i + 1 < lines.size && Regex("^\\s*\\|[\\s:|-]+\\|\\s*$").matches(lines[i + 1])) {
                val head = cells(line); val rows = ArrayList<List<String>>(); i += 2
                while (i < lines.size && isRow(lines[i])) { rows += cells(lines[i]); i++ }
                Column(Modifier.horizontalScroll(rememberScrollState())) {
                    (listOf(head) + rows).forEachIndexed { n, r ->
                        Row {
                            r.forEach { c ->
                                val num = c.isNotBlank() && Regex("^[-+]?[₹\\d,.\\s%]+$").matches(c)
                                Text(inline(c), Modifier.widthIn(min = 90.dp, max = 220.dp).padding(horizontal = 6.dp, vertical = 2.dp),
                                    fontWeight = if (n == 0) FontWeight.Bold else null, textAlign = if (num) TextAlign.End else TextAlign.Start)
                            }
                        }
                    }
                }
                continue
            }
            val bullet = Regex("^\\s*[-*•]\\s+(.*)$").find(line)
            val numbered = Regex("^\\s*(\\d+)[.)]\\s+(.*)$").find(line)
            val heading = Regex("^\\s*#{1,4}\\s+(.*)$").find(line)
            when {
                bullet != null -> Text(AnnotatedString("•  ") + inline(bullet.groupValues[1]), Modifier.padding(start = 8.dp))
                numbered != null -> Text(AnnotatedString("${numbered.groupValues[1]}.  ") + inline(numbered.groupValues[2]), Modifier.padding(start = 8.dp))
                heading != null -> Text(inline(heading.groupValues[1]), fontWeight = FontWeight.Bold)
                line.isNotBlank() -> Text(inline(line))
            }
            i++
        }
    }
}
