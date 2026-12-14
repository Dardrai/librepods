/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.presentation.screens.apple

import android.util.JsonReader
import android.util.JsonToken
import java.io.InputStream
import java.io.StringReader
import java.math.BigDecimal

internal val audiogramHz = listOf(250, 500, 1000, 2000, 3000, 4000, 6000, 8000)
internal fun optionalFrequency(hz: Int) = hz == 3000 || hz == 6000

// A missing optional point stays distinguishable from a supplied zero throughout the preview.
internal class AudiogramEar(private val supplied: Map<Int, Float>) {
    fun estimated(hz: Int) = hz !in supplied
    operator fun get(hz: Int): Float = supplied[hz] ?: when (hz) {
        3000 -> (supplied.getValue(2000) + supplied.getValue(4000)) * .5f
        6000 -> (supplied.getValue(4000) + supplied.getValue(8000)) * .5f
        else -> error("Missing required frequency")
    }
}

internal class AudiogramDraft(val left: AudiogramEar, val right: AudiogramEar)

private val manualNumber = Regex("""-?(?:\d+(?:[.,]\d+)?|[.,]\d+)""")

private fun parseThreshold(token: String): Float? {
    if (token.length > 40) return null
    val value = token.toBigDecimalOrNull() ?: return null
    if (value < BigDecimal.TEN.negate() || value > BigDecimal.valueOf(90)) return null
    return value.toFloat().takeIf { it.isFinite() && (it != 0f || value.signum() == 0) }
}

internal fun manualThreshold(text: String): Float? =
    text.trim().takeIf { manualNumber.matches(it) }?.let { parseThreshold(it.replace(',', '.')) }

internal fun manualEar(fields: Map<Int, String>): AudiogramEar? {
    val supplied = mutableMapOf<Int, Float>()
    for (hz in audiogramHz) {
        val token = fields[hz].orEmpty()
        if (token.isBlank() && optionalFrequency(hz)) continue
        supplied[hz] = manualThreshold(token) ?: return null
    }
    return AudiogramEar(supplied)
}

private fun JsonReader.readEar(): AudiogramEar {
    val values = mutableMapOf<Int, Float>()
    beginObject()
    while (hasNext()) {
        val key = nextName()
        val hz = audiogramHz.single { it.toString() == key }
        require(hz !in values && peek() == JsonToken.NUMBER)
        values[hz] = requireNotNull(parseThreshold(nextString()))
    }
    endObject()
    require(audiogramHz.all { optionalFrequency(it) || it in values })
    return AudiogramEar(values)
}

// Parse a bounded UTF-8 document on IO. The caller owns the stream. Never log parse exceptions.
internal fun readAudiogram(input: InputStream): AudiogramDraft {
    val limit = 64 * 1024
    val bytes = input.readNBytes(limit + 1)
    require(bytes.size <= limit)
    val json = bytes.decodeToString(throwOnInvalidSequence = true).removePrefix("\uFEFF")
    JsonReader(StringReader(json)).use { reader ->
        var left: AudiogramEar? = null
        var right: AudiogramEar? = null
        var units = false
        reader.beginObject()
        while (reader.hasNext()) {
            when (reader.nextName()) {
                "unit" -> {
                    require(!units && reader.nextString() == "dB HL")
                    units = true
                }
                "left" -> { require(left == null); left = reader.readEar() }
                "right" -> { require(right == null); right = reader.readEar() }
                else -> error("Unexpected audiogram field")
            }
        }
        reader.endObject()
        require(units && reader.peek() == JsonToken.END_DOCUMENT)
        return AudiogramDraft(requireNotNull(left), requireNotNull(right))
    }
}

internal const val EXAMPLE_AUDIOGRAM = """{
  "unit": "dB HL",
  "left": {"250": -5, "500": 5, "1000": 10, "2000": 15, "4000": 30, "8000": 25},
  "right": {"250": 10, "500": 15, "1000": 15, "2000": 20, "3000": 25, "4000": 35, "8000": 45}
}"""
