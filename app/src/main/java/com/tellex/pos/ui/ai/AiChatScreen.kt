package com.tellex.pos.ui.ai

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.tellex.pos.core.BrandConfig
import com.tellex.pos.core.L
import com.tellex.pos.core.Lang
import com.tellex.pos.domain.Session
import com.tellex.pos.sync.cloud.AiAssistant
import com.tellex.pos.sync.cloud.CloudError
import com.tellex.pos.ui.LocalLang
import com.tellex.pos.ui.theme.TxColors
import com.tellex.pos.ui.tr
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import javax.inject.Inject

/** One line of the chat. Fields the stream updates are snapshot state so only that bubble recomposes. */
class ChatItem(val mine: Boolean, text: String = "") {
    var text by mutableStateOf(text)
    val steps = mutableStateListOf<Pair<String, StepState>>()
    val stepIds = mutableStateListOf<String>()
    var plan by mutableStateOf<List<Pair<String, Boolean>>>(emptyList())
    var error by mutableStateOf<String?>(null)
    var errorCode by mutableStateOf("")
    var streaming by mutableStateOf(false)
    var messageId by mutableStateOf<String?>(null)
    var rating by mutableStateOf(0)
}

enum class StepState { RUN, DONE, ERROR }

@HiltViewModel
class AiChatViewModel @Inject constructor(private val ai: AiAssistant, private val session: Session) : ViewModel() {
    private val json = Json { ignoreUnknownKeys = true }
    val items = mutableStateListOf<ChatItem>()
    var busy by mutableStateOf(false); private set
    private var conversationId: String? = null
    private var job: Job? = null
    val available = ai.available

    fun send(text: String, lang: Lang, context: Map<String, String>) {
        val q = text.trim()
        if (q.isEmpty() || busy) return
        items += ChatItem(true, q.take(2_000))
        val bot = ChatItem(false).also { it.streaming = true }
        items += bot
        busy = true
        job = viewModelScope.launch {
            var ended = false
            try {
                val req = ai.request(session.user.value, q.take(2_000), conversationId, if (lang == Lang.HI) "hi" else "en", context)
                ai.chat(req) { event, data -> withContext(Dispatchers.Main) { ended = apply(bot, event, data) || ended } }
                if (!ended) fail(bot, L("The answer was cut off. Please ask again.", "जवाब अधूरा रह गया। कृपया दोबारा पूछें।").get(lang), "CUT")
            } catch (e: CancellationException) {
                bot.streaming = false
                if (bot.text.isBlank()) { bot.error = L("Stopped.", "रोक दिया।").get(lang); bot.errorCode = "STOPPED" }
                throw e
            } catch (e: CloudError) {
                fail(bot, if (e.network) L("Could not reach Tellex Cloud. Check the internet connection.", "Tellex Cloud से संपर्क नहीं हो सका। इंटरनेट जाँचें।").get(lang) else e.message, e.code)
            } catch (e: Exception) {
                fail(bot, L("Something went wrong. Please try again.", "कुछ गड़बड़ हुई। दोबारा कोशिश करें।").get(lang), "APP")
            } finally {
                bot.streaming = false; busy = false
            }
        }
    }

    private fun fail(bot: ChatItem, msg: String, code: String) { bot.error = msg; bot.errorCode = code; bot.streaming = false }

    /** Applies one stream event; true once the answer has ended (done or error). */
    private fun apply(bot: ChatItem, event: String, data: String): Boolean {
        val d = runCatching { json.parseToJsonElement(data) as JsonObject }.getOrNull() ?: return false
        fun s(k: String) = (d[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
        when (event) {
            "start" -> s("conversationId")?.let { conversationId = it }
            "plan" -> bot.plan = (d["todos"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.map {
                ((it["text"] as? JsonPrimitive)?.content.orEmpty()) to ((it["done"] as? JsonPrimitive)?.booleanOrNull == true)
            }
            "tool" -> {
                val id = s("id") ?: s("label").orEmpty()
                val st = when (s("state")) { "done" -> StepState.DONE; "error" -> StepState.ERROR; else -> StepState.RUN }
                val i = bot.stepIds.indexOf(id)
                if (i >= 0) bot.steps[i] = s("label").orEmpty() to st else { bot.stepIds += id; bot.steps += s("label").orEmpty() to st }
            }
            "delta" -> bot.text += s("text").orEmpty()
            "done" -> { bot.messageId = s("messageId"); bot.streaming = false; return true }
            "error" -> { fail(bot, s("message") ?: "Something went wrong.", s("code").orEmpty()); return true }
        }
        return false
    }

    fun stop() { job?.cancel() }

    fun newChat() { stop(); items.clear(); conversationId = null }

    fun rate(item: ChatItem, v: Int) {
        val id = item.messageId ?: return
        if (item.rating == v) return
        item.rating = v
        viewModelScope.launch { runCatching { ai.feedback(id, v) }.onFailure { if (it is CancellationException) throw it; item.rating = 0 } }
    }
}

/**
 * The assistant as a panel on the right (full screen on a phone). Opened from the dashboard; the chat keeps its
 * conversation while the dashboard stays open.
 */
@Composable
fun AiChatPanel(onClose: () -> Unit, context: Map<String, String>, vm: AiChatViewModel = hiltViewModel()) {
    val lang = LocalLang.current
    val ctx = LocalContext.current
    var input by rememberSaveable { mutableStateOf("") }
    val list = rememberLazyListState()
    val last = vm.items.lastOrNull()
    LaunchedEffect(vm.items.size, last?.text?.length, last?.steps?.size) { if (vm.items.isNotEmpty()) list.animateScrollToItem(vm.items.size - 1) }

    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.CenterEnd) {
            // the dimmed area closes the panel; the panel itself (a Surface on top) keeps its own taps
            Box(Modifier.fillMaxSize().background(Color(0x660B1F4B)).clickable(onClick = onClose))
            Surface(Modifier.fillMaxHeight().widthIn(max = 520.dp).fillMaxWidth().imePadding(), color = TxColors.Paper) {
                Column(Modifier.fillMaxSize()) {
                    Row(Modifier.fillMaxWidth().background(Brush.horizontalGradient(listOf(TxColors.BrandDark, Color(0xFF1E40AF), Color(0xFF2563EB)))).padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text("✦", color = Color.White, style = MaterialTheme.typography.titleLarge)
                        Spacer(Modifier.size(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text("Tellex AI", color = Color.White, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                            Text(tr(L("Answers from your synced sales data", "आपके सिंक किए गए बिक्री डेटा से जवाब")), color = Color.White.copy(alpha = 0.8f), style = MaterialTheme.typography.bodySmall)
                        }
                        if (vm.items.isNotEmpty()) TextButton({ vm.newChat() }) { Text(tr(L("New chat", "नई चैट")), color = Color.White) }
                        IconButton(onClose) { Icon(Icons.Default.Close, tr(L("Close", "बंद करें")), tint = Color.White) }
                    }
                    LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = list, contentPadding = androidx.compose.foundation.layout.PaddingValues(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        if (vm.items.isEmpty()) item { Welcome { vm.send(it, lang, context) } }
                        items(vm.items) { item -> if (item.mine) Mine(item.text) else Bot(item, onRate = { vm.rate(item, it) }, onSupport = {
                            val uri = Uri.parse("https://wa.me/${BrandConfig.ACCOUNT_MANAGER_WHATSAPP}?text=" + Uri.encode("Help needed with Tellex POS"))
                            try { ctx.startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: ActivityNotFoundException) {}
                        }) }
                    }
                    Row(Modifier.fillMaxWidth().background(TxColors.Surface).padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(input, { if (it.length <= 2_000) input = it }, Modifier.weight(1f), maxLines = 4,
                            placeholder = { Text(tr(L("Ask about sales, cash, items…", "बिक्री, कैश, आइटम के बारे में पूछें…"))) }, shape = RoundedCornerShape(14.dp))
                        Spacer(Modifier.size(8.dp))
                        if (vm.busy) IconButton({ vm.stop() }) { Icon(Icons.Default.Stop, tr(L("Stop", "रोकें")), tint = TxColors.Danger) }
                        else IconButton({ vm.send(input, lang, context); input = "" }, enabled = input.isNotBlank()) {
                            Icon(Icons.AutoMirrored.Filled.Send, tr(L("Send", "भेजें")), tint = if (input.isNotBlank()) TxColors.Brand else TxColors.Muted)
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Welcome(onAsk: (String) -> Unit) {
    val qs = listOf(
        L("How were today's sales?", "आज की बिक्री कैसी रही?"),
        L("Top 5 items this week", "इस हफ्ते के टॉप 5 आइटम"),
        L("How much cash should be in the drawer?", "दराज़ में कितना कैश होना चाहिए?"),
        L("Compare this week with last week", "इस हफ्ते की पिछले हफ्ते से तुलना करें"),
        L("How do I connect a kitchen TV?", "किचन TV कैसे जोड़ें?"),
    )
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(tr(L("Ask me about your sales, cash, items or how to use Tellex POS.", "मुझसे अपनी बिक्री, कैश, आइटम या Tellex POS चलाने के बारे में पूछें।")), color = TxColors.Muted)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            qs.forEach { q ->
                val t = tr(q)
                Text(t, Modifier.clip(RoundedCornerShape(14.dp)).background(TxColors.BrandSoft).clickable { onAsk(t) }.padding(horizontal = 12.dp, vertical = 8.dp), color = TxColors.Brand, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

@Composable
private fun Mine(text: String) {
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
        Text(text, Modifier.widthIn(max = 380.dp).background(TxColors.Brand, RoundedCornerShape(16.dp, 16.dp, 4.dp, 16.dp)).padding(horizontal = 14.dp, vertical = 10.dp), color = Color.White)
    }
}

@Composable
private fun Bot(item: ChatItem, onRate: (Int) -> Unit, onSupport: () -> Unit) {
    Column(Modifier.fillMaxWidth().background(TxColors.Surface, RoundedCornerShape(4.dp, 16.dp, 16.dp, 16.dp)).border(1.dp, TxColors.Line, RoundedCornerShape(4.dp, 16.dp, 16.dp, 16.dp)).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (item.plan.isNotEmpty()) Column(Modifier.fillMaxWidth().background(TxColors.BrandSoft, RoundedCornerShape(10.dp)).padding(10.dp)) {
            item.plan.forEachIndexed { i, (t, done) -> Text("${if (done) "✓" else "${i + 1}."} $t", style = MaterialTheme.typography.bodySmall, color = if (done) TxColors.Muted else TxColors.Ink) }
        }
        item.steps.forEach { (label, st) ->
            Text((when (st) { StepState.DONE -> "✓ "; StepState.ERROR -> "! "; StepState.RUN -> "… " }) + label, style = MaterialTheme.typography.bodySmall,
                color = when (st) { StepState.DONE -> TxColors.Pay; StepState.ERROR -> TxColors.Danger; StepState.RUN -> TxColors.Muted })
        }
        if (item.text.isNotBlank()) Text(markdown(item.text), color = TxColors.Ink, style = MaterialTheme.typography.bodyLarge)
        else if (item.streaming) Typing()
        item.error?.let { e ->
            Text(e, color = if (item.errorCode == "STOPPED") TxColors.Muted else TxColors.Danger, style = MaterialTheme.typography.bodyMedium)
            if (item.errorCode !in setOf("STOPPED", "CUT", "NETWORK", "TOO_MANY")) TextButton(onSupport) { Text(tr(L("Contact Account Manager", "अकाउंट मैनेजर से संपर्क करें"))) }
        }
        if (item.messageId != null) Row(verticalAlignment = Alignment.CenterVertically) {
            Text(tr(L("Helpful?", "मददगार?")), style = MaterialTheme.typography.bodySmall, color = TxColors.Muted)
            TextButton({ onRate(1) }, Modifier.semantics { contentDescription = "Helpful" }) { Text("👍", Modifier.alpha(if (item.rating == -1) 0.35f else 1f)) }
            TextButton({ onRate(-1) }, Modifier.semantics { contentDescription = "Not helpful" }) { Text("👎", Modifier.alpha(if (item.rating == 1) 0.35f else 1f)) }
        }
    }
}

@Composable
private fun Typing() {
    val a by rememberInfiniteTransition(label = "typing").animateFloat(0.3f, 1f, infiniteRepeatable(tween(600), RepeatMode.Reverse), label = "a")
    Text("● ● ●", Modifier.alpha(a), color = TxColors.Brand)
}

/** Safe, small markdown: **bold**, `code`, "- " bullets and simple | tables (shown as aligned text). No links or HTML. */
internal fun markdown(raw: String): AnnotatedString = buildAnnotatedString {
    val lines = raw.replace("\r", "").lines().filterNot { it.trim().matches(Regex("^\\|?\\s*:?-{2,}.*")) }
    lines.forEachIndexed { n, line0 ->
        var line = line0
        val t = line.trimStart()
        when {
            t.startsWith("- ") || t.startsWith("* ") -> line = "•  " + t.drop(2)
            t.startsWith("#") -> line = t.trimStart('#').trim()
            t.startsWith("|") -> line = t.trim('|').split('|').joinToString("   ") { it.trim() }
        }
        val heading = t.startsWith("#")
        if (heading) pushStyle(SpanStyle(fontWeight = FontWeight.SemiBold))
        var i = 0
        while (i < line.length) {
            when {
                line.startsWith("**", i) && line.indexOf("**", i + 2) > i + 2 -> {
                    val end = line.indexOf("**", i + 2)
                    withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) { append(line.substring(i + 2, end)) }
                    i = end + 2
                }
                line[i] == '`' && line.indexOf('`', i + 1) > i + 1 -> {
                    val end = line.indexOf('`', i + 1)
                    withStyle(SpanStyle(fontFamily = FontFamily.Monospace, background = TxColors.BrandSoft)) { append(line.substring(i + 1, end)) }
                    i = end + 1
                }
                else -> { append(line[i]); i++ }
            }
        }
        if (heading) pop()
        if (n < lines.lastIndex) append('\n')
    }
}
