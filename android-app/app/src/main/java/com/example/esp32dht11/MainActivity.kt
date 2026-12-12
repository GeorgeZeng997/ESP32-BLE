package com.example.esp32dht11

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.UUID

private val SERVICE_UUID: UUID = UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e")
private val TEMP_CHAR_UUID: UUID = UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e")
private val HUM_CHAR_UUID: UUID = UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e")
private val JSON_CHAR_UUID: UUID = UUID.fromString("6e400004-b5a3-f393-e0a9-e50e24dcca9e")
private val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
private const val TARGET_NAME = "ESP32-DHT11"
private const val PREFERRED_MTU = 247
private const val SCAN_TIMEOUT_MS = 10_000L
private const val GATT_OP_TIMEOUT_MS = 5_000L

class MainActivity : ComponentActivity() {

  private val viewModel: BleViewModel by viewModels()
  private var pendingBleAction: (() -> Unit)? = null

  private val permissionLauncher =
      registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { results ->
        val action = pendingBleAction
        pendingBleAction = null
        val granted = results.isNotEmpty() && results.values.all { it }
        if (granted) {
          action?.invoke() ?: viewModel.startScan()
        } else {
          viewModel.updateStatus("Bluetooth permission denied")
        }
      }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    viewModel.initBle(this)
    setContent {
      MaterialTheme {
        Surface(modifier = Modifier.fillMaxSize()) {
          val uiState by viewModel.state.collectAsState()
          DhtScreen(
              state = uiState,
              onScan = { ensurePermissionsThen { viewModel.startScan() } },
              onDisconnect = { viewModel.disconnect() },
              onConnect = { addr -> ensurePermissionsThen { viewModel.connectAddress(addr) } }
          )
        }
      }
    }
  }

  private fun requiredBlePermissions(): Array<String> {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
      arrayOf(
          Manifest.permission.BLUETOOTH_SCAN,
          Manifest.permission.BLUETOOTH_CONNECT
      )
    } else {
      arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
    }
  }

  private fun ensurePermissionsThen(action: () -> Unit) {
    val needed = requiredBlePermissions().filter { perm ->
      ContextCompat.checkSelfPermission(this, perm) != PackageManager.PERMISSION_GRANTED
    }
    if (needed.isEmpty()) {
      action()
    } else {
      pendingBleAction = action
      permissionLauncher.launch(needed.toTypedArray())
    }
  }
}

data class UiState(
    val status: String = "Idle",
    val temperature: String = "--",
    val humidity: String = "--",
    val dewPoint: String = "--",
    val heatIndex: String = "--",
    val connectedDevice: String? = null,
    val devices: List<DiscoveredDevice> = emptyList()
)

data class DiscoveredDevice(
    val address: String,
    val name: String?,
    val rssi: Int
)

private sealed class GattOp {
  data class RequestMtu(val gatt: BluetoothGatt, val mtu: Int) : GattOp()
  data class WriteDescriptor(
      val gatt: BluetoothGatt,
      val descriptor: BluetoothGattDescriptor,
      val value: ByteArray
  ) : GattOp()
  data class ReadCharacteristic(
      val gatt: BluetoothGatt,
      val characteristic: BluetoothGattCharacteristic
  ) : GattOp()
}

class BleViewModel : ViewModel() {
  private var appContext: Context? = null
  private var adapter: BluetoothAdapter? = null
  @Volatile private var gatt: BluetoothGatt? = null
  @Volatile private var activeGattGeneration: Long = 0L
  @Volatile private var scanning = false

  private var scanTimeoutJob: Job? = null
  private var connectJob: Job? = null
  private var gattTimeoutJob: Job? = null

  private val seenDevicesLock = Any()
  private val seenDevices = LinkedHashMap<String, DiscoveredDevice>()
  private val smoother = SlidingWindowSmoother(windowSize = 4)

  private val _state = MutableStateFlow(UiState())
  val state: StateFlow<UiState> = _state.asStateFlow()

  private val gattQueue = GattOperationQueue<GattOp>(
      onOpStarted = { generation, opId -> scheduleGattTimeout(generation, opId) },
      onOpCleared = { cancelGattTimeout() },
      dispatch = { op -> dispatchGattOp(op) }
  )

  fun initBle(context: Context) {
    val app = context.applicationContext
    appContext = app
    val manager = app.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    adapter = manager?.adapter
  }

  private fun hasScanPermission(): Boolean {
    val ctx = appContext ?: return false
    val perm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
      Manifest.permission.BLUETOOTH_SCAN
    } else {
      Manifest.permission.ACCESS_FINE_LOCATION
    }
    return ContextCompat.checkSelfPermission(ctx, perm) == PackageManager.PERMISSION_GRANTED
  }

  private fun hasConnectPermission(): Boolean {
    val ctx = appContext ?: return false
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
      return true
    }
    return ContextCompat.checkSelfPermission(ctx, Manifest.permission.BLUETOOTH_CONNECT) ==
        PackageManager.PERMISSION_GRANTED
  }

  @SuppressLint("MissingPermission")
  fun startScan() {
    if (!hasScanPermission()) {
      updateStatus("Bluetooth scan permission required")
      return
    }
    val btAdapter = adapter
    if (btAdapter == null) {
      updateStatus("Bluetooth unavailable")
      return
    }
    if (!btAdapter.isEnabled) {
      updateStatus("Please enable Bluetooth")
      return
    }
    val leScanner = btAdapter.bluetoothLeScanner ?: run {
      updateStatus("BLE scanner unavailable")
      return
    }

    stopScan()
    synchronized(seenDevicesLock) {
      seenDevices.clear()
    }
    _state.update { it.copy(status = "Scanning...", devices = emptyList()) }

    val filters = emptyList<ScanFilter>()
    val settings = ScanSettings.Builder()
        .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
        .build()

    val started = try {
      leScanner.startScan(filters, settings, scanCallback)
      true
    } catch (_: SecurityException) {
      updateStatus("Bluetooth scan permission denied")
      false
    } catch (_: IllegalStateException) {
      updateStatus("Bluetooth scanner unavailable")
      false
    }

    if (!started) {
      scanning = false
      return
    }

    scanning = true
    scanTimeoutJob = viewModelScope.launch {
      delay(SCAN_TIMEOUT_MS)
      if (scanning) {
        stopScan()
        if (_state.value.connectedDevice == null) {
          updateStatus("Device not found")
        }
      }
    }
  }

  @SuppressLint("MissingPermission")
  fun stopScan() {
    val wasScanning = scanning
    scanning = false
    scanTimeoutJob?.cancel()
    scanTimeoutJob = null
    if (!wasScanning) {
      return
    }
    if (hasScanPermission()) {
      runCatching { adapter?.bluetoothLeScanner?.stopScan(scanCallback) }
    }
  }

  @SuppressLint("MissingPermission")
  fun disconnect() {
    stopScan()
    connectJob?.cancel()
    connectJob = null
    activeGattGeneration = gattQueue.clearAndInvalidate()
    smoother.reset()

    val oldGatt = gatt
    gatt = null
    if (oldGatt != null) {
      runCatching { oldGatt.disconnect() }
      runCatching { oldGatt.close() }
    }

    _state.update {
      it.copy(
          status = "Disconnected",
          connectedDevice = null,
          temperature = "--",
          humidity = "--",
          dewPoint = "--",
          heatIndex = "--"
      )
    }
  }

  override fun onCleared() {
    disconnect()
    super.onCleared()
  }

  fun updateStatus(message: String) {
    _state.update { it.copy(status = message) }
  }

  private fun scheduleGattTimeout(generation: Long, opId: Long) {
    gattTimeoutJob?.cancel()
    gattTimeoutJob = viewModelScope.launch {
      delay(GATT_OP_TIMEOUT_MS)
      gattQueue.onOperationTimedOut(generation, opId)
    }
  }

  private fun cancelGattTimeout() {
    gattTimeoutJob?.cancel()
    gattTimeoutJob = null
  }

  private val scanCallback = object : ScanCallback() {
    @SuppressLint("MissingPermission")
    override fun onScanResult(callbackType: Int, result: ScanResult) {
      if (!scanning) {
        return
      }
      val device = result.device ?: return
      val deviceName = runCatching {
        if (hasConnectPermission()) device.name else null
      }.getOrNull() ?: result.scanRecord?.deviceName
      val advHasService =
          result.scanRecord?.serviceUuids?.any { it.uuid == SERVICE_UUID } == true
      val nameMatches = deviceName == TARGET_NAME
      val entry = DiscoveredDevice(device.address, deviceName, result.rssi)

      val snapshot = synchronized(seenDevicesLock) {
        seenDevices[device.address] = entry
        seenDevices.values.sortedByDescending { it.rssi }
      }
      _state.update { it.copy(devices = snapshot) }

      if (nameMatches || advHasService) {
        stopScan()
        updateStatus("Found ${device.address} (${deviceName ?: "unknown"})")
        connect(device)
      }
    }

    override fun onScanFailed(errorCode: Int) {
      scanning = false
      scanTimeoutJob?.cancel()
      scanTimeoutJob = null
      updateStatus("Scan failed: $errorCode")
    }
  }

  @SuppressLint("MissingPermission")
  private fun connect(device: BluetoothDevice) {
    if (!hasConnectPermission()) {
      updateStatus("Bluetooth connect permission required")
      return
    }
    updateStatus("Connecting to ${device.address}")
    connectJob?.cancel()
    connectJob = viewModelScope.launch(Dispatchers.Main) {
      val ctx = appContext
      if (ctx == null) {
        updateStatus("Context unavailable")
        return@launch
      }
      activeGattGeneration = gattQueue.clearAndInvalidate()
      smoother.reset()
      val previousGatt = gatt
      gatt = null
      if (previousGatt != null) {
        runCatching { previousGatt.disconnect() }
        runCatching { previousGatt.close() }
      }

      val newGatt = try {
        device.connectGatt(ctx, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
      } catch (_: SecurityException) {
        updateStatus("Bluetooth connect permission denied")
        null
      }
      if (newGatt == null) {
        updateStatus("Connection initiation failed")
        return@launch
      }
      gatt = newGatt
    }
  }

  fun connectAddress(address: String) {
    if (!hasConnectPermission()) {
      updateStatus("Bluetooth connect permission required")
      return
    }
    if (!BluetoothAdapter.checkBluetoothAddress(address)) {
      updateStatus("Invalid Bluetooth address")
      return
    }
    val dev = runCatching { adapter?.getRemoteDevice(address) }.getOrNull()
    if (dev != null) {
      stopScan()
      connect(dev)
    } else {
      updateStatus("Device $address unavailable")
    }
  }

  private val gattCallback = object : BluetoothGattCallback() {
    @SuppressLint("MissingPermission")
    override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
      if (this@BleViewModel.gatt !== gatt) {
        if (newState == BluetoothProfile.STATE_DISCONNECTED) {
          runCatching { gatt.close() }
        }
        return
      }

      if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
        _state.update {
          it.copy(
              status = "Discovering services...",
              connectedDevice = gatt.device.address
          )
        }
        val started = try {
          gatt.discoverServices()
        } catch (_: SecurityException) {
          false
        }
        if (!started) {
          updateStatus("Service discovery failed")
        }
      } else if (newState == BluetoothProfile.STATE_DISCONNECTED ||
          status != BluetoothGatt.GATT_SUCCESS) {
        activeGattGeneration = gattQueue.clearAndInvalidate()
        smoother.reset()
        runCatching { gatt.close() }
        this@BleViewModel.gatt = null
        val reason = if (status == BluetoothGatt.GATT_SUCCESS) {
          "Disconnected"
        } else {
          "Disconnected (GATT status $status)"
        }
        _state.update {
          it.copy(
              status = reason,
              connectedDevice = null,
              temperature = "--",
              humidity = "--",
              dewPoint = "--",
              heatIndex = "--"
          )
        }
      }
    }

    @SuppressLint("MissingPermission")
    override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
      if (this@BleViewModel.gatt !== gatt) {
        return
      }
      if (status != BluetoothGatt.GATT_SUCCESS) {
        updateStatus("Service discovery failed ($status)")
        return
      }
      val service: BluetoothGattService? = gatt.getService(SERVICE_UUID)
      val tempChar = service?.getCharacteristic(TEMP_CHAR_UUID)
      val humChar = service?.getCharacteristic(HUM_CHAR_UUID)
      val jsonChar = service?.getCharacteristic(JSON_CHAR_UUID)
      if (tempChar == null || humChar == null) {
        updateStatus("Characteristics not found")
        return
      }

      // Serialize MTU negotiation, CCCD descriptor writes, and initial reads strictly one-by-one.
      gattQueue.enqueue(GattOp.RequestMtu(gatt, PREFERRED_MTU))
      enqueueNotification(gatt, tempChar)
      enqueueNotification(gatt, humChar)
      if (jsonChar != null) {
        enqueueNotification(gatt, jsonChar)
      }
      gattQueue.enqueue(GattOp.ReadCharacteristic(gatt, tempChar))
      gattQueue.enqueue(GattOp.ReadCharacteristic(gatt, humChar))
      if (jsonChar != null) {
        gattQueue.enqueue(GattOp.ReadCharacteristic(gatt, jsonChar))
      }
      updateStatus("Connected")
    }

    override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
      if (this@BleViewModel.gatt !== gatt) {
        return
      }
      gattQueue.onOperationCompleted(activeGattGeneration)
    }

    override fun onCharacteristicChanged(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        value: ByteArray
    ) {
      if (this@BleViewModel.gatt !== gatt) {
        return
      }
      handleCharacteristicBytes(characteristic.uuid, value)
    }

    @Deprecated("Deprecated in Android 13 (API 33)")
    @Suppress("DEPRECATION")
    override fun onCharacteristicChanged(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic
    ) {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        return
      }
      if (this@BleViewModel.gatt !== gatt) {
        return
      }
      val copy = characteristic.value?.copyOf() ?: return
      handleCharacteristicBytes(characteristic.uuid, copy)
    }

    override fun onCharacteristicRead(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        value: ByteArray,
        status: Int
    ) {
      if (this@BleViewModel.gatt !== gatt) {
        return
      }
      if (status == BluetoothGatt.GATT_SUCCESS) {
        handleCharacteristicBytes(characteristic.uuid, value)
      }
      gattQueue.onOperationCompleted(activeGattGeneration)
    }

    @Deprecated("Deprecated in Android 13 (API 33)")
    @Suppress("DEPRECATION")
    override fun onCharacteristicRead(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        status: Int
    ) {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        return
      }
      if (this@BleViewModel.gatt !== gatt) {
        return
      }
      if (status == BluetoothGatt.GATT_SUCCESS) {
        val copy = characteristic.value?.copyOf()
        if (copy != null) {
          handleCharacteristicBytes(characteristic.uuid, copy)
        }
      }
      gattQueue.onOperationCompleted(activeGattGeneration)
    }

    override fun onDescriptorWrite(
        gatt: BluetoothGatt,
        descriptor: BluetoothGattDescriptor,
        status: Int
    ) {
      if (this@BleViewModel.gatt !== gatt) {
        return
      }
      gattQueue.onOperationCompleted(activeGattGeneration)
    }
  }

  private fun handleCharacteristicBytes(uuid: UUID, bytes: ByteArray) {
    when (uuid) {
      TEMP_CHAR_UUID -> {
        val raw = GattPayloadParser.parseTemperatureBytes(bytes) ?: return
        val smoothTemp = smoother.addTemperature(raw) ?: return
        val smoothHum = smoother.averageHumidity()
        val tempText = TelemetryMath.formatValueText(smoothTemp)
        val dpText = TelemetryMath.formatDewPointText(smoothTemp, smoothHum)
        _state.update { it.copy(temperature = tempText, dewPoint = dpText) }
      }
      HUM_CHAR_UUID -> {
        val raw = GattPayloadParser.parseHumidityBytes(bytes) ?: return
        val smoothHum = smoother.addHumidity(raw) ?: return
        val smoothTemp = smoother.averageTemperature()
        val humText = TelemetryMath.formatValueText(smoothHum)
        val dpText = TelemetryMath.formatDewPointText(smoothTemp, smoothHum)
        _state.update { it.copy(humidity = humText, dewPoint = dpText) }
      }
      JSON_CHAR_UUID -> {
        val parsed = GattPayloadParser.parseJsonTelemetryBytes(bytes) ?: return
        val hiText = TelemetryMath.formatValueText(parsed.heatIndexC)
        _state.update { cur ->
          val nextTemp = if (cur.temperature == "--") {
            TelemetryMath.formatValueText(parsed.tempC)
          } else {
            cur.temperature
          }
          val nextHum = if (cur.humidity == "--") {
            TelemetryMath.formatValueText(parsed.humPct)
          } else {
            cur.humidity
          }
          val nextDp = if (cur.dewPoint == "--") {
            TelemetryMath.formatDewPointText(parsed.tempC, parsed.humPct)
          } else {
            cur.dewPoint
          }
          cur.copy(
              temperature = nextTemp,
              humidity = nextHum,
              dewPoint = nextDp,
              heatIndex = hiText
          )
        }
      }
    }
  }

  @SuppressLint("MissingPermission")
  private fun enqueueNotification(
      gatt: BluetoothGatt,
      characteristic: BluetoothGattCharacteristic
  ) {
    val enabled = try {
      gatt.setCharacteristicNotification(characteristic, true)
    } catch (_: SecurityException) {
      false
    }
    if (!enabled) {
      updateStatus("Failed to enable notification for ${characteristic.uuid}")
      return
    }
    val cccd: BluetoothGattDescriptor? = characteristic.getDescriptor(CCCD_UUID)
    if (cccd == null) {
      updateStatus("CCCD missing for ${characteristic.uuid}")
      return
    }
    gattQueue.enqueue(
        GattOp.WriteDescriptor(
            gatt = gatt,
            descriptor = cccd,
            value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        )
    )
  }

  @SuppressLint("MissingPermission")
  private fun dispatchGattOp(op: GattOp): Boolean {
    if (!hasConnectPermission()) {
      return false
    }
    return try {
      when (op) {
        is GattOp.RequestMtu -> {
          if (this.gatt !== op.gatt) return false
          op.gatt.requestMtu(op.mtu)
        }
        is GattOp.WriteDescriptor -> {
          if (this.gatt !== op.gatt) return false
          if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            op.gatt.writeDescriptor(op.descriptor, op.value) == BluetoothStatusCodes.SUCCESS
          } else {
            @Suppress("DEPRECATION")
            op.descriptor.value = op.value
            @Suppress("DEPRECATION")
            op.gatt.writeDescriptor(op.descriptor)
          }
        }
        is GattOp.ReadCharacteristic -> {
          if (this.gatt !== op.gatt) return false
          op.gatt.readCharacteristic(op.characteristic)
        }
      }
    } catch (_: SecurityException) {
      updateStatus("Bluetooth permission revoked")
      false
    }
  }
}

@Composable
private fun DhtScreen(
    state: UiState,
    onScan: () -> Unit,
    onDisconnect: () -> Unit,
    onConnect: (String) -> Unit
) {
  Column(
      modifier = Modifier
          .fillMaxSize()
          .padding(24.dp),
      horizontalAlignment = Alignment.CenterHorizontally,
      verticalArrangement = Arrangement.spacedBy(14.dp)
  ) {
    Text(text = "Status: ${state.status}")
    Text(text = "Connected Device: ${state.connectedDevice ?: "-"}")
    Text(text = "Temperature (C): ${state.temperature}")
    Text(text = "Humidity (%): ${state.humidity}")
    Text(text = "Dew Point (C): ${state.dewPoint}")
    Text(text = "Heat Index (C): ${state.heatIndex}")
    Text(text = "Version: ${BuildConfig.VERSION_NAME}")
    Button(onClick = onScan) {
      Text("Scan & Connect")
    }
    Button(onClick = onDisconnect, enabled = state.connectedDevice != null) {
      Text("Disconnect")
    }
    Text(text = "Discovered Devices (${state.devices.size}):")
    LazyColumn(
        modifier = Modifier
            .weight(1f)
            .fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
      items(state.devices, key = { it.address }) { d ->
        val label = "${d.name ?: "Unknown Device"} (${d.address}) RSSI: ${d.rssi}"
        Button(onClick = { onConnect(d.address) }) {
          Text(label)
        }
      }
    }
  }
}
