package com.tellex.cloud.ai

import kotlinx.serialization.json.JsonObject

/**
 * The model behind the assistant, kept behind one small interface so the provider can change
 * (Gemini today) without touching the agent, the tools or the screens.
 *
 * A [LlmSession] holds the provider's own conversation format for one question. Provider data
 * that must be sent back verbatim (e.g. Gemini thought signatures) stays inside the session and
 * never reaches storage; what is stored is plain user / assistant text.
 */
interface LlmProvider {
    val name: String
    fun open(tier: Tier, system: String, history: List<ChatMessage>, tools: List<ToolSpec>): LlmSession
}

enum class Tier { MAIN, FAST }

class ChatMessage(val role: Role, val text: String) { enum class Role { USER, ASSISTANT } }

/** A function the model may call. [parameters] is an OpenAPI-style object schema (type/properties/required/enum/description). */
class ToolSpec(val name: String, val description: String, val parameters: JsonObject)

class ToolCall(val id: String, val name: String, val args: JsonObject)

class Usage(val input: Long = 0, val output: Long = 0) {
    operator fun plus(o: Usage) = Usage(input + o.input, output + o.output)
}

/** One model step: the visible text it produced (already streamed) and the tools it wants run. */
class LlmTurn(val text: String, val calls: List<ToolCall>, val usage: Usage, val finish: String = "STOP")

interface LlmSession {
    /** Adds the user's message for this question. */
    fun user(text: String)

    /**
     * Runs one model step and streams its visible text through [onText] as it arrives.
     * With [allowTools] false the model must answer in text (used when the tool budget is spent).
     */
    suspend fun step(allowTools: Boolean = true, onText: suspend (String) -> Unit): LlmTurn

    /** Results for the calls of the last step, in the same order as the calls. */
    fun toolResults(results: List<Pair<ToolCall, JsonObject>>)
}

/** A provider failure with a message safe to show (no keys, no request bodies). [retryable] = worth trying again later. */
class LlmException(message: String, val code: String = "AI_UNAVAILABLE", val retryable: Boolean = true) : Exception(message)
