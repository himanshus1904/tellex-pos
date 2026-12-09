package com.tellex.pos.sync.cloud

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL

/** A refusal from the cloud (with its message for the user), or a network problem (code NETWORK). */
class CloudError(val status: Int, val code: String, override val message: String) : Exception(message) {
    val network get() = code == "NETWORK"
}

@Serializable private class ErrBody(val error: String = "", val code: String = "")

/**
 * Minimal JSON client for Tellex Cloud. HTTPS only, except plain HTTP to this machine or a private network address
 * (testing a local server). No redirects; the token is never sent to another host.
 */
class CloudClient(base: String, private val authorization: String? = null) {
    val base: String = normalize(base)

    companion object {
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }
        /** Blocking stream reads that must not hold up the caller (see [stream]). */
        private val detached = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        fun normalize(raw: String): String {
            val s = raw.trim().trimEnd('/')
            val u = runCatching { URI(s) }.getOrNull() ?: throw CloudError(0, "BAD_URL", "Enter the cloud address, e.g. https://pos.example.in")
            val host = u.host ?: throw CloudError(0, "BAD_URL", "Enter the cloud address, e.g. https://pos.example.in")
            val local = host == "localhost" || host == "127.0.0.1" || host.startsWith("10.") || host.startsWith("192.168.") ||
                Regex("^172\\.(1[6-9]|2[0-9]|3[01])\\.").containsMatchIn(host)
            if (u.scheme != "https" && !(u.scheme == "http" && local)) throw CloudError(0, "BAD_URL", "The cloud address must start with https://")
            if (u.rawPath.isNotEmpty() && u.rawPath != "/") throw CloudError(0, "BAD_URL", "Enter only the address, without a path.")
            return "${u.scheme}://${u.rawAuthority}"
        }
    }

    suspend fun <T> get(path: String, out: KSerializer<T>): T = call("GET", path, null, out)
    suspend fun <B, T> post(path: String, body: B, inSer: KSerializer<B>, out: KSerializer<T>): T = call("POST", path, json.encodeToString(inSer, body), out)
    suspend fun delete(path: String) { call<Unit>("DELETE", path, null, null) }

    /**
     * POSTs [body] and hands each server-sent event (name, data) to [onEvent] as it arrives. A refusal before the
     * stream starts throws [CloudError] with the cloud's message.
     *
     * Stop must feel instant, but a blocked socket read cannot be interrupted (HttpURLConnection's close waits for
     * the read). So the read runs detached: when the caller is cancelled this returns at once, the connection is
     * asked to close, and the reader also ends by itself at the next cloud heartbeat (every 2 s). The closed
     * connection is what tells the cloud to stop working on the answer.
     */
    suspend fun stream(path: String, body: String, onEvent: suspend (String, String) -> Unit) {
        val c = try { URL(base + path).openConnection() as HttpURLConnection } catch (e: IOException) { throw CloudError(0, "NETWORK", "No internet connection.") }
        val events = Channel<Pair<String, String>>(Channel.BUFFERED)
        val reader = detached.launch {
            try {
                c.instanceFollowRedirects = false
                c.connectTimeout = 15_000; c.readTimeout = 120_000
                c.requestMethod = "POST"
                c.setRequestProperty("Accept", "text/event-stream")
                c.setRequestProperty("Connection", "close")   // never pooled: closing must end the socket, not keep it for reuse
                c.setRequestProperty("User-Agent", "TellexPOS")
                authorization?.let { c.setRequestProperty("Authorization", it) }
                val bytes = body.toByteArray()
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json")
                c.setFixedLengthStreamingMode(bytes.size)
                c.outputStream.use { it.write(bytes) }
                val code = c.responseCode
                if (code !in 200..299) {
                    val text = c.errorStream?.use { it.readBytes().decodeToString() }.orEmpty()
                    val e = runCatching { json.decodeFromString(ErrBody.serializer(), text) }.getOrNull()
                    throw CloudError(code, e?.code?.ifEmpty { null } ?: "HTTP_$code", e?.error?.ifEmpty { null } ?: "The cloud replied with an error ($code).")
                }
                c.inputStream.bufferedReader(Charsets.UTF_8).use { r ->
                    var event = "message"; val data = StringBuilder()
                    while (true) {
                        ensureActive()
                        val line = r.readLine() ?: break
                        when {
                            line.isEmpty() -> {
                                if (data.isNotEmpty()) events.send(event to data.toString())
                                event = "message"; data.setLength(0)
                            }
                            line.startsWith(":") -> Unit
                            line.startsWith("event:") -> event = line.substring(6).trim()
                            line.startsWith("data:") -> { if (data.isNotEmpty()) data.append('\n'); data.append(line.substring(5).removePrefix(" ")) }
                        }
                    }
                    if (data.isNotEmpty()) events.send(event to data.toString())
                }
                events.close()
            } catch (e: CancellationException) {
                events.close()
            } catch (e: CloudError) {
                events.close(e)
            } catch (e: IOException) {
                events.close(CloudError(0, "NETWORK", "Could not reach the cloud. Check the internet connection."))
            } catch (e: Exception) {
                events.close(e)
            } finally {
                runCatching { c.disconnect() }
            }
        }
        var complete = false
        try {
            for ((e, d) in events) onEvent(e, d)
            complete = true
        } finally {
            if (!complete) {
                reader.cancel(); events.cancel()
                detached.launch { runCatching { c.disconnect() } }   // immediate on Android; the reader's heartbeat check covers the rest
            }
        }
    }

    private suspend fun <T> call(method: String, path: String, body: String?, out: KSerializer<T>?): T = withContext(Dispatchers.IO) {
        val c = try { URL(base + path).openConnection() as HttpURLConnection } catch (e: IOException) { throw CloudError(0, "NETWORK", "No internet connection.") }
        try {
            c.instanceFollowRedirects = false
            c.connectTimeout = 15_000; c.readTimeout = 60_000
            c.requestMethod = method
            c.setRequestProperty("Accept", "application/json")
            c.setRequestProperty("User-Agent", "TellexPOS")
            authorization?.let { c.setRequestProperty("Authorization", it) }
            if (body != null) {
                val bytes = body.toByteArray()
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json")
                c.setFixedLengthStreamingMode(bytes.size)
                c.outputStream.use { it.write(bytes) }
            }
            val code = c.responseCode
            val text = (if (code >= 400) c.errorStream else c.inputStream)?.use { it.readBytes().decodeToString() }.orEmpty()
            if (code !in 200..299) {
                val e = runCatching { json.decodeFromString(ErrBody.serializer(), text) }.getOrNull()
                throw CloudError(code, e?.code?.ifEmpty { null } ?: "HTTP_$code", e?.error?.ifEmpty { null } ?: "The cloud replied with an error ($code).")
            }
            @Suppress("UNCHECKED_CAST")
            if (out == null) Unit as T else json.decodeFromString(out, text)
        } catch (e: IOException) {
            throw CloudError(0, "NETWORK", "Could not reach the cloud. Check the internet connection.")
        } finally { c.disconnect() }
    }
}
