package com.metrolist.shared.playback

import kotlin.math.abs
import kotlin.math.sign
import kotlin.math.tanh

fun normalizationBoostPcm16(
    sample: Short,
    gain: Float,
): Short {
    if (gain <= 1f) return sample
    return (limitBoost(sample / 32768.0 * gain) * 32768.0).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
}

/** Applies [gain] to a float sample, limiting it only when the gain boosts it. */
fun normalizationBoost(
    sample: Float,
    gain: Float,
): Float = if (gain <= 1f) sample * gain else limitBoost(sample.toDouble() * gain).toFloat()

private fun limitBoost(boosted: Double): Double {
    val magnitude = abs(boosted)
    return if (magnitude <= 0.9) boosted else sign(boosted) * (0.9 + 0.1 * tanh((magnitude - 0.9) / 0.1))
}
