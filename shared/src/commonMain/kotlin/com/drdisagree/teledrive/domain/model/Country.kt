package com.drdisagree.teledrive.domain.model

data class Country(
    val isoCode: String,
    val name: String,
    val callingCode: String
) {

    val flag: String
        get() = isoCode
            .uppercase()
            .filter { it in 'A'..'Z' }
            .takeIf { it.length == 2 }
            ?.map { codePointToString(REGIONAL_INDICATOR_BASE + (it - 'A')) }
            ?.joinToString("")
            .orEmpty()

    // java.lang.Character.toChars is JVM-only. Building the UTF-16 surrogate pair by hand keeps
    // this usable from Kotlin/Native, which renders the regional-indicator flag identically.
    private fun codePointToString(codePoint: Int): String {
        if (codePoint < 0x10000) return codePoint.toChar().toString()
        val offset = codePoint - 0x10000
        return charArrayOf(
            (0xD800 + (offset shr 10)).toChar(),
            (0xDC00 + (offset and 0x3FF)).toChar()
        ).concatToString()
    }

    private companion object {
        const val REGIONAL_INDICATOR_BASE = 0x1F1E6
    }
}
