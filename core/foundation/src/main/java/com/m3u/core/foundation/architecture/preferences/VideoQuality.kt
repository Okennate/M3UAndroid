package com.m3u.core.foundation.architecture.preferences

@Target(
    AnnotationTarget.CLASS,
    AnnotationTarget.PROPERTY,
    AnnotationTarget.VALUE_PARAMETER,
    AnnotationTarget.TYPE
)
@Retention(AnnotationRetention.SOURCE)
annotation class VideoQuality {
    companion object {
        /** No cap: the player picks the best quality the network allows. */
        const val AUTO = 0

        // Values are the maximum video height in pixels.
        const val P240 = 240
        const val P360 = 360
        const val P480 = 480
        const val P720 = 720
        const val P1080 = 1080

        /** Always play the lowest-bitrate track the stream offers (no fixed height cap). */
        const val LOWEST = -1

        val ORDER = intArrayOf(AUTO, P1080, P720, P480, P360, P240, LOWEST)

        fun next(current: Int): Int {
            val index = ORDER.indexOf(current)
            return ORDER[(index + 1).mod(ORDER.size)]
        }

        /** Rough bitrate ceiling for each height; null means unlimited. */
        fun maxBitrate(quality: Int): Int? = when (quality) {
            P240 -> 300_000
            P360 -> 700_000
            P480 -> 1_200_000
            P720 -> 2_500_000
            P1080 -> 5_000_000
            else -> null
        }
    }
}
