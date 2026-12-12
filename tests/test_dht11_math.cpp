#include <assert.h>
#include <limits.h>
#include <math.h>
#include <stdio.h>
#include <string.h>

#include "../include/dht11_math.h"

static void testFrameDecoding() {
  int temp = 99;
  int hum = 99;

  // Valid standard frame: 55% RH, 24 C, checksum = 79
  const uint8_t okFrame[5] = {55, 0, 24, 0, 79};
  assert(decodeDht11Frame(okFrame, temp, hum));
  assert(temp == 24 && hum == 55);

  // Valid negative temperature frame with decimal nibbles (DHT11-Plus style):
  // hum=40.5, temp=-5.3 -> byte3 = 0x80 | 3 = 0x83, checksum = (40 + 5 + 5 + 131) & 0xFF = 181
  const uint8_t negFrame[5] = {40, 5, 5, 0x83, 181};
  assert(decodeDht11Frame(negFrame, temp, hum));
  assert(temp == -5 && hum == 40);

  // Valid boundary values: -20 C / 1% RH and 60 C / 100% RH
  const uint8_t minFrame[5] = {1, 0, 20, 0x80, static_cast<uint8_t>((1 + 20 + 0x80) & 0xFF)};
  assert(decodeDht11Frame(minFrame, temp, hum));
  assert(temp == -20 && hum == 1);

  const uint8_t maxFrame[5] = {100, 0, 60, 0, 160};
  assert(decodeDht11Frame(maxFrame, temp, hum));
  assert(temp == 60 && hum == 100);

  // Null pointer rejected without modifying outputs
  temp = 17;
  hum = 42;
  assert(!decodeDht11Frame(nullptr, temp, hum));
  assert(temp == 17 && hum == 42);

  // All-zero frame (accidental checksum 0 == 0) rejected because humidity < 1
  const uint8_t zeroFrame[5] = {0, 0, 0, 0, 0};
  assert(!decodeDht11Frame(zeroFrame, temp, hum));
  assert(temp == 17 && hum == 42);

  // Bad checksum rejected
  const uint8_t badChecksum[5] = {55, 0, 24, 0, 80};
  assert(!decodeDht11Frame(badChecksum, temp, hum));
  assert(temp == 17 && hum == 42);

  // Out-of-bounds physical values rejected even with valid checksum
  const uint8_t bogusHum[5] = {150, 0, 24, 0, 174};
  assert(!decodeDht11Frame(bogusHum, temp, hum));
  const uint8_t bogusHighTemp[5] = {50, 0, 61, 0, 111};
  assert(!decodeDht11Frame(bogusHighTemp, temp, hum));
  const uint8_t bogusLowTemp[5] = {50, 0, 21, 0x80, static_cast<uint8_t>((50 + 21 + 0x80) & 0xFF)};
  assert(!decodeDht11Frame(bogusLowTemp, temp, hum));

  // Invalid decimal nibbles (> 9) rejected even with valid checksum
  const uint8_t badHumDec[5] = {50, 12, 24, 0, 86};
  assert(!decodeDht11Frame(badHumDec, temp, hum));
  const uint8_t badTempDec[5] = {50, 0, 24, 15, 89};
  assert(!decodeDht11Frame(badTempDec, temp, hum));
  assert(temp == 17 && hum == 42);
}

static void testSampleSmoother() {
  SampleSmoother sm;
  assert(!sm.hasSamples());
  assert(sm.avgTemp() == 0 && sm.avgHum() == 0);

  sm.add(24, 50);
  assert(sm.hasSamples() && sm.count == 1);
  assert(sm.avgTemp() == 24 && sm.avgHum() == 50);

  sm.add(26, 54);
  assert(sm.avgTemp() == 25 && sm.avgHum() == 52);

  // Fill 4-sample window and verify rolling eviction on 5th sample
  sm.add(25, 52);
  sm.add(25, 52);
  assert(sm.count == 4);
  assert(sm.avgTemp() == 25 && sm.avgHum() == 52);

  // Evict 24/50 -> window becomes {26, 25, 25, 28} avg=26; hums {54, 52, 52, 58} avg=54
  sm.add(28, 58);
  assert(sm.count == 4);
  assert(sm.avgTemp() == 26 && sm.avgHum() == 54);

  // Negative temperature symmetric half-away-from-zero rounding: (-3 + -4) / 2 = -3.5 -> -4
  sm.reset();
  assert(!sm.hasSamples() && sm.count == 0 && sm.avgTemp() == 0);
  sm.add(-3, 40);
  sm.add(-4, 41);
  assert(sm.avgTemp() == -4);
  assert(sm.avgHum() == 41);
}

static void testSpikeFilter() {
  SpikeFilter sf;

  // Out-of-bounds rejected before baseline
  assert(!sf.accept(90, 50));
  assert(!sf.accept(25, 0));
  assert(!sf.hasBaseline);

  // First valid reading establishes baseline
  assert(sf.accept(24, 55));
  assert(sf.hasBaseline && sf.lastAcceptedTempC == 24 && sf.lastAcceptedHumPct == 55);

  // Normal gradual drift accepted
  assert(sf.accept(26, 58));
  assert(sf.lastAcceptedTempC == 26 && sf.lastAcceptedHumPct == 58);

  // Single and double transient temperature/humidity spikes rejected
  assert(!sf.accept(55, 58));
  assert(sf.consecutiveRejects == 1);
  assert(!sf.accept(26, 95));
  assert(sf.consecutiveRejects == 2);

  // Returning to normal resets reject counter
  assert(sf.accept(27, 60));
  assert(sf.consecutiveRejects == 0);

  // Sustained real step change re-anchors on the 3rd consecutive reading
  assert(!sf.accept(10, 60));
  assert(!sf.accept(10, 60));
  assert(sf.accept(10, 60));
  assert(sf.lastAcceptedTempC == 10 && sf.consecutiveRejects == 0);

  // Reset clears baseline
  sf.reset();
  assert(!sf.hasBaseline && sf.consecutiveRejects == 0);
  assert(sf.accept(50, 90));
}

static void testDewPointAndHeatIndexBoundaries() {
  // Dew point at 100% RH equals dry-bulb temperature
  const float dp100 = computeDewPointC(25.0f, 100.0f);
  assert(isfinite(dp100) && fabsf(dp100 - 25.0f) < 0.05f);

  // Standard room condition: 25 C, 50% RH -> ~13.86 C
  const float dpRoom = computeDewPointC(25.0f, 50.0f);
  assert(isfinite(dpRoom) && fabsf(dpRoom - 13.86f) < 0.2f);

  // Zero and negative humidity must NOT produce log(0) -Inf or NaN
  const float dpZeroRh = computeDewPointC(25.0f, 0.0f);
  const float dpNegRh = computeDewPointC(25.0f, -40.0f);
  assert(isfinite(dpZeroRh));
  assert(isfinite(dpNegRh));
  assert(fabsf(dpZeroRh - dpNegRh) < 1e-4f);

  // >100% humidity clamps to 100%
  const float dpOverRh = computeDewPointC(25.0f, 150.0f);
  assert(isfinite(dpOverRh) && fabsf(dpOverRh - 25.0f) < 0.05f);

  // Division-by-zero singularity temp = -243.04 C must remain finite via clamping
  const float dpSingularity = computeDewPointC(-243.04f, 50.0f);
  assert(isfinite(dpSingularity));

  // Non-finite inputs return NaN safely (never silent garbage)
  assert(isnan(computeDewPointC(NAN, 50.0f)));
  assert(isnan(computeDewPointC(25.0f, NAN)));
  assert(isnan(computeDewPointC(INFINITY, 50.0f)));
  assert(isnan(computeDewPointC(25.0f, -INFINITY)));

  // Heat index: warm/humid increases above dry-bulb
  const float hiWarm = computeHeatIndexC(32.0f, 70.0f);
  assert(isfinite(hiWarm) && hiWarm > 35.0f && hiWarm < 45.0f);

  // Heat index: low-RH adjustment branch (35 C = 95 F, 10% RH)
  const float hiDryHot = computeHeatIndexC(35.0f, 10.0f);
  assert(isfinite(hiDryHot) && hiDryHot < 35.0f && hiDryHot > 28.0f);

  // Heat index: high-RH adjustment branch (29 C = 84.2 F, 90% RH)
  const float hiHumidWarm = computeHeatIndexC(29.0f, 90.0f);
  assert(isfinite(hiHumidWarm) && hiHumidWarm > 33.0f && hiHumidWarm < 42.0f);

  // Heat index: negative/over-100 RH and non-finite inputs
  assert(isfinite(computeHeatIndexC(20.0f, -10.0f)));
  assert(isfinite(computeHeatIndexC(20.0f, 120.0f)));
  assert(isnan(computeHeatIndexC(NAN, 50.0f)));
  assert(isnan(computeHeatIndexC(25.0f, INFINITY)));
}

static void testMillisWrapAround() {
  // Normal interval progression
  assert(elapsedMillis(3000U, 1000U) == 2000U);
  assert(isIntervalElapsed(3000U, 1000U, 2000U));
  assert(!isIntervalElapsed(2999U, 1000U, 2000U));

  // 32-bit wrap-around across 0xFFFFFFFF -> 0x00000000
  const uint32_t beforeWrap = 0xFFFFFC18U;  // UINT32_MAX - 999
  const uint32_t justBeforeTarget = 0x000003E7U;  // 1999ms after beforeWrap
  const uint32_t atTarget = 0x000003E8U;          // 2000ms after beforeWrap
  assert(elapsedMillis(justBeforeTarget, beforeWrap) == 1999U);
  assert(!isIntervalElapsed(justBeforeTarget, beforeWrap, 2000U));
  assert(elapsedMillis(atTarget, beforeWrap) == 2000U);
  assert(isIntervalElapsed(atTarget, beforeWrap, 2000U));

  // Exact rollover 0xFFFFFFFF -> 0x00000000 is 1 ms
  assert(elapsedMillis(0U, 0xFFFFFFFFU) == 1U);
  assert(!isIntervalElapsed(0U, 0xFFFFFFFFU, 2U));
  assert(isIntervalElapsed(0U, 0xFFFFFFFFU, 1U));
}

static void testTelemetryFormatting() {
  char intBuf[16];
  assert(formatIntField(intBuf, sizeof(intBuf), -20) == 3U);
  assert(strcmp(intBuf, "-20") == 0);
  // Too-small buffer rejected cleanly without partial garbage
  char tiny[3];
  assert(formatIntField(tiny, sizeof(tiny), -20) == 0U);
  assert(tiny[0] == '\0');
  assert(formatIntField(nullptr, 16, 10) == 0U);
  assert(formatIntField(intBuf, 0, 10) == 0U);

  // Full JSON telemetry formatting
  char jsonBuf[192];
  const size_t len = formatTelemetryJson(jsonBuf, sizeof(jsonBuf), 24, 55, 24.5f, 14.4f, 12U, 3U);
  assert(len > 0U && len < sizeof(jsonBuf));
  assert(strcmp(jsonBuf,
                "{\"temp_c\":24,\"hum_pct\":55,\"heat_index_c\":24.5,"
                "\"dew_point_c\":14.4,\"reads_ok\":12,\"reads_err\":3}") == 0);

  // NaN / Inf floats sanitized to valid numeric JSON (no "nan" or "inf")
  const size_t sanLen =
      formatTelemetryJson(jsonBuf, sizeof(jsonBuf), 22, 50, NAN, INFINITY, UINT32_MAX, UINT32_MAX);
  assert(sanLen > 0U);
  assert(strstr(jsonBuf, "nan") == nullptr);
  assert(strstr(jsonBuf, "inf") == nullptr);
  assert(strstr(jsonBuf, "\"heat_index_c\":22.0") != nullptr);
  assert(strstr(jsonBuf, "\"dew_point_c\":22.0") != nullptr);

  // Truncated JSON buffer rejected cleanly
  char smallJson[32];
  assert(formatTelemetryJson(smallJson, sizeof(smallJson), 24, 55, 24.5f, 14.4f, 1U, 0U) == 0U);
  assert(smallJson[0] == '\0');
  assert(formatTelemetryJson(nullptr, 192, 24, 55, 24.5f, 14.4f, 1U, 0U) == 0U);
}

int main() {
  testFrameDecoding();
  testSampleSmoother();
  testSpikeFilter();
  testDewPointAndHeatIndexBoundaries();
  testMillisWrapAround();
  testTelemetryFormatting();

  printf("All C++ dht11_math unit tests passed.\n");
  return 0;
}
