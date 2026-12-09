package com.tellex.pos.net

import android.util.Log
import com.tellex.pos.device.DeviceStore
import com.tellex.pos.di.AppScope
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.header
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The live connection to Tellex: a ping names what changed ("floor", "kitchen", "bills", "menu", "print", "day") and
 * screens re-read it. Pings carry no data, so after every (re)connect [changes] also says "all" and screens refresh.
 * Reconnects on its own with back-off; [connected] drives the online / offline badge together with [Cloud.online].
 */
@Singleton
class Live @Inject constructor(private val cloud: Cloud, private val device: DeviceStore, @AppScope private val scope: CoroutineScope) {
    companion object { const val ALL = "all" }

    private val _changes = MutableSharedFlow<Set<String>>(extraBufferCapacity = 32)
    val changes: SharedFlow<Set<String>> = _changes
    private val _connected = MutableStateFlow(false)
    val connected: StateFlow<Boolean> = _connected.asStateFlow()
    private var job: Job? = null

    @Synchronized fun start() {
        if (job?.isActive == true) return
        job = scope.launch { loop() }
    }

    @Synchronized fun stop() { job?.cancel(); job = null; _connected.value = false }

    /** Reconnect now (e.g. the network came back), instead of waiting for the back-off. */
    fun poke() { if (!_connected.value) { stop(); start() } }

    private suspend fun loop() {
        var backoff = 1_000L
        while (scope.isActive) {
            val reg = device.current ?: run { delay(5_000); null } ?: continue
            val url = reg.server.replaceFirst("https://", "wss://").replaceFirst("http://", "ws://") + "/v1/live"
            try {
                cloud.client.webSocket(url, request = { header("Authorization", "Device ${reg.token}") }) {
                    _connected.value = true
                    cloud.markOnline(true)
                    backoff = 1_000L
                    _changes.tryEmit(setOf(ALL))
                    val pinger = launch { while (isActive) { delay(25_000); send(Frame.Text("ping")) } }
                    try {
                        for (f in incoming) {
                            if (f !is Frame.Text) continue
                            val o = runCatching { wireJson.parseToJsonElement(f.readText()).jsonObject }.getOrNull() ?: continue
                            if (o["t"]?.jsonPrimitive?.content == "changed")
                                _changes.tryEmit(o["topics"]?.jsonArray?.map { it.jsonPrimitive.content }?.toSet().orEmpty())
                        }
                    } finally { pinger.cancel() }
                }
            } catch (e: CancellationException) {
                _connected.value = false
                throw e
            } catch (e: Exception) {
                Log.i("Tellex", "live: ${e.javaClass.simpleName}")
            }
            _connected.value = false
            delay(backoff)
            backoff = (backoff * 2).coerceAtMost(30_000L)
        }
    }
}
