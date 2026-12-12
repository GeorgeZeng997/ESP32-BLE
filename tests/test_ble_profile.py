#!/usr/bin/env python3
"""Verify BLE profile alignment and hardening invariants across ESP32 firmware and Android client."""

from pathlib import Path
import re
import unittest

ROOT = Path(__file__).resolve().parent.parent
ANDROID_MAIN_DIR = (
    ROOT / "android-app" / "app" / "src" / "main" / "java" / "com" / "example" / "esp32dht11"
)
ANDROID_TEST_DIR = (
    ROOT / "android-app" / "app" / "src" / "test" / "java" / "com" / "example" / "esp32dht11"
)


class TestBleProfileConsistency(unittest.TestCase):
    def test_uuids_and_device_name_match(self) -> None:
        fw = (ROOT / "src" / "main.cpp").read_text(encoding="utf-8")
        kt = (ANDROID_MAIN_DIR / "MainActivity.kt").read_text(encoding="utf-8")

        for uuid in (
            "6e400001-b5a3-f393-e0a9-e50e24dcca9e",
            "6e400002-b5a3-f393-e0a9-e50e24dcca9e",
            "6e400003-b5a3-f393-e0a9-e50e24dcca9e",
            "6e400004-b5a3-f393-e0a9-e50e24dcca9e",
        ):
            self.assertIn(uuid, fw)
            self.assertIn(uuid, kt)

        self.assertIn('"ESP32-DHT11"', fw)
        self.assertIn('"ESP32-DHT11"', kt)

    def test_firmware_hardening_invariants(self) -> None:
        fw = (ROOT / "src" / "main.cpp").read_text(encoding="utf-8")
        self.assertIn("NimBLEDevice::setMTU(", fw)
        self.assertIn("SpikeFilter", fw)
        self.assertIn("isIntervalElapsed(", fw)
        self.assertIn("formatTelemetryJson(", fw)
        self.assertIn("getSubscribedCount()", fw)

    def test_android_gatt_queue_and_thread_safety(self) -> None:
        kt = (ANDROID_MAIN_DIR / "MainActivity.kt").read_text(encoding="utf-8")
        self.assertIn("GattOp.ReadCharacteristic", kt)
        self.assertIn("GattOperationQueue", kt)
        self.assertIn("override fun onCleared()", kt)
        self.assertIn("_state.update", kt)
        self.assertNotIn("_state.value = _state.value.copy", kt)
        self.assertIn("SecurityException", kt)
        self.assertIn("Build.VERSION_CODES.S", kt)

        manifest = (ROOT / "android-app" / "app" / "src" / "main" / "AndroidManifest.xml").read_text(
            encoding="utf-8"
        )
        self.assertIn("android.permission.BLUETOOTH_SCAN", manifest)
        self.assertIn("neverForLocation", manifest)
        self.assertIn("android.permission.BLUETOOTH_CONNECT", manifest)

        for kt_file in list(ANDROID_MAIN_DIR.glob("*.kt")) + list(ANDROID_TEST_DIR.glob("*.kt")):
            text = kt_file.read_text(encoding="utf-8")
            self.assertIsNone(
                re.search(r"[\u4e00-\u9fff]", text),
                f"Unexpected CJK character in {kt_file.name}",
            )


if __name__ == "__main__":
    unittest.main()
