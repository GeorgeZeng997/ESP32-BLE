package com.example.esp32dht11

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TelemetryMathTest {

  @Test
  fun dewPointAtFullHumidityMatchesDryBulb() {
    val dp = TelemetryMath.computeDewPointC(25.0, 100.0)
    assertNotNull(dp)
    assertEquals(25.0, dp!!, 0.05)
  }

  @Test
  fun dewPointAtRoomConditionsMatchesMagnusFormula() {
    val dp = TelemetryMath.computeDewPointC(25.0, 50.0)
    assertNotNull(dp)
    assertEquals(13.86, dp!!, 0.2)
  }

  @Test
  fun dewPointZeroAndNegativeHumidityAvoidLogZeroAndNaN() {
    val dpZero = TelemetryMath.computeDewPointC(25.0, 0.0)
    val dpNegative = TelemetryMath.computeDewPointC(25.0, -35.0)
    val dpOver = TelemetryMath.computeDewPointC(25.0, 150.0)
    assertNotNull(dpZero)
    assertNotNull(dpNegative)
    assertNotNull(dpOver)
    assertTrue(dpZero!!.isFinite())
    assertEquals(dpZero, dpNegative!!, 1e-6)
    assertEquals(25.0, dpOver!!, 0.05)
  }

  @Test
  fun dewPointSingularityAndNonFiniteInputsHandledSafely() {
    // Singularity temp = -243.04 C must be clamped safely to remain finite
    val dpSingularity = TelemetryMath.computeDewPointC(-243.04, 50.0)
    assertNotNull(dpSingularity)
    assertTrue(dpSingularity!!.isFinite())

    // Non-finite inputs must return null / "--"
    assertNull(TelemetryMath.computeDewPointC(Double.NaN, 50.0))
    assertNull(TelemetryMath.computeDewPointC(25.0, Double.NaN))
    assertNull(TelemetryMath.computeDewPointC(Double.POSITIVE_INFINITY, 50.0))
    assertNull(TelemetryMath.computeDewPointC(25.0, Double.NEGATIVE_INFINITY))
    assertEquals("--", TelemetryMath.formatDewPointText(Double.NaN, 50.0))
    assertEquals("--", TelemetryMath.formatDewPointText(25.0, null))
  }

  @Test
  fun slidingSmootherAveragesWindowRejectsSpikesAndReAnchors() {
    val smoother = SlidingWindowSmoother(
        windowSize = 4,
        maxTempStepC = 8.0,
        maxHumStepPct = 20.0,
        maxConsecutiveRejects = 3
    )

    // Out-of-bounds and NaN ignored before baseline
    assertNull(smoother.addTemperature(Double.NaN))
    assertNull(smoother.addTemperature(99.0))
    assertNull(smoother.addHumidity(0.0))

    // Normal rolling window fill and eviction
    assertEquals(24.0, smoother.addTemperature(24.0)!!, 1e-6)
    assertEquals(25.0, smoother.addTemperature(26.0)!!, 1e-6)
    assertEquals(25.0, smoother.addTemperature(25.0)!!, 1e-6)
    assertEquals(25.0, smoother.addTemperature(25.0)!!, 1e-6)
    // 5th reading evicts 24.0 -> (26 + 25 + 25 + 28) / 4 = 26.0
    assertEquals(26.0, smoother.addTemperature(28.0)!!, 1e-6)

    // Single and double spikes rejected without poisoning rolling average
    assertEquals(26.0, smoother.addTemperature(55.0)!!, 1e-6)
    assertEquals(26.0, smoother.addTemperature(55.0)!!, 1e-6)

    // 3rd consecutive reading at 55.0 re-anchors to new step change
    assertEquals(55.0, smoother.addTemperature(55.0)!!, 1e-6)

    // Humidity spike rejection + reset
    assertEquals(50.0, smoother.addHumidity(50.0)!!, 1e-6)
    assertEquals(50.0, smoother.addHumidity(95.0)!!, 1e-6)
    smoother.reset()
    assertNull(smoother.averageTemperature())
    assertNull(smoother.averageHumidity())
    assertEquals(95.0, smoother.addHumidity(95.0)!!, 1e-6)
  }

  @Test
  fun payloadParserHandlesValidAndMalformedBytesWithoutCrashing() {
    // Valid scalar payloads
    assertEquals(24.0, GattPayloadParser.parseTemperatureBytes("24".toByteArray())!!, 1e-6)
    assertEquals(-5.5, GattPayloadParser.parseTemperatureBytes(" -5.5 \r\n".toByteArray())!!, 1e-6)
    assertEquals(55.0, GattPayloadParser.parseHumidityBytes("55".toByteArray())!!, 1e-6)

    // Malformed, empty, null, binary, invalid UTF-8, NUL, oversized, NaN/Inf, out-of-range
    assertNull(GattPayloadParser.parseTemperatureBytes(null))
    assertNull(GattPayloadParser.parseTemperatureBytes(ByteArray(0)))
    assertNull(GattPayloadParser.parseTemperatureBytes("   ".toByteArray()))
    assertNull(GattPayloadParser.parseTemperatureBytes("NaN".toByteArray()))
    assertNull(GattPayloadParser.parseTemperatureBytes("Infinity".toByteArray()))
    assertNull(GattPayloadParser.parseTemperatureBytes("-Infinity".toByteArray()))
    assertNull(GattPayloadParser.parseTemperatureBytes("24C".toByteArray()))
    assertNull(GattPayloadParser.parseTemperatureBytes("--".toByteArray()))
    assertNull(GattPayloadParser.parseTemperatureBytes(byteArrayOf(0x32, 0x34, 0x00)))
    assertNull(GattPayloadParser.parseTemperatureBytes(byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x80.toByte())))
    assertNull(GattPayloadParser.parseTemperatureBytes("24".repeat(40).toByteArray()))
    assertNull(GattPayloadParser.parseTemperatureBytes("-21".toByteArray()))
    assertNull(GattPayloadParser.parseTemperatureBytes("61".toByteArray()))

    assertNull(GattPayloadParser.parseHumidityBytes("0".toByteArray()))
    assertNull(GattPayloadParser.parseHumidityBytes("-10".toByteArray()))
    assertNull(GattPayloadParser.parseHumidityBytes("101".toByteArray()))
    assertNull(GattPayloadParser.parseHumidityBytes(byteArrayOf(0x01, 0x02, 0x03)))
  }

  @Test
  fun jsonTelemetryParserHandlesValidTruncatedAndCorruptedPayloads() {
    val validJson =
        """{"temp_c":24,"hum_pct":55,"heat_index_c":24.5,"dew_point_c":14.4,"reads_ok":10,"reads_err":0}"""
    val parsed = GattPayloadParser.parseJsonTelemetryBytes(validJson.toByteArray())
    assertNotNull(parsed)
    assertEquals(24.0, parsed!!.tempC, 1e-6)
    assertEquals(55.0, parsed.humPct, 1e-6)
    assertEquals(24.5, parsed.heatIndexC!!, 1e-6)
    assertEquals(14.4, parsed.dewPointC!!, 1e-6)

    // Truncated MTU packet (no closing brace)
    assertNull(GattPayloadParser.parseJsonTelemetryBytes("""{"temp_c":24,"hum_pc""".toByteArray()))
    // Empty JSON object
    assertNull(GattPayloadParser.parseJsonTelemetryBytes("{}".toByteArray()))
    // Out-of-bounds values inside JSON
    assertNull(
        GattPayloadParser.parseJsonTelemetryBytes(
            """{"temp_c":99,"hum_pct":55}""".toByteArray()
        )
    )
    assertNull(
        GattPayloadParser.parseJsonTelemetryBytes(
            """{"temp_c":24,"hum_pct":0}""".toByteArray()
        )
    )
    // Invalid UTF-8 / oversized JSON
    assertNull(
        GattPayloadParser.parseJsonTelemetryBytes(
            byteArrayOf(0x7B, 0xFF.toByte(), 0x7D)
        )
    )
    assertNull(GattPayloadParser.parseJsonTelemetryBytes(("{" + " ".repeat(600) + "}").toByteArray()))
  }
}
