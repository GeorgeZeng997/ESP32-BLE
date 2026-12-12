# ESP32 DHT11 BLE Android App

Minimal **Jetpack Compose** Android client that scans for the `ESP32-DHT11` BLE peripheral, subscribes to GATT notifications, and displays live temperature, relative humidity, and computed dew point.

## BLE GATT Profile

- **Device Name**: `ESP32-DHT11`
- **Service UUID**: `6e400001-b5a3-f393-e0a9-e50e24dcca9e`
- **Characteristics (`READ | NOTIFY`)**:
  - **Temperature**: `6e400002-b5a3-f393-e0a9-e50e24dcca9e`
  - **Humidity**: `6e400003-b5a3-f393-e0a9-e50e24dcca9e`
  - **JSON Telemetry**: `6e400004-b5a3-f393-e0a9-e50e24dcca9e`

## Build & Run

1. Open `android-app` in **Android Studio** (AGP 8.5+, JDK 17).
2. Run JVM unit tests: `./gradlew testDebugUnitTest`
3. Connect a physical Android device running **Android 8.0 (API 26)+**.
4. Build and launch the app, then tap **Scan & Connect**.
5. Tap **Disconnect** to stop notifications and release the GATT connection.

## Implementation Notes

- **Android 12+ Privacy**: `BLUETOOTH_SCAN` declares `usesPermissionFlags="neverForLocation"` so location permission is only requested on Android 11 and below.
- **Serialized GATT Queue**: All MTU requests, CCCD descriptor writes, and initial characteristic reads are serialized via `GattOperationQueue` with per-operation timeout recovery and connection-generation tracking to ignore stale callbacks after disconnect.
