package com.callagent.rtcmedia

/**
 * The audio a call sends. A cellular call carries at most 7 kHz of speech, so
 * Opus needs no more than [OPUS_BITRATE]; what that saves pays for RED, which
 * repeats the previous 20 ms frame in each packet. One lost packet then costs
 * nothing, where weak Wi-Fi and mobile links lose a few percent all the time.
 */
internal object AudioProfile {
    const val OPUS_BITRATE = 24_000

    /** Codec names in the order to prefer, of those the stack offers: RED only around Opus. */
    fun <T> preferred(codecs: List<T>, name: (T) -> String): List<T> {
        val opus = codecs.filter { name(it).equals("opus", true) }
        if (opus.isEmpty()) return emptyList()
        // An app without RED answers with Opus alone, and this end then sends plain Opus.
        return codecs.filter { name(it).equals("red", true) } + opus
    }
}
