package com.tellex.cloud.ai

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.future.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.slf4j.LoggerFactory
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/**
 * Gemini through its REST API (`models/{model}:streamGenerateContent?alt=sse`), with manual function calling.
 *
 * Model turns are kept exactly as streamed, part by part, so thought signatures go back unchanged inside their
 * original part (Gemini rejects function-call turns whose signature is missing). Text parts are only joined when
 * neither carries a signature. The key travels in the `x-goog-api-key` header, never in the URL.
 */
class GeminiProvider(
    private val apiKey: String,
    private val model: String,
    private val fastModel: String,
    private val baseUrl: String = "https://generativelanguage.googleapis.com/v1beta",
    private val maxOutputTokens: Int = 4096,
) : LlmProvider {
    override val name = "gemini"
    private val log = LoggerFactory.getLogger("ai.gemini")
    private val http: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()
    private val json = Json { ignoreUnknownKeys = true }

    override fun open(tier: Tier, system: String, history: List<ChatMessage>, tools: List<ToolSpec>): LlmSession =
        Session(if (tier == Tier.FAST) fastModel else model, system, history, tools)

    private inner class Session(val modelId: String, val system: String, history: List<ChatMessage>, val tools: List<ToolSpec>) : LlmSession {
        val contents = ArrayList<JsonObject>()
        private var lastCalls: List<ToolCall> = emptyList()
        private var callSeq = 0

        init {
            // Gemini wants user/model turns; join neighbours with the same role.
            for (m in history) add(if (m.role == ChatMessage.Role.USER) "user" else "model", m.text)
        }

        private fun add(role: String, text: String) {
            val prev = contents.lastOrNull()
            if (prev != null && prev["role"]?.jsonPrimitive?.content == role && prev["parts"]!!.jsonArray.all { it.jsonObject.keys == setOf("text") }) {
                val joined = prev["parts"]!!.jsonArray.joinToString("\n\n") { it.jsonObject["text"]!!.jsonPrimitive.content } + "\n\n" + text
                contents[contents.size - 1] = content(role, listOf(buildJsonObject { put("text", joined) }))
            } else contents += content(role, listOf(buildJsonObject { put("text", text) }))
        }

        override fun user(text: String) = add("user", text)

        override fun toolResults(results: List<Pair<ToolCall, JsonObject>>) {
            require(results.map { it.first.id } == lastCalls.map { it.id }) { "tool results must answer the last calls in order" }
            contents += content("user", results.map { (call, result) ->
                buildJsonObject {
                    putJsonObject("functionResponse") {
                        if (!call.id.startsWith(LOCAL_ID)) put("id", call.id)
                        put("name", call.name)
                        put("response", result)
                    }
                }
            })
            lastCalls = emptyList()
        }

        override suspend fun step(allowTools: Boolean, onText: suspend (String) -> Unit): LlmTurn {
            val body = request(allowTools).toString()
            var attempt = 0
            while (true) {
                var emitted = false
                try {
                    return stream(body) { t -> emitted = true; onText(t) }
                } catch (e: LlmException) {
                    if (!e.retryable || emitted || attempt >= 2) throw e
                } catch (e: IOException) {
                    if (emitted || attempt >= 2) throw LlmException("The assistant lost its connection. Please try again.")
                }
                attempt++
                delay(if (attempt == 1) 1_500 else 4_000)
            }
        }

        private fun request(allowTools: Boolean): JsonObject = buildJsonObject {
            putJsonObject("systemInstruction") { putJsonArray("parts") { add(buildJsonObject { put("text", system) }) } }
            put("contents", JsonArray(contents))
            if (tools.isNotEmpty()) {
                putJsonArray("tools") {
                    add(buildJsonObject {
                        putJsonArray("functionDeclarations") {
                            tools.forEach { t -> add(buildJsonObject { put("name", t.name); put("description", t.description); put("parameters", t.parameters) }) }
                        }
                    })
                }
                putJsonObject("toolConfig") { putJsonObject("functionCallingConfig") { put("mode", if (allowTools) "AUTO" else "NONE") } }
            }
            putJsonObject("generationConfig") { put("maxOutputTokens", maxOutputTokens) }
        }

        /** One streamed call. Appends the model turn to [contents] only when the stream completed. */
        private suspend fun stream(body: String, onText: suspend (String) -> Unit): LlmTurn {
            val req = HttpRequest.newBuilder(URI.create("$baseUrl/models/$modelId:streamGenerateContent?alt=sse"))
                .timeout(Duration.ofSeconds(60))
                .header("Content-Type", "application/json")
                .header("x-goog-api-key", apiKey)
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build()
            // sendAsync + await: cancelling the question cancels the request while waiting for the first byte
            val resp = try { http.sendAsync(req, HttpResponse.BodyHandlers.ofInputStream()).await() }
                catch (e: java.net.http.HttpTimeoutException) { throw LlmException("The assistant took too long to respond. Please try again.") }
                catch (e: java.util.concurrent.CompletionException) {
                    if (e.cause is java.net.http.HttpTimeoutException) throw LlmException("The assistant took too long to respond. Please try again.")
                    throw (e.cause as? java.io.IOException) ?: e
                }
            val input: InputStream = resp.body()
            // A blocked read ignores cancellation; closing the stream is what unblocks it when the user presses Stop or leaves.
            val reg = CoroutineScope(currentCoroutineContext()).launch(Dispatchers.IO) { try { awaitCancellation() } finally { runCatching { input.close() } } }
            try {
                if (resp.statusCode() != 200) {
                    val err = withContext(Dispatchers.IO) { input.readNBytes(4096).decodeToString() }
                    throw failure(resp.statusCode(), err)
                }
                val parts = ArrayList<JsonObject>()
                val text = StringBuilder()
                var finish = ""
                var usage = Usage()
                var blocked: String? = null
                withContext(Dispatchers.IO) {
                    input.bufferedReader(Charsets.UTF_8).useLines { lines ->
                        for (line in lines) {
                            if (!line.startsWith("data:")) continue
                            val payload = line.removePrefix("data:").trim()
                            if (payload.isEmpty()) continue
                            val chunk = runCatching { json.parseToJsonElement(payload).jsonObject }.getOrNull() ?: continue
                            chunk["error"]?.let { throw failure(500, it.toString()) }
                            (chunk["promptFeedback"] as? JsonObject)?.get("blockReason")?.jsonPrimitive?.contentOrNull?.let { blocked = it }
                            (chunk["usageMetadata"] as? JsonObject)?.let { u ->
                                fun n(k: String) = (u[k] as? JsonPrimitive)?.longOrNull ?: 0L
                                usage = Usage(n("promptTokenCount"), n("candidatesTokenCount") + n("thoughtsTokenCount"))
                            }
                            val cand = (chunk["candidates"] as? JsonArray)?.firstOrNull() as? JsonObject ?: continue
                            (cand["finishReason"] as? JsonPrimitive)?.contentOrNull?.let { finish = it }
                            val cparts = ((cand["content"] as? JsonObject)?.get("parts") as? JsonArray) ?: continue
                            for (p in cparts) {
                                val part = p as? JsonObject ?: continue
                                merge(parts, part)
                                val isThought = (part["thought"] as? JsonPrimitive)?.booleanOrNull == true
                                val t = (part["text"] as? JsonPrimitive)?.contentOrNull
                                if (!isThought && !t.isNullOrEmpty()) { text.append(t); onText(t) }
                            }
                        }
                    }
                }
                blocked?.let { throw LlmException("I can't help with that request.", "AI_BLOCKED", retryable = false) }
                if (finish in BLOCKED) throw LlmException("I can't help with that request.", "AI_BLOCKED", retryable = false)
                if (finish.isEmpty() && parts.isEmpty()) throw LlmException("No answer came back from the assistant. Please try again.")
                val calls = parts.mapNotNull { it["functionCall"] as? JsonObject }.map { fc ->
                    ToolCall(
                        id = (fc["id"] as? JsonPrimitive)?.contentOrNull ?: "$LOCAL_ID${++callSeq}",
                        name = fc["name"]?.jsonPrimitive?.content.orEmpty(),
                        args = fc["args"] as? JsonObject ?: JsonObject(emptyMap()),
                    )
                }
                if (parts.isNotEmpty()) contents += content("model", parts)
                lastCalls = calls
                return LlmTurn(text.toString(), calls, usage, finish.ifEmpty { "STOP" })
            } finally {
                reg.cancel()
                runCatching { input.close() }
            }
        }
    }

    private fun failure(status: Int, body: String): LlmException {
        val msg = runCatching { json.parseToJsonElement(body).jsonObject["error"]?.jsonObject?.get("message")?.jsonPrimitive?.content }.getOrNull() ?: body
        log.warn("gemini HTTP $status: ${msg.take(300)}")
        return when (status) {
            400 -> LlmException("The assistant could not handle that request. Please rephrase and try again.", "AI_BAD_REQUEST", retryable = false)
            401, 403 -> LlmException("The assistant is not set up correctly. Please contact your Account Manager.", "AI_CONFIG", retryable = false)
            404 -> LlmException("The assistant is not set up correctly. Please contact your Account Manager.", "AI_CONFIG", retryable = false)
            429 -> LlmException("The assistant is busy right now. Please try again in a minute.", "AI_BUSY")
            else -> LlmException("The assistant is not available right now. Please try again.")
        }
    }

    companion object {
        private const val LOCAL_ID = "tlx-"
        private val BLOCKED = setOf("SAFETY", "PROHIBITED_CONTENT", "BLOCKLIST", "SPII", "RECITATION")

        private fun content(role: String, parts: List<JsonObject>) = buildJsonObject { put("role", role); put("parts", JsonArray(parts)) }

        /**
         * Adds a streamed part to the turn. Plain text joins the previous plain text; a part with a signature,
         * a thought or a function call always stands alone (signatures must stay in their original part).
         */
        internal fun merge(parts: MutableList<JsonObject>, part: JsonObject) {
            val prev = parts.lastOrNull()
            fun plain(p: JsonObject) = p.keys == setOf("text")
            if (prev != null && plain(prev) && plain(part)) {
                parts[parts.size - 1] = buildJsonObject { put("text", prev["text"]!!.jsonPrimitive.content + part["text"]!!.jsonPrimitive.content) }
            } else parts += part
        }
    }
}
