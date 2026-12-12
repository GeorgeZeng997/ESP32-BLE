#include <Arduino.h>
#include <NimBLEDevice.h>
#include <atomic>
#include <limits.h>
#include <stdio.h>
#include <string.h>

#include "dht11_math.h"

#ifndef DHT11_PIN
#define DHT11_PIN 4
#endif

// GPIO where the DHT11 data pin is connected. Override via build_flags in platformio.ini.
constexpr uint8_t kDhtPin = static_cast<uint8_t>(DHT11_PIN);

constexpr char kDeviceName[] = "ESP32-DHT11";
constexpr char kServiceUuid[] = "6e400001-b5a3-f393-e0a9-e50e24dcca9e";
constexpr char kTempCharUuid[] = "6e400002-b5a3-f393-e0a9-e50e24dcca9e";
constexpr char kHumCharUuid[] = "6e400003-b5a3-f393-e0a9-e50e24dcca9e";
constexpr char kJsonCharUuid[] = "6e400004-b5a3-f393-e0a9-e50e24dcca9e";

constexpr uint16_t kPreferredMtu = 247;
constexpr uint32_t kSampleIntervalMs = 2000;
constexpr uint32_t kMinReadIntervalMs = 1000;
constexpr uint32_t kPulseTimeout = UINT32_MAX;

NimBLEServer *gServer = nullptr;
NimBLECharacteristic *gTempChar = nullptr;
NimBLECharacteristic *gHumChar = nullptr;
NimBLECharacteristic *gJsonChar = nullptr;

SampleSmoother gSmoother;
SpikeFilter gSpikeFilter;
portMUX_TYPE gDhtMux = portMUX_INITIALIZER_UNLOCKED;

std::atomic<bool> gAdvRestartPending{false};
std::atomic<uint16_t> gNegotiatedMtu{23};

uint32_t gReadsOk = 0;
uint32_t gReadsErr = 0;
uint32_t gReadsSpikeRejected = 0;
uint32_t gLastReadMs = 0;
bool gHasReadAttempt = false;
int gLastRawTemp = 0;
int gLastRawHum = 0;

char gSerialLine[64];
size_t gSerialPos = 0;
bool gSerialOverflow = false;

class ServerCallbacks : public NimBLEServerCallbacks {
  void onConnect(NimBLEServer *server, ble_gap_conn_desc *) override {
    if (server != nullptr && server->getConnectedCount() < CONFIG_BT_NIMBLE_MAX_CONNECTIONS) {
      gAdvRestartPending.store(true, std::memory_order_release);
    }
  }

  void onDisconnect(NimBLEServer *, ble_gap_conn_desc *) override {
    gNegotiatedMtu.store(23, std::memory_order_relaxed);
    gAdvRestartPending.store(true, std::memory_order_release);
  }

  void onMTUChange(uint16_t mtu, ble_gap_conn_desc *) override {
    gNegotiatedMtu.store(mtu, std::memory_order_relaxed);
  }
};

ServerCallbacks gServerCallbacks;

// Wait while the DHT11 data line stays at `level`.
// Returns kPulseTimeout on timeout, 0 if already at the opposite level, or loop count.
static uint32_t expectPulse(bool level) {
  constexpr uint32_t kMaxCycles = 12000;  // ~120us safety ceiling on 240MHz ESP32.
  uint32_t count = 0;
  while (digitalRead(kDhtPin) == level) {
    if (++count >= kMaxCycles) {
      return kPulseTimeout;
    }
  }
  return count;
}

// Read temperature (C) and humidity (%) from DHT11. Returns true on success.
static bool readDht11(int &temperatureC, int &humidity) {
  uint8_t data[5] = {0, 0, 0, 0, 0};

  // Send host start signal outside the critical section so BLE/FreeRTOS ticks run normally.
  pinMode(kDhtPin, OUTPUT);
  digitalWrite(kDhtPin, HIGH);
  delay(20);
  digitalWrite(kDhtPin, LOW);
  delay(20);  // Datasheet: >= 18ms LOW pulse.
  digitalWrite(kDhtPin, HIGH);
  delayMicroseconds(35);
  pinMode(kDhtPin, INPUT_PULLUP);

  // Guard the ~4ms 40-bit microsecond pulse window from BLE/RTOS ISR jitter.
  uint32_t lowCycles[40];
  uint32_t highCycles[40];
  bool pulseOk = true;

  portENTER_CRITICAL(&gDhtMux);
  // Wait out any remaining host release-HIGH tail (0 cycles is valid if sensor already pulled LOW).
  const uint32_t releaseHigh = expectPulse(HIGH);
  const uint32_t presenceLow = (releaseHigh != kPulseTimeout) ? expectPulse(LOW) : kPulseTimeout;
  const uint32_t presenceHigh =
      (presenceLow > 0U && presenceLow != kPulseTimeout) ? expectPulse(HIGH) : kPulseTimeout;

  if (presenceHigh == 0U || presenceHigh == kPulseTimeout) {
    pulseOk = false;
  } else {
    for (int i = 0; i < 40; ++i) {
      lowCycles[i] = expectPulse(LOW);
      highCycles[i] = expectPulse(HIGH);
      if (lowCycles[i] == 0U || lowCycles[i] == kPulseTimeout ||
          highCycles[i] == 0U || highCycles[i] == kPulseTimeout) {
        pulseOk = false;
        break;
      }
    }
  }
  portEXIT_CRITICAL(&gDhtMux);

  if (!pulseOk) {
    return false;
  }

  for (int i = 0; i < 40; ++i) {
    data[i / 8] <<= 1;
    if (highCycles[i] > lowCycles[i]) {
      data[i / 8] |= 1U;
    }
  }

  return decodeDht11Frame(data, temperatureC, humidity);
}

static bool readDht11WithRetry(int &temperatureC, int &humidity) {
  constexpr int kAttempts = 3;
  for (int i = 0; i < kAttempts; ++i) {
    if (readDht11(temperatureC, humidity)) {
      return true;
    }
    if (i + 1 < kAttempts) {
      delay(80);
    }
  }
  return false;
}

static void publishCharacteristic(NimBLECharacteristic *characteristic, const char *buf, size_t len) {
  if (characteristic == nullptr || buf == nullptr || len == 0U) {
    return;
  }
  const auto *bytes = reinterpret_cast<const uint8_t *>(buf);
  characteristic->setValue(bytes, len);
  if (gServer != nullptr && gServer->getConnectedCount() > 0 &&
      characteristic->getSubscribedCount() > 0) {
    characteristic->notify(bytes, len);
  }
}

static void maintainAdvertising() {
  if (gServer == nullptr) {
    return;
  }
  const bool requested = gAdvRestartPending.exchange(false, std::memory_order_acq_rel);
  NimBLEAdvertising *advertising = NimBLEDevice::getAdvertising();
  if (advertising == nullptr) {
    return;
  }
  const size_t peers = gServer->getConnectedCount();
  if ((requested || !advertising->isAdvertising()) && peers < CONFIG_BT_NIMBLE_MAX_CONNECTIONS) {
    if (!advertising->isAdvertising()) {
      NimBLEDevice::startAdvertising();
    }
  }
}

static void publishReading(int rawTempC, int rawHumPct) {
  if (!gSpikeFilter.accept(rawTempC, rawHumPct)) {
    ++gReadsSpikeRejected;
    ++gReadsErr;
    Serial.printf("[WARN] DHT11 spike rejected raw=%d C / %d %% (last=%d C / %d %%)\n",
                  rawTempC, rawHumPct, gSpikeFilter.lastAcceptedTempC,
                  gSpikeFilter.lastAcceptedHumPct);
    return;
  }

  ++gReadsOk;
  gLastRawTemp = rawTempC;
  gLastRawHum = rawHumPct;
  gSmoother.add(rawTempC, rawHumPct);

  const int smoothTemp = gSmoother.avgTemp();
  const int smoothHum = gSmoother.avgHum();
  const float heatIdxC =
      computeHeatIndexC(static_cast<float>(smoothTemp), static_cast<float>(smoothHum));
  const float dewPointC =
      computeDewPointC(static_cast<float>(smoothTemp), static_cast<float>(smoothHum));

  char tempBuf[16];
  char humBuf[16];
  char jsonBuf[192];
  const size_t tempLen = formatIntField(tempBuf, sizeof(tempBuf), smoothTemp);
  const size_t humLen = formatIntField(humBuf, sizeof(humBuf), smoothHum);
  const size_t jsonLen = formatTelemetryJson(jsonBuf, sizeof(jsonBuf), smoothTemp, smoothHum,
                                             heatIdxC, dewPointC, gReadsOk, gReadsErr);

  publishCharacteristic(gTempChar, tempBuf, tempLen);
  publishCharacteristic(gHumChar, humBuf, humLen);
  publishCharacteristic(gJsonChar, jsonBuf, jsonLen);

  Serial.printf("[DHT11] Temp raw/smooth: %d/%d C | Hum raw/smooth: %d/%d %% | HI: %.1f C | Dew: %.1f C\n",
                rawTempC, smoothTemp, rawHumPct, smoothHum, heatIdxC, dewPointC);
}

static char *trimCommand(char *line) {
  while (*line == ' ' || *line == '\t') {
    ++line;
  }
  size_t len = strlen(line);
  while (len > 0U && (line[len - 1U] == ' ' || line[len - 1U] == '\t')) {
    line[--len] = '\0';
  }
  return line;
}

static void handleSerialCommand(char *rawCmd) {
  const char *cmd = trimCommand(rawCmd);
  if (strcasecmp(cmd, "STATUS") == 0) {
    const unsigned peers = gServer ? static_cast<unsigned>(gServer->getConnectedCount()) : 0U;
    const unsigned mtu = static_cast<unsigned>(gNegotiatedMtu.load(std::memory_order_relaxed));
    Serial.printf(
        "STATUS pin=%u ble_peers=%u mtu=%u ok=%lu err=%lu spikes=%lu temp_smooth=%d hum_smooth=%d heap=%lu uptime_ms=%lu\n",
        static_cast<unsigned>(kDhtPin),
        peers,
        mtu,
        static_cast<unsigned long>(gReadsOk),
        static_cast<unsigned long>(gReadsErr),
        static_cast<unsigned long>(gReadsSpikeRejected),
        gSmoother.avgTemp(),
        gSmoother.avgHum(),
        static_cast<unsigned long>(ESP.getFreeHeap()),
        static_cast<unsigned long>(millis()));
  } else if (strcasecmp(cmd, "READ") == 0) {
    const uint32_t nowMs = static_cast<uint32_t>(millis());
    if (gHasReadAttempt && !isIntervalElapsed(nowMs, gLastReadMs, kMinReadIntervalMs)) {
      Serial.println("ERR DHT11 minimum 1s cooldown active");
      return;
    }
    int t = 0, h = 0;
    const bool ok = readDht11WithRetry(t, h);
    gLastReadMs = static_cast<uint32_t>(millis());
    gHasReadAttempt = true;
    if (ok) {
      publishReading(t, h);
    } else {
      ++gReadsErr;
      Serial.println("ERR DHT11 immediate read failed");
    }
  } else if (strcasecmp(cmd, "RESET") == 0) {
    gReadsOk = 0;
    gReadsErr = 0;
    gReadsSpikeRejected = 0;
    gSmoother.reset();
    gSpikeFilter.reset();
    Serial.println("OK stats and filters reset");
  } else if (strcasecmp(cmd, "HELP") == 0) {
    Serial.println("Commands: STATUS | READ | RESET | HELP");
  } else if (cmd[0] != '\0') {
    Serial.printf("ERR unknown command \"%s\" (type HELP)\n", cmd);
  }
}

static void pollSerial() {
  while (Serial.available() > 0) {
    const int ch = Serial.read();
    if (ch < 0) break;
    if (ch == '\r' || ch == '\n') {
      if (gSerialOverflow) {
        Serial.println("ERR command too long");
      } else if (gSerialPos > 0U) {
        gSerialLine[gSerialPos] = '\0';
        handleSerialCommand(gSerialLine);
      }
      gSerialPos = 0;
      gSerialOverflow = false;
    } else if (gSerialOverflow) {
      continue;
    } else if (gSerialPos + 1U < sizeof(gSerialLine)) {
      if (ch >= 0x20 && ch <= 0x7E) {
        gSerialLine[gSerialPos++] = static_cast<char>(ch);
      }
    } else {
      gSerialOverflow = true;
    }
  }
}

static void setupBle() {
  NimBLEDevice::init(kDeviceName);
  NimBLEDevice::setMTU(kPreferredMtu);
  NimBLEDevice::setPower(ESP_PWR_LVL_N3);  // Moderate TX power to reduce brownout risk.
  gServer = NimBLEDevice::createServer();
  gServer->setCallbacks(&gServerCallbacks);
  gServer->advertiseOnDisconnect(true);
  NimBLEService *service = gServer->createService(kServiceUuid);

  gTempChar = service->createCharacteristic(
      kTempCharUuid, NIMBLE_PROPERTY::READ | NIMBLE_PROPERTY::NOTIFY);
  gHumChar = service->createCharacteristic(
      kHumCharUuid, NIMBLE_PROPERTY::READ | NIMBLE_PROPERTY::NOTIFY);
  gJsonChar = service->createCharacteristic(
      kJsonCharUuid, NIMBLE_PROPERTY::READ | NIMBLE_PROPERTY::NOTIFY);

  gTempChar->setValue("--");
  gHumChar->setValue("--");
  gJsonChar->setValue("{}");

  service->start();

  NimBLEAdvertising *advertising = NimBLEDevice::getAdvertising();
  advertising->addServiceUUID(kServiceUuid);
  advertising->setScanResponse(true);
  advertising->start();
}

void setup() {
  Serial.begin(115200);
  pinMode(kDhtPin, INPUT_PULLUP);
  setupBle();
  gLastReadMs = static_cast<uint32_t>(millis());
  Serial.println("[BOOT] ESP32 DHT11 BLE publisher started (commands: STATUS, READ, RESET, HELP)");
}

void loop() {
  pollSerial();
  maintainAdvertising();

  const uint32_t nowMs = static_cast<uint32_t>(millis());
  if (!isIntervalElapsed(nowMs, gLastReadMs, kSampleIntervalMs)) {
    delay(20);
    return;
  }

  int temperatureC = 0;
  int humidity = 0;
  const bool ok = readDht11WithRetry(temperatureC, humidity);
  gLastReadMs = static_cast<uint32_t>(millis());
  gHasReadAttempt = true;

  if (!ok) {
    ++gReadsErr;
    Serial.printf("[WARN] DHT11 read failed after retries (ok=%lu err=%lu)\n",
                  static_cast<unsigned long>(gReadsOk),
                  static_cast<unsigned long>(gReadsErr));
    return;
  }

  publishReading(temperatureC, humidity);
}
