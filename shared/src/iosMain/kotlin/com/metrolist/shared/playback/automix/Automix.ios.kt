package com.metrolist.shared.playback.automix

import com.metrolist.shared.playback.readIosAudio
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import org.metrolist.beatweave.MixCancelledException
import platform.AVFoundation.AVURLAsset
import platform.AVFoundation.duration
import platform.CoreMedia.CMTimeGetSeconds
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.Foundation.NSProcessInfo
import platform.Foundation.NSProcessInfoThermalState
import platform.Foundation.NSProcessInfoThermalStateDidChangeNotification
import platform.Foundation.NSURL
import platform.Foundation.thermalState
import platform.UIKit.UIDevice
import platform.UIKit.UIDeviceBatteryState
import platform.UIKit.UIDeviceBatteryStateDidChangeNotification
import kotlin.math.roundToLong

/** Songs whose audio the player or a download has just stored. */
internal val iosCachedSongs = MutableSharedFlow<String>(extraBufferCapacity = 16)

internal actual fun automixPlatform(): AutomixPlatform? =
    AutomixPlatform(
        pauseReason = watchHeat(),
        analyzeAhead = watchCharging(),
        cachedSongs = iosCachedSongs,
    )

/** Keep only the current pair running on a warm phone. */
private fun watchHeat(): (Boolean) -> Flow<AnalysisWait?> {
    val process = NSProcessInfo.processInfo
    val thermal = MutableStateFlow(process.thermalState)
    val _ =
        NSNotificationCenter.defaultCenter.addObserverForName(NSProcessInfoThermalStateDidChangeNotification, null, null) {
            thermal.value = process.thermalState
        }
    return { urgent ->
        thermal.map { state ->
            val hot =
                state == NSProcessInfoThermalState.NSProcessInfoThermalStateCritical ||
                    (!urgent && state == NSProcessInfoThermalState.NSProcessInfoThermalStateSerious)
            if (hot) AnalysisWait.HEAT else null
        }
    }
}

/** On battery, only the songs about to play are analyzed. The rest of the playlist waits for a charger. */
private fun watchCharging(): Flow<Boolean> {
    val device = UIDevice.currentDevice
    device.batteryMonitoringEnabled = true

    fun isCharging() =
        device.batteryState == UIDeviceBatteryState.UIDeviceBatteryStateCharging ||
            device.batteryState == UIDeviceBatteryState.UIDeviceBatteryStateFull
    val charging = MutableStateFlow(isCharging())
    val _ =
        NSNotificationCenter.defaultCenter.addObserverForName(
            UIDeviceBatteryStateDidChangeNotification,
            null,
            NSOperationQueue.mainQueue,
        ) { charging.value = isCharging() }
    return charging
}

@OptIn(ExperimentalForeignApi::class)
internal actual fun decodeAutomixTrack(
    source: String,
    sampleRate: Int?,
    window: AutomixWindow,
    isCancelled: () -> Boolean,
): SongPcm {
    val url = NSURL.fileURLWithPath(source)
    val start =
        window.startSeconds ?: run {
            val duration = CMTimeGetSeconds(AVURLAsset(uRL = url, options = null).duration)
            check(duration.isFinite() && duration > 0) { "Unknown duration" }
            (duration - window.seconds).coerceAtLeast(0.0)
        }
    val rate = sampleRate ?: DEFAULT_SAMPLE_RATE
    val pcm = SongPcm(rate, start, window.seconds)
    decode(
        url,
        start,
        window.seconds.takeUnless {
            window.fromEnd
        } ?: (window.seconds + 1),
        rate,
        channels = 2,
        isCancelled,
    ) { samples, count ->
        pcm.add(ShortArray(count) { s16(samples[it]) })
    }
    check(pcm.endFrame > pcm.startFrame) { "No decoded audio" }
    return pcm
}

internal actual fun decodeAutomixMono(
    source: String,
    urgent: Boolean,
    isCancelled: () -> Boolean,
): MonoPcm {
    val mono = MonoPcm()
    decode(NSURL.fileURLWithPath(source), 0.0, null, AUTOMIX_ANALYSIS_SAMPLE_RATE, channels = 1, isCancelled) { samples, count ->
        for (i in 0 until count) mono.add(s16(samples[i]))
    }
    return mono
}

private const val DEFAULT_SAMPLE_RATE = 48_000

/** Passes on the audio from exactly [start], whatever the time of the first decoded frame is. */
private fun decode(
    url: NSURL,
    start: Double,
    seconds: Double?,
    rate: Int,
    channels: Int,
    isCancelled: () -> Boolean,
    onSamples: (FloatArray, Int) -> Unit,
) {
    var skip: Int? = null
    val decoded =
        readIosAudio(url, start, seconds, rate, channels, { if (isCancelled()) throw MixCancelledException() }) { from, samples, count ->
            var drop = skip ?: ((start * rate).roundToLong() - (from * rate).roundToLong()).toInt()
            if (drop < 0) {
                val silence = FloatArray(-drop * channels)
                onSamples(silence, silence.size)
                drop = 0
            }
            val dropped = minOf(drop * channels, count)
            if (dropped < count) onSamples(if (dropped == 0) samples else samples.copyOfRange(dropped, count), count - dropped)
            skip = drop - dropped / channels
            true
        }
    check(decoded) { "Couldn't decode the audio" }
}

internal actual fun mixingLivePreview(onFocusLost: () -> Unit): MixingLivePreview = error("The preview is not available on iOS")
