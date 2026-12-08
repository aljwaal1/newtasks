package com.aljwaal.newtasks

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.annotation.RequiresApi
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.sin

/**
 * مشغل تنبيه واحد وآمن لكل التطبيق.
 * يولد الصوت محليًا عبر AudioTrack ويترك التحكم بمستوى صوت المنبّه لنظام أندرويد.
 */
object AlarmPlayer {
    private const val SAMPLE_RATE = 16_000

    private val lock = Any()
    private val handler = Handler(Looper.getMainLooper())
    private val legacyFocusListener = AudioManager.OnAudioFocusChangeListener { }

    private var audioTrack: AudioTrack? = null
    private var vibrator: Vibrator? = null
    private var audioManager: AudioManager? = null
    private var focusRequest: Any? = null
    private var active = false
    private var sessionId = 0L

    fun maxDurationMillis(context: Context): Long =
        maxDurationMillis(AppPreferences.alarmSoundMode(context.applicationContext))

    private fun maxDurationMillis(mode: AlarmSoundMode): Long = when (mode) {
        AlarmSoundMode.VIBRATE_ONLY -> 10_000L
        AlarmSoundMode.GENTLE_ONCE -> 3_000L
        AlarmSoundMode.NORMAL_ALARM -> 30_000L
    }

    fun start(context: Context) = synchronized(lock) {
        if (active) {
            AppLog.write(context, "ALARM_PLAYER_ALREADY_RUNNING", "session=$sessionId")
            return@synchronized
        }

        val appContext = context.applicationContext
        val mode = AppPreferences.alarmSoundMode(appContext)
        active = true
        sessionId++
        val currentSession = sessionId

        runCatching {
            val result = AlarmAlertPolicy.dispatch(
                mode = mode,
                readStream = { stream ->
                    val manager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                    AlarmStreamVolume(manager.getStreamVolume(stream), manager.isStreamMute(stream))
                },
                vibrate = { startVibration(appContext, mode) },
                play = {
                    val looping = mode == AlarmSoundMode.NORMAL_ALARM
                    requestAudioFocus(appContext)
                    audioTrack = createAndPlayTrack(
                        samples = if (looping) normalAlarmSamples() else gentleSamples(),
                        looping = looping,
                        volume = if (looping) 0.88f else 0.58f
                    )
                    AppLog.write(appContext, "SOUND_STARTED", "engine=AudioTrack mode=${mode.storageValue} route=alarm looping=$looping")
                }
            )
            when (result.audioStatus) {
                AlarmAudioStatus.SYSTEM_MUTED ->
                    AppLog.write(appContext, "ALARM_SOUND_MUTED_BY_DEVICE", "stream=alarm")
                AlarmAudioStatus.FAILED -> {
                    releaseAudioFocus()
                    AppLog.write(appContext, "ALARM_SOUND_FAILED", result.audioFailure?.javaClass?.simpleName.orEmpty())
                }
                else -> Unit
            }
            result.vibrationFailure?.let {
                AppLog.write(appContext, "ALARM_VIBRATION_FAILED", it.javaClass.simpleName)
            }

            scheduleAutoStop(
                appContext,
                currentSession,
                maxDurationMillis(mode)
            )
            AppLog.write(
                appContext,
                "ALARM_ALERT_MODE_STARTED",
                "mode=${mode.storageValue} maxDuration=${maxDurationMillis(mode)} audio=${result.audioStatus}"
            )
        }.onFailure { error ->
            AppLog.write(
                appContext,
                "ALARM_PLAYER_START_FAILED",
                "${error.javaClass.simpleName}: ${error.message}"
            )
            stopLocked(appContext, reason = "start_failure")
        }
    }

    private fun createAndPlayTrack(
        samples: ShortArray,
        looping: Boolean,
        volume: Float
    ): AudioTrack {
        val requiredBytes = samples.size * Short.SIZE_BYTES
        val minimumBytes = AudioTrack.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(0)
        val bufferBytes = max(requiredBytes, minimumBytes)

        val track = AudioTrack.Builder()
            .setAudioAttributes(alarmAudioAttributes())
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build()
            )
            .setBufferSizeInBytes(bufferBytes)
            .setTransferMode(AudioTrack.MODE_STATIC)
            .build()
        try {
            check(track.state == AudioTrack.STATE_INITIALIZED) {
                "Alarm AudioTrack initialization failed"
            }
            val written = track.write(samples, 0, samples.size)
            check(written == samples.size) { "Alarm AudioTrack could not write complete sound" }
            check(track.setVolume(volume.coerceIn(0f, 1f)) == AudioTrack.SUCCESS) {
                "Alarm AudioTrack volume setup failed"
            }
            if (looping) {
                check(track.setLoopPoints(0, written, -1) == AudioTrack.SUCCESS) {
                    "Alarm AudioTrack loop setup failed"
                }
            }
            track.play()
            check(track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                "Alarm AudioTrack did not enter playing state"
            }
            return track
        } catch (error: Throwable) {
            runCatching { track.release() }
            throw error
        }
    }

    private fun alarmAudioAttributes(): AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ALARM)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
        .build()

    private fun gentleSamples(): ShortArray {
        val durationSeconds = 1.10
        val count = (SAMPLE_RATE * durationSeconds).toInt()
        return ShortArray(count) { index ->
            val time = index.toDouble() / SAMPLE_RATE
            var value = 0.0
            value += decayingTone(time, start = 0.00, frequency = 660.0, amplitude = 0.64)
            value += decayingTone(time, start = 0.32, frequency = 880.0, amplitude = 0.54)
            pcm16(value)
        }
    }

    private fun normalAlarmSamples(): ShortArray {
        val durationSeconds = 1.45
        val count = (SAMPLE_RATE * durationSeconds).toInt()
        val starts = doubleArrayOf(0.00, 0.38, 0.76)
        val beepDuration = 0.24

        return ShortArray(count) { index ->
            val time = index.toDouble() / SAMPLE_RATE
            var value = 0.0
            starts.forEach { start ->
                val local = time - start
                if (local in 0.0..beepDuration) {
                    val envelope = sin(PI * local / beepDuration)
                    value += 0.82 * envelope * (
                        sin(2.0 * PI * 760.0 * local) +
                            0.24 * sin(2.0 * PI * 1_140.0 * local)
                        )
                }
            }
            pcm16(value)
        }
    }

    private fun decayingTone(
        time: Double,
        start: Double,
        frequency: Double,
        amplitude: Double
    ): Double {
        if (time < start) return 0.0
        val local = time - start
        val envelope = exp(-5.3 * local)
        return amplitude * envelope * (
            sin(2.0 * PI * frequency * local) +
                0.18 * sin(2.0 * PI * frequency * 2.0 * local)
            )
    }

    private fun pcm16(value: Double): Short =
        (value.coerceIn(-1.0, 1.0) * Short.MAX_VALUE).toInt().toShort()

    private fun scheduleAutoStop(
        context: Context,
        currentSession: Long,
        delayMillis: Long
    ) {
        handler.postDelayed({
            synchronized(lock) {
                if (active && sessionId == currentSession) {
                    stopLocked(context, reason = "timeout")
                }
            }
        }, delayMillis)
    }

    private fun startVibration(context: Context, mode: AlarmSoundMode) {
        vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Api31.vibrator(context)
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        }

        val pattern = when (mode) {
            AlarmSoundMode.VIBRATE_ONLY -> longArrayOf(0, 500, 350, 500, 800)
            AlarmSoundMode.GENTLE_ONCE -> longArrayOf(0, 250, 120, 250)
            AlarmSoundMode.NORMAL_ALARM -> longArrayOf(0, 600, 300, 600, 500)
        }
        val repeat = when (mode) {
            AlarmSoundMode.GENTLE_ONCE -> -1
            AlarmSoundMode.VIBRATE_ONLY,
            AlarmSoundMode.NORMAL_ALARM -> 0
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Api26.vibrate(vibrator, pattern, repeat)
        } else {
            @Suppress("DEPRECATION")
            vibrator?.vibrate(pattern, repeat)
        }
        AppLog.write(
            context,
            "VIBRATION_STARTED",
            "mode=${mode.storageValue} repeat=$repeat legacy=${Build.VERSION.SDK_INT < 26}"
        )
    }

    private fun requestAudioFocus(context: Context) {
        runCatching {
            audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                focusRequest = Api26.requestAudioFocus(audioManager, alarmAudioAttributes())
            } else {
                @Suppress("DEPRECATION")
                audioManager?.requestAudioFocus(
                    legacyFocusListener,
                    AudioManager.STREAM_ALARM,
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT
                )
            }
        }.onFailure { error ->
            AppLog.write(context, "AUDIO_FOCUS_REQUEST_FAILED", error.message.orEmpty())
        }
    }

    fun stop(context: Context) = synchronized(lock) {
        stopLocked(context.applicationContext, reason = "user")
    }

    private fun stopLocked(context: Context, reason: String) {
        active = false
        sessionId++
        handler.removeCallbacksAndMessages(null)

        runCatching { audioTrack?.pause() }
        runCatching { audioTrack?.stop() }
        runCatching { audioTrack?.flush() }
        runCatching { audioTrack?.release() }
        audioTrack = null

        runCatching { vibrator?.cancel() }
        vibrator = null

        releaseAudioFocus()
        AppLog.write(context, "ALARM_PLAYER_STOPPED", "reason=$reason")
    }

    private fun releaseAudioFocus() {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Api26.abandonAudioFocus(audioManager, focusRequest)
            } else {
                @Suppress("DEPRECATION")
                audioManager?.abandonAudioFocus(legacyFocusListener)
            }
        }
        focusRequest = null
        audioManager = null
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private object Api26 {
        fun requestAudioFocus(
            manager: AudioManager?,
            attributes: AudioAttributes
        ): AudioFocusRequest? {
            if (manager == null) return null
            val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(attributes)
                .setAcceptsDelayedFocusGain(false)
                .setOnAudioFocusChangeListener { }
                .build()
            manager.requestAudioFocus(request)
            return request
        }

        fun abandonAudioFocus(manager: AudioManager?, request: Any?) {
            if (manager != null && request is AudioFocusRequest) {
                manager.abandonAudioFocusRequest(request)
            }
        }

        fun vibrate(vibrator: Vibrator?, pattern: LongArray, repeat: Int) {
            vibrator?.vibrate(VibrationEffect.createWaveform(pattern, repeat))
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private object Api31 {
        fun vibrator(context: Context): Vibrator =
            (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager)
                .defaultVibrator
    }
}
