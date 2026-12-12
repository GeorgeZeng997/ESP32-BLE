package com.example.esp32dht11

import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ln

data class ParsedTelemetry(
    val tempC: Double,
    val humPct: Double,
    val heatIndexC: Double? = null,
    val dewPointC: Double? = null
)

object TelemetryMath {
  const val MIN_VALID_TEMP_C = -20.0
  const val MAX_VALID_TEMP_C = 60.0
  const val MIN_VALID_HUM_PCT = 1.0
  const val MAX_VALID_HUM_PCT = 100.0

  private const val MAGNUS_A = 17.625
  private const val MAGNUS_B = 243.04

  fun isTempInBounds(tempC: Double): Boolean =
      tempC.isFinite() && tempC in MIN_VALID_TEMP_C..MAX_VALID_TEMP_C

  fun isHumidityInBounds(humPct: Double): Boolean =
      humPct.isFinite() && humPct in MIN_VALID_HUM_PCT..MAX_VALID_HUM_PCT

  /**
   * Computes Magnus-Tetens dew point in Celsius.
   * Returns null for non-finite inputs, and clamps finite inputs safely to prevent
   * log(<= 0) or division-by-zero singularities.
   */
  fun computeDewPointC(tempC: Double, relHumidityPct: Double): Double? {
    if (!tempC.isFinite() || !relHumidityPct.isFinite()) {
      return null
    }
    val t = tempC.coerceIn(-80.0, 100.0)
    val rh = relHumidityPct.coerceIn(1.0, 100.0)
    val denomTemp = MAGNUS_B + t
    if (abs(denomTemp) < 1e-6) {
      return null
    }
    val alpha = ln(rh / 100.0) + (MAGNUS_A * t) / denomTemp
    val denomAlpha = MAGNUS_A - alpha
    if (!denomAlpha.isFinite() || abs(denomAlpha) < 1e-6) {
      return null
    }
    val dp = (MAGNUS_B * alpha) / denomAlpha
    return dp.takeIf { it.isFinite() }
  }

  fun formatDewPointText(tempC: Double?, relHumidityPct: Double?): String {
    if (tempC == null || relHumidityPct == null) {
      return "--"
    }
    val dp = computeDewPointC(tempC, relHumidityPct) ?: return "--"
    return String.format(Locale.US, "%.1f", dp)
  }

  fun formatValueText(value: Double?): String {
    if (value == null || !value.isFinite()) {
      return "--"
    }
    return String.format(Locale.US, "%.1f", value)
  }
}

/**
 * Thread-safe sliding average filter with transient spike rejection and automatic
 * re-anchoring after [maxConsecutiveRejects] sustained readings.
 */
class SlidingWindowSmoother(
    private val windowSize: Int = 4,
    private val maxTempStepC: Double = 8.0,
    private val maxHumStepPct: Double = 20.0,
    private val maxConsecutiveRejects: Int = 3
) {
  init {
    require(windowSize >= 1) { "windowSize must be >= 1" }
    require(maxConsecutiveRejects >= 1) { "maxConsecutiveRejects must be >= 1" }
  }

  private val tempWindow = ArrayDeque<Double>(windowSize)
  private val humWindow = ArrayDeque<Double>(windowSize)
  private var lastTemp: Double? = null
  private var lastHum: Double? = null
  private var tempRejects = 0
  private var humRejects = 0

  @Synchronized
  fun reset() {
    tempWindow.clear()
    humWindow.clear()
    lastTemp = null
    lastHum = null
    tempRejects = 0
    humRejects = 0
  }

  @Synchronized
  fun addTemperature(rawTempC: Double): Double? {
    if (!TelemetryMath.isTempInBounds(rawTempC)) {
      return averageTemperature()
    }
    val prev = lastTemp
    if (prev != null && abs(rawTempC - prev) > maxTempStepC) {
      tempRejects++
      if (tempRejects < maxConsecutiveRejects) {
        return averageTemperature()
      }
      // Sustained step change: reset window around new regime.
      tempWindow.clear()
    }
    tempRejects = 0
    lastTemp = rawTempC
    if (tempWindow.size >= windowSize) {
      tempWindow.removeFirst()
    }
    tempWindow.addLast(rawTempC)
    return averageTemperature()
  }

  @Synchronized
  fun addHumidity(rawHumPct: Double): Double? {
    if (!TelemetryMath.isHumidityInBounds(rawHumPct)) {
      return averageHumidity()
    }
    val prev = lastHum
    if (prev != null && abs(rawHumPct - prev) > maxHumStepPct) {
      humRejects++
      if (humRejects < maxConsecutiveRejects) {
        return averageHumidity()
      }
      humWindow.clear()
    }
    humRejects = 0
    lastHum = rawHumPct
    if (humWindow.size >= windowSize) {
      humWindow.removeFirst()
    }
    humWindow.addLast(rawHumPct)
    return averageHumidity()
  }

  @Synchronized
  fun averageTemperature(): Double? =
      if (tempWindow.isEmpty()) null else tempWindow.sum() / tempWindow.size

  @Synchronized
  fun averageHumidity(): Double? =
      if (humWindow.isEmpty()) null else humWindow.sum() / humWindow.size
}

/**
 * Defensive BLE GATT payload parser that rejects malformed UTF-8, NUL/control bytes,
 * oversized frames, non-finite numbers, and physically out-of-range readings.
 */
object GattPayloadParser {
  private const val MAX_SCALAR_BYTES = 32
  private const val MAX_JSON_BYTES = 512

  private val JSON_FIELD_REGEX = Regex(""""([a-zA-Z0-9_]+)"\s*:\s*([-+]?[0-9]+(?:\.[0-9]+)?)""")

  private fun decodeStrictUtf8(bytes: ByteArray?, maxBytes: Int): String? {
    if (bytes == null || bytes.isEmpty() || bytes.size > maxBytes) {
      return null
    }
    for (b in bytes) {
      val unsigned = b.toInt() and 0xFF
      if (unsigned == 0) {
        return null
      }
      if (unsigned < 0x20 && unsigned != 0x09 && unsigned != 0x0A && unsigned != 0x0D) {
        return null
      }
      if (unsigned == 0x7F) {
        return null
      }
    }
    val decoder = Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
    val decoded = runCatching {
      decoder.decode(ByteBuffer.wrap(bytes)).toString()
    }.getOrNull() ?: return null
    val trimmed = decoded.trim()
    return trimmed.ifEmpty { null }
  }

  fun parseTemperatureBytes(bytes: ByteArray?): Double? {
    val text = decodeStrictUtf8(bytes, MAX_SCALAR_BYTES) ?: return null
    val parsed = text.toDoubleOrNull() ?: return null
    return parsed.takeIf { TelemetryMath.isTempInBounds(it) }
  }

  fun parseHumidityBytes(bytes: ByteArray?): Double? {
    val text = decodeStrictUtf8(bytes, MAX_SCALAR_BYTES) ?: return null
    val parsed = text.toDoubleOrNull() ?: return null
    return parsed.takeIf { TelemetryMath.isHumidityInBounds(it) }
  }

  fun parseJsonTelemetryBytes(bytes: ByteArray?): ParsedTelemetry? {
    val text = decodeStrictUtf8(bytes, MAX_JSON_BYTES) ?: return null
    if (!text.startsWith("{") || !text.endsWith("}")) {
      return null
    }
    val fields = HashMap<String, Double>()
    for (match in JSON_FIELD_REGEX.findAll(text)) {
      val key = match.groupValues[1]
      val num = match.groupValues[2].toDoubleOrNull() ?: continue
      if (num.isFinite()) {
        fields[key] = num
      }
    }
    val tempC = fields["temp_c"] ?: return null
    val humPct = fields["hum_pct"] ?: return null
    if (!TelemetryMath.isTempInBounds(tempC) || !TelemetryMath.isHumidityInBounds(humPct)) {
      return null
    }
    return ParsedTelemetry(
        tempC = tempC,
        humPct = humPct,
        heatIndexC = fields["heat_index_c"],
        dewPointC = fields["dew_point_c"]
    )
  }
}
