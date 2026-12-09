package com.tellex.pos.sync.cloud

import com.tellex.pos.cloudproto.AiChatReq
import com.tellex.pos.cloudproto.AiFeedbackReq
import com.tellex.pos.data.SecretBox
import com.tellex.pos.data.db.AppDatabase
import com.tellex.pos.data.db.SyncState
import com.tellex.pos.data.db.User
import com.tellex.pos.core.Perm
import com.tellex.pos.core.Permissions
import com.tellex.pos.domain.Session
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.serialization.builtins.serializer
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The Tellex AI assistant as seen from this device. The assistant itself runs in Tellex Cloud; this class only
 * forwards a question with the logged-in staff member's name and permissions (the cloud limits staff without
 * report access to help articles) and streams the answer back. Used by the Android chat and the LAN proxy.
 */
@Singleton
class AiAssistant @Inject constructor(private val db: AppDatabase, private val session: Session) {
    companion object {
        const val ADDON = "AI"
        fun on(st: SyncState?) = st != null && st.enabled && ADDON in st.addons.split(',')
    }

    /** True while the cloud link is on and Tellex has activated the AI add-on for this outlet. */
    val available: Flow<Boolean> = db.sync().stateFlow().map { on(it) }.distinctUntilChanged()

    suspend fun isAvailable() = on(db.sync().state())

    private suspend fun client(): CloudClient {
        val st = db.sync().state()
        if (!on(st)) throw CloudError(402, "ADDON_REQUIRED", "AI Assistant is an add-on. Contact your Account Manager to activate it.")
        val token = SecretBox.open(st!!.deviceTokenEnc)
        if (token.isEmpty()) throw CloudError(401, "PAIR", "The cloud link was set up on another device. Connect again.")
        return CloudClient(st.cloudUrl, "Device $token")
    }

    fun request(staff: User?, message: String, conversationId: String?, lang: String, context: Map<String, String>): AiChatReq {
        val perms = staff?.let { u -> Perm.entries.filter { Permissions.has(u.role, it, session.ownerOnlyVoid) }.map { it.name } }.orEmpty()
        return AiChatReq(conversationId = conversationId?.takeIf { it.isNotBlank() }, message = message, lang = if (lang == "hi") "hi" else "en",
            context = context, staff = staff?.name.orEmpty(), perms = perms)
    }

    /** Streams one answer; [onEvent] gets (event, json data) exactly as the cloud sends them. */
    suspend fun chat(req: AiChatReq, onEvent: suspend (String, String) -> Unit) =
        client().stream("/v1/device/ai/chat", CloudClient.json.encodeToString(AiChatReq.serializer(), req), onEvent)

    suspend fun feedback(messageId: String, rating: Int) {
        client().post("/v1/device/ai/feedback", AiFeedbackReq(messageId, rating), AiFeedbackReq.serializer(), kotlinx.serialization.json.JsonObject.serializer())
    }
}
