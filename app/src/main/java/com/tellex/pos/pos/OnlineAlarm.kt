package com.tellex.pos.pos

import android.content.Context
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import com.tellex.pos.cloudproto.OnlineWaiting
import com.tellex.pos.device.DeviceStore
import com.tellex.pos.di.AppScope
import com.tellex.pos.net.Cloud
import com.tellex.pos.net.Live
import com.tellex.pos.net.NetworkException
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Rings the counter while a Zomato / Swiggy order waits for an answer, like the platforms' own tablets do. Asks the
 * cloud on every "online" ping and every 20 seconds (a ping can be lost while the socket reconnects), using only the
 * device's key, so it rings on the PIN screen too. Muting silences the current orders only: a newer order rings again.
 */
@Singleton
class OnlineAlarm @Inject constructor(
    @ApplicationContext private val context: Context,
    private val api: PosApi,
    private val cloud: Cloud,
    private val live: Live,
    private val device: DeviceStore,
    @AppScope private val scope: CoroutineScope,
) {
    private val _waiting = MutableStateFlow(OnlineWaiting())
    val waiting: StateFlow<OnlineWaiting> = _waiting.asStateFlow()
    private val _ringing = MutableStateFlow(false)
    /** True while the sound is on (orders waiting and not muted). */
    val ringing: StateFlow<Boolean> = _ringing.asStateFlow()
    private var mutedUpTo = 0L            // newest "oldest waiting" time when muted; a later one rings again
    private var mutedCount = 0
    private val kick = Channel<Unit>(Channel.CONFLATED)
    private var job: Job? = null
    private var ringJob: Job? = null

    @Synchronized fun start() {
        if (job?.isActive == true) return
        job = scope.launch {
            launch { live.changes.collect { if (Live.ALL in it || "online" in it) kick.trySend(Unit) } }
            launch { cloud.online.filter { it }.collect { kick.trySend(Unit) } }
            launch { device.entitlement.collect { kick.trySend(Unit) } }   // the add-on was switched on or off
            kick.trySend(Unit)
            while (isActive) {
                withTimeoutOrNull(20_000) { kick.receive() }
                check()
            }
        }
    }

    @Synchronized fun stop() {
        job?.cancel(); job = null
        _waiting.value = OnlineWaiting(); ring(false)
    }

    /** Ask again now (after accepting or rejecting on this counter). */
    fun refresh() { kick.trySend(Unit) }

    /** Silence the orders waiting now. */
    fun mute() {
        val w = _waiting.value
        mutedCount = w.waiting; mutedUpTo = w.oldest ?: 0L
        ring(false)
    }

    private suspend fun check() {
        if (device.current?.isCounter != true || !device.hasAddon("ONLINE")) { _waiting.value = OnlineWaiting(); ring(false); return }
        val w = try { api.onlineWaiting() } catch (e: CancellationException) { throw e } catch (e: NetworkException) { return } catch (e: Exception) {
            Log.i("Tellex", "online waiting: ${e.javaClass.simpleName}"); return
        }
        _waiting.value = w
        if (w.waiting == 0) { mutedCount = 0; mutedUpTo = 0; ring(false); return }
        // a new order since muting: more orders than when muted, or the muted ones were answered and another came
        val newer = w.waiting > mutedCount || (w.oldest ?: 0L) > mutedUpTo
        if (newer) { mutedCount = 0; mutedUpTo = 0 }
        ring(mutedCount == 0)
    }

    @Synchronized private fun ring(on: Boolean) {
        _ringing.value = on
        if (!on) { ringJob?.cancel(); ringJob = null; return }
        if (ringJob?.isActive == true) return
        ringJob = scope.launch {
            // the alarm stream: loud even when media is muted, and it follows the device's alarm volume
            val tone = runCatching { ToneGenerator(AudioManager.STREAM_ALARM, 90) }.getOrNull()
            try {
                while (isActive) {
                    tone?.startTone(ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD, 1200)
                    vibrate()
                    delay(2_500)
                }
            } finally { tone?.release() }
        }
    }

    private fun vibrate() {
        runCatching {
            val v = if (Build.VERSION.SDK_INT >= 31) (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
                else @Suppress("DEPRECATION") (context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator)
            v.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 300, 200, 300), -1))
        }
    }
}
