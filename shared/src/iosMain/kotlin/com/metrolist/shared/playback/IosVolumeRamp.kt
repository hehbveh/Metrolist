package com.metrolist.shared.playback

import kotlinx.cinterop.ExperimentalForeignApi
import platform.AVFoundation.AVAudioMixInputParameters
import platform.AVFoundation.AVMediaTypeAudio
import platform.AVFoundation.AVMutableAudioMix
import platform.AVFoundation.AVMutableAudioMixInputParameters
import platform.AVFoundation.AVPlayerItem
import platform.AVFoundation.AVPlayerItemTrack
import platform.AVFoundation.audioMix
import platform.AVFoundation.mediaType
import platform.AVFoundation.setAudioMix
import platform.AVFoundation.tracks
import platform.CoreMedia.CMTimeMake
import platform.CoreMedia.CMTimeRangeMake

// Both players hold the same audio here, so the change between them is not heard.
internal const val IOS_MIX_HANDOFF_FRAMES = 960L

/** Ramps the volume from [from] to [to] at exactly [startFrame], next to an installed audio tap. Returns false without an audio track. */
@OptIn(ExperimentalForeignApi::class)
internal fun AVPlayerItem.setIosVolumeRamp(
    from: Float,
    to: Float,
    startFrame: Long,
): Boolean {
    val track =
        tracks.firstNotNullOfOrNull { track -> (track as? AVPlayerItemTrack)?.assetTrack?.takeIf { it.mediaType == AVMediaTypeAudio } }
            ?: return false
    val parameters = AVMutableAudioMixInputParameters.audioMixInputParametersWithTrack(track)
    parameters.setAudioTapProcessor(audioTapParameters()?.audioTapProcessor)
    parameters.setVolumeRampFromStartVolume(
        from,
        toEndVolume = to,
        timeRange =
            CMTimeRangeMake(
                CMTimeMake(startFrame, IOS_CROSSFADE_BRIDGE_SAMPLE_RATE),
                CMTimeMake(IOS_MIX_HANDOFF_FRAMES, IOS_CROSSFADE_BRIDGE_SAMPLE_RATE),
            ),
    )
    setAudioMix(AVMutableAudioMix().apply { setInputParameters(listOf(parameters)) })
    return true
}

/** Undoes [setIosVolumeRamp] and keeps the audio tap. */
@OptIn(ExperimentalForeignApi::class)
internal fun AVPlayerItem.clearIosVolumeRamp() {
    val tapped = audioTapParameters()
    if (tapped == null) {
        setAudioMix(null)
        return
    }
    val parameters = AVMutableAudioMixInputParameters()
    parameters.setTrackID(tapped.trackID)
    parameters.setAudioTapProcessor(tapped.audioTapProcessor)
    setAudioMix(AVMutableAudioMix().apply { setInputParameters(listOf(parameters)) })
}

@OptIn(ExperimentalForeignApi::class)
private fun AVPlayerItem.audioTapParameters(): AVAudioMixInputParameters? =
    (audioMix?.inputParameters?.firstOrNull() as? AVAudioMixInputParameters)?.takeIf { it.audioTapProcessor != null }
