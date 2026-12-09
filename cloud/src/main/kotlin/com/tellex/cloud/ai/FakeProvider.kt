package com.tellex.cloud.ai

import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A scripted model for tests and offline demos (TELLEX_AI_PROVIDER=fake, never in production).
 * Each [step] lambda sees what the session has so far and returns the model's next move.
 */
class FakeProvider(private val script: (FakeSessionView) -> FakeMove) : LlmProvider {
    override val name = "fake"
    /** Every session opened, for assertions. */
    val sessions = CopyOnWriteArrayList<FakeSessionView>()

    override fun open(tier: Tier, system: String, history: List<ChatMessage>, tools: List<ToolSpec>): LlmSession {
        val view = FakeSessionView(tier, system, history, tools)
        sessions += view
        return object : LlmSession {
            override fun user(text: String) { view.users += text }
            override suspend fun step(allowTools: Boolean, onText: suspend (String) -> Unit): LlmTurn {
                view.steps++
                view.allowTools += allowTools
                val m = script(view)
                if (m.delayMs > 0) delay(m.delayMs)
                m.fail?.let { throw it }
                // stream in small pieces, like the real thing
                m.text.chunked(12).forEach { onText(it) }
                val calls = if (allowTools) m.calls.mapIndexed { i, (n, a) -> ToolCall("f${view.steps}-$i", n, a) } else emptyList()
                view.lastCalls = calls
                return LlmTurn(m.text, calls, Usage(100, 20 + m.text.length / 4L))
            }
            override fun toolResults(results: List<Pair<ToolCall, JsonObject>>) {
                require(results.map { it.first.id } == view.lastCalls.map { it.id }) { "results must answer the last calls in order" }
                view.results += results.map { it.first.name to it.second }
            }
        }
    }
}

class FakeSessionView(val tier: Tier, val system: String, val history: List<ChatMessage>, val tools: List<ToolSpec>) {
    val users = CopyOnWriteArrayList<String>()
    val results = CopyOnWriteArrayList<Pair<String, JsonObject>>()
    val allowTools = CopyOnWriteArrayList<Boolean>()
    @Volatile var steps = 0
    @Volatile var lastCalls: List<ToolCall> = emptyList()
}

class FakeMove(val text: String = "", val calls: List<Pair<String, JsonObject>> = emptyList(), val delayMs: Long = 0, val fail: Exception? = null)
