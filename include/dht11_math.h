#pragma once

#include <math.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>

// Physical validity bounds for DHT11 and extended-range variants.
constexpr int kMinValidTempC = -20;
constexpr int kMaxValidTempC = 60;
constexpr int kMinValidHumPct = 1;
constexpr int kMaxValidHumPct = 100;

inline bool isReadingInBounds(int tempC, int humPct) {
  return tempC >= kMinValidTempC && tempC <= kMaxValidTempC &&
         humPct >= kMinValidHumPct && humPct <= kMaxValidHumPct;
}

// Wrap-around-safe 32-bit unsigned millisecond interval helpers.
inline uint32_t elapsedMillis(uint32_t nowMs, uint32_t previousMs) {
  return static_cast<uint32_t>(nowMs - previousMs);
}

inline bool isIntervalElapsed(uint32_t nowMs, uint32_t previousMs, uint32_t intervalMs) {
  return elapsedMillis(nowMs, previousMs) >= intervalMs;
}

// Symmetric half-away-from-zero integer division.
inline int roundDivInt(int32_t sum, int32_t count) {
  if (count <= 0) {
    return 0;
  }
  return (sum >= 0) ? static_cast<int>((sum + count / 2) / count)
                    : static_cast<int>((sum - count / 2) / count);
}

// Rolling average filter to smooth discrete DHT11 readings.
struct SampleSmoother {
  static constexpr size_t kWindow = 4;
  int temps[kWindow] = {0};
  int hums[kWindow] = {0};
  size_t count = 0;
  size_t idx = 0;

  void reset() {
    for (size_t i = 0; i < kWindow; ++i) {
      temps[i] = 0;
      hums[i] = 0;
    }
    count = 0;
    idx = 0;
  }

  bool hasSamples() const { return count > 0; }

  void add(int t, int h) {
    temps[idx] = t;
    hums[idx] = h;
    idx = (idx + 1) % kWindow;
    if (count < kWindow) {
      ++count;
    }
  }

  int avgTemp() const {
    if (count == 0) return 0;
    int32_t sum = 0;
    for (size_t i = 0; i < count; ++i) sum += temps[i];
    return roundDivInt(sum, static_cast<int32_t>(count));
  }

  int avgHum() const {
    if (count == 0) return 0;
    int32_t sum = 0;
    for (size_t i = 0; i < count; ++i) sum += hums[i];
    return roundDivInt(sum, static_cast<int32_t>(count));
  }
};

// Rejects transient single/double-sample sensor glitches while re-anchoring
// automatically if a genuine step change persists for kMaxConsecutiveRejects samples.
struct SpikeFilter {
  static constexpr int kMaxTempStepC = 8;
  static constexpr int kMaxHumStepPct = 20;
  static constexpr uint8_t kMaxConsecutiveRejects = 3;

  bool hasBaseline = false;
  int lastAcceptedTempC = 0;
  int lastAcceptedHumPct = 0;
  uint8_t consecutiveRejects = 0;

  void reset() {
    hasBaseline = false;
    lastAcceptedTempC = 0;
    lastAcceptedHumPct = 0;
    consecutiveRejects = 0;
  }

  bool accept(int tempC, int humPct) {
    if (!isReadingInBounds(tempC, humPct)) {
      return false;
    }
    if (!hasBaseline) {
      hasBaseline = true;
      lastAcceptedTempC = tempC;
      lastAcceptedHumPct = humPct;
      consecutiveRejects = 0;
      return true;
    }

    const int dTemp = (tempC >= lastAcceptedTempC)
                          ? (tempC - lastAcceptedTempC)
                          : (lastAcceptedTempC - tempC);
    const int dHum = (humPct >= lastAcceptedHumPct)
                         ? (humPct - lastAcceptedHumPct)
                         : (lastAcceptedHumPct - humPct);
    if (dTemp > kMaxTempStepC || dHum > kMaxHumStepPct) {
      ++consecutiveRejects;
      if (consecutiveRejects < kMaxConsecutiveRejects) {
        return false;
      }
    }

    lastAcceptedTempC = tempC;
    lastAcceptedHumPct = humPct;
    consecutiveRejects = 0;
    return true;
  }
};

// Validate 5-byte DHT11 frame checksum, decimal nibbles, and physical bounds.
// Output parameters are left untouched on failure.
inline bool decodeDht11Frame(const uint8_t *data, int &temperatureC, int &humidityPct) {
  if (data == nullptr) {
    return false;
  }
  const uint8_t checksum =
      static_cast<uint8_t>((data[0] + data[1] + data[2] + data[3]) & 0xFFU);
  if (checksum != data[4]) {
    return false;
  }
  // DHT11 decimal fields are 0 (standard) or 0..9 (DHT11-Plus); higher values indicate noise.
  if (data[1] > 9U || (data[3] & 0x7FU) > 9U) {
    return false;
  }

  const int hum = static_cast<int>(data[0]);
  int temp = static_cast<int>(data[2]);
  if ((data[3] & 0x80U) != 0U) {
    temp = -temp;
  }
  if (!isReadingInBounds(temp, hum)) {
    return false;
  }

  humidityPct = hum;
  temperatureC = temp;
  return true;
}

// Magnus-Tetens approximation for dew point (Celsius).
// Returns NAN for non-finite inputs; clamps finite inputs to avoid log(<=0) and div-by-zero.
inline float computeDewPointC(float tempC, float relHumidityPct) {
  if (!isfinite(tempC) || !isfinite(relHumidityPct)) {
    return NAN;
  }
  const float t = (tempC < -80.0f) ? -80.0f : ((tempC > 100.0f) ? 100.0f : tempC);
  const float rh =
      (relHumidityPct < 1.0f) ? 1.0f : ((relHumidityPct > 100.0f) ? 100.0f : relHumidityPct);

  constexpr float kA = 17.625f;
  constexpr float kB = 243.04f;
  const float alpha = logf(rh / 100.0f) + (kA * t) / (kB + t);
  const float denom = kA - alpha;
  if (!isfinite(denom) || fabsf(denom) < 1e-6f) {
    return t;
  }
  const float dp = (kB * alpha) / denom;
  return isfinite(dp) ? dp : t;
}

// NOAA Steadman / Rothfusz heat index approximation converted to Celsius.
// Returns NAN for non-finite inputs; clamps finite inputs safely.
inline float computeHeatIndexC(float tempC, float relHumidityPct) {
  if (!isfinite(tempC) || !isfinite(relHumidityPct)) {
    return NAN;
  }
  const float t = (tempC < -80.0f) ? -80.0f : ((tempC > 100.0f) ? 100.0f : tempC);
  const float rh =
      (relHumidityPct < 0.0f) ? 0.0f : ((relHumidityPct > 100.0f) ? 100.0f : relHumidityPct);

  const float tempF = t * 1.8f + 32.0f;
  float hiF = 0.5f * (tempF + 61.0f + ((tempF - 68.0f) * 1.2f) + (rh * 0.094f));
  if (((hiF + tempF) * 0.5f) >= 80.0f) {
    hiF = -42.379f + 2.04901523f * tempF + 10.14333127f * rh
          - 0.22475541f * tempF * rh - 0.00683783f * tempF * tempF
          - 0.05481717f * rh * rh + 0.00122874f * tempF * tempF * rh
          + 0.00085282f * tempF * rh * rh - 0.00000199f * tempF * tempF * rh * rh;
    if (rh < 13.0f && tempF >= 80.0f && tempF <= 112.0f) {
      const float inner = (17.0f - fabsf(tempF - 95.0f)) / 17.0f;
      if (inner > 0.0f) {
        hiF -= ((13.0f - rh) / 4.0f) * sqrtf(inner);
      }
    } else if (rh > 85.0f && tempF >= 80.0f && tempF <= 87.0f) {
      hiF += ((rh - 85.0f) / 10.0f) * ((87.0f - tempF) / 5.0f);
    }
  }
  return (hiF - 32.0f) * (5.0f / 9.0f);
}

// Bounds-checked integer formatter returning written byte count (0 on truncation/error).
inline size_t formatIntField(char *buf, size_t bufSize, int value) {
  if (buf == nullptr || bufSize == 0U) {
    return 0U;
  }
  const int written = snprintf(buf, bufSize, "%d", value);
  if (written <= 0 || static_cast<size_t>(written) >= bufSize) {
    buf[0] = '\0';
    return 0U;
  }
  return static_cast<size_t>(written);
}

// Bounds-checked JSON telemetry formatter. Sanitizes non-finite floats so output
// is always valid JSON, and returns 0 if the output buffer is too small.
inline size_t formatTelemetryJson(char *buf, size_t bufSize, int tempC, int humPct,
                                  float heatIdxC, float dewPointC, uint32_t readsOk,
                                  uint32_t readsErr) {
  if (buf == nullptr || bufSize == 0U) {
    return 0U;
  }
  const float safeHeatIdx = isfinite(heatIdxC) ? heatIdxC : static_cast<float>(tempC);
  const float safeDewPoint = isfinite(dewPointC) ? dewPointC : static_cast<float>(tempC);
  const int written = snprintf(
      buf, bufSize,
      "{\"temp_c\":%d,\"hum_pct\":%d,\"heat_index_c\":%.1f,\"dew_point_c\":%.1f,"
      "\"reads_ok\":%lu,\"reads_err\":%lu}",
      tempC, humPct, static_cast<double>(safeHeatIdx), static_cast<double>(safeDewPoint),
      static_cast<unsigned long>(readsOk), static_cast<unsigned long>(readsErr));
  if (written <= 0 || static_cast<size_t>(written) >= bufSize) {
    buf[0] = '\0';
    return 0U;
  }
  return static_cast<size_t>(written);
}
