package com.aljwaal.newtasks

import android.media.AudioManager

internal data class AlarmStreamVolume(val volume: Int, val muted: Boolean) {
    val audible: Boolean get() = volume > 0 && !muted
}

internal enum class AlarmAudioStatus { MODE_VIBRATE_ONLY, SYSTEM_MUTED, STARTED, FAILED }

internal data class AlarmAlertResult(
    val audioStatus: AlarmAudioStatus,
    val vibrationFailure: Throwable?,
    val audioFailure: Throwable? = null
)

/** A local reminder may still vibrate when Android suppresses or cannot play audio. */
internal object AlarmAlertPolicy {
    fun dispatch(
        mode: AlarmSoundMode,
        readStream: (Int) -> AlarmStreamVolume,
        vibrate: () -> Unit,
        play: () -> Unit
    ): AlarmAlertResult {
        val vibrationFailure = runCatching(vibrate).exceptionOrNull()
        if (mode == AlarmSoundMode.VIBRATE_ONLY) {
            return AlarmAlertResult(AlarmAudioStatus.MODE_VIBRATE_ONLY, vibrationFailure)
        }
        return runCatching {
            if (!readStream(AudioManager.STREAM_ALARM).audible) {
                AlarmAlertResult(AlarmAudioStatus.SYSTEM_MUTED, vibrationFailure)
            } else {
                play()
                AlarmAlertResult(AlarmAudioStatus.STARTED, vibrationFailure)
            }
        }.getOrElse { AlarmAlertResult(AlarmAudioStatus.FAILED, vibrationFailure, it) }
    }
}
