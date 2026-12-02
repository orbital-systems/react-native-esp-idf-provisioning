package com.espidfprovisioning

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanResult
import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import com.espressif.provisioning.DeviceConnectionEvent
import com.espressif.provisioning.ESPConstants
import com.espressif.provisioning.ESPDevice
import com.espressif.provisioning.ESPProvisionManager
import com.espressif.provisioning.WiFiAccessPoint
import com.espressif.provisioning.listeners.BleScanListener
import com.espressif.provisioning.listeners.ProvisionListener
import com.espressif.provisioning.listeners.ResponseListener
import com.espressif.provisioning.listeners.WiFiScanListener
import com.facebook.react.bridge.Arguments
import com.facebook.react.bridge.Promise
import com.facebook.react.bridge.ReactApplicationContext
import com.facebook.react.bridge.ReactMethod
import com.facebook.react.modules.core.DeviceEventManagerModule
import org.greenrobot.eventbus.EventBus
import org.greenrobot.eventbus.Subscribe
import org.greenrobot.eventbus.ThreadMode
import org.json.JSONException
import org.json.JSONObject
import java.lang.Exception
import java.util.ArrayList
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean


inline fun<T> T?.guard(nullClause: () -> Nothing): T {
  return this ?: nullClause()
}

private class GuardedPromise(private val promise: Promise?, private val onSettled: (() -> Unit)? = null) {
  private val settled = AtomicBoolean(false)

  fun resolve(value: Any?) {
    if (settle()) {
      promise?.resolve(value)
    }
  }

  fun reject(throwable: Throwable) {
    if (settle()) {
      promise?.reject(throwable)
    }
  }

  fun reject(code: String, message: String) {
    if (settle()) {
      promise?.reject(code, message)
    }
  }

  private fun settle(): Boolean {
    if (!settled.compareAndSet(false, true)) {
      return false
    }

    onSettled?.invoke()
    return true
  }
}

@OptIn(kotlin.ExperimentalStdlibApi::class)
class EspIdfProvisioningModule internal constructor(context: ReactApplicationContext?) : EspIdfProvisioningSpec(context) {
  override fun getName(): String {
    return NAME
  }

  companion object {
      const val NAME = "EspIdfProvisioning"
      private const val EVENT_DEVICE_DISCONNECTED_JS = "EspIdfProvisioning.deviceDisconnected"
      private const val E_DEVICE_DISCONNECTED = "E_DEVICE_DISCONNECTED"
      private const val E_BLUETOOTH_DISABLED = "E_BLUETOOTH_DISABLED"
  }

  private val espProvisionManager = ESPProvisionManager.getInstance(context)
  private val espDevices = ConcurrentHashMap<String, ESPDevice>()
  private val bluetoothManager = context?.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
  private val bluetoothAdapter = bluetoothManager.adapter

  private val mainHandler = Handler(Looper.getMainLooper())
  private val connectLock = Any()
  private var connectPromise: GuardedPromise? = null
  private var activeDevice: ESPDevice? = null
  private var activeDeviceName: String? = null
  private var connectTimeoutRunnable: Runnable? = null

  // Only one device is connected at a time, keyed by the deviceName passed to connect().
  // DeviceConnectionEvent carries no source device, so this is what makes a disconnect
  // attributable.
  private var connectedDeviceName: String? = null
  private var connectedDevice: ESPDevice? = null

  // Promises waiting on a device response, rejected when that device disconnects
  private val pendingPromises = HashMap<GuardedPromise, ESPDevice>()

  private data class PendingConnect(val promise: GuardedPromise, val device: ESPDevice?, val deviceName: String?)

  private data class Session(val deviceName: String, val device: ESPDevice)

  private fun takePendingConnect(): PendingConnect? {
    return synchronized(connectLock) {
      val promise = connectPromise ?: return@synchronized null
      val device = activeDevice
      val deviceName = activeDeviceName

      connectTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
      connectTimeoutRunnable = null
      connectPromise = null
      activeDevice = null
      activeDeviceName = null

      PendingConnect(promise, device, deviceName)
    }
  }

  private fun takeSession(): Session? {
    return synchronized(connectLock) {
      val deviceName = connectedDeviceName ?: return@synchronized null
      val device = connectedDevice ?: return@synchronized null

      connectedDeviceName = null
      connectedDevice = null

      Session(deviceName, device)
    }
  }

  // Call before isConnected(), so a disconnect in between still rejects the promise
  private fun trackPromise(espDevice: ESPDevice, promise: Promise?): GuardedPromise {
    lateinit var safePromise: GuardedPromise
    safePromise = GuardedPromise(promise) {
      synchronized(pendingPromises) { pendingPromises.remove(safePromise) }
    }
    synchronized(pendingPromises) { pendingPromises[safePromise] = espDevice }
    return safePromise
  }

  private fun rejectPendingPromises(espDevice: ESPDevice) {
    val promises = synchronized(pendingPromises) {
      pendingPromises.filterValues { it === espDevice }.keys.toList()
    }
    promises.forEach { it.reject(E_DEVICE_DISCONNECTED, "Device disconnected.") }
  }

  @SuppressLint("MissingPermission")
  private fun isGattConnected(espDevice: ESPDevice): Boolean {
    if (espDevice.transportType != ESPConstants.TransportType.TRANSPORT_BLE) {
      return true
    }

    val bluetoothDevice = espDevice.bluetoothDevice ?: return false
    return bluetoothManager.getConnectionState(bluetoothDevice, BluetoothProfile.GATT) == BluetoothProfile.STATE_CONNECTED
  }

  /**
   * Whether deviceName is the connected device. If its connection dropped without the SDK
   * reporting it, the session is ended here instead.
   */
  private fun isConnected(deviceName: String, espDevice: ESPDevice): Boolean {
    val isSession = synchronized(connectLock) {
      connectedDeviceName == deviceName && connectedDevice === espDevice
    }
    if (!isSession) {
      return false
    }

    if (!isGattConnected(espDevice)) {
      onConnectionLost()
      return false
    }

    return true
  }

  /**
   * Ends the session and replaces its ESPDevice. Neither the dropped GATT connection nor the
   * transport's semaphore is released after a disconnect, so a reused ESPDevice would block
   * the next request.
   */
  private fun endSession(session: Session) {
    rejectPendingPromises(session.device)
    session.device.disconnectDevice()

    // Copies every field ESPDevice can set; versionInfo and capabilities are refetched on connect
    val freshDevice = ESPDevice(reactApplicationContext, session.device.transportType, session.device.securityType)
    freshDevice.bluetoothDevice = session.device.bluetoothDevice
    freshDevice.wifiDevice = session.device.wifiDevice
    freshDevice.deviceName = session.device.deviceName
    freshDevice.primaryServiceUuid = session.device.primaryServiceUuid
    freshDevice.proofOfPossession = session.device.proofOfPossession
    freshDevice.userName = session.device.userName
    espDevices.replace(session.deviceName, session.device, freshDevice)
  }

  // Replacing the connected ESPDevice would orphan its session, so end it first
  private fun clearDevices() {
    takeSession()?.let { endSession(it) }
    espDevices.clear()
  }

  private fun onConnectionLost() {
    val session = synchronized(connectLock) {
      // The event has no source device: while our device is still connected it came from
      // an earlier session
      if (connectPromise != null || connectedDevice?.let { isGattConnected(it) } != false) {
        return
      }

      takeSession()
    } ?: return

    endSession(session)

    val eventPayload = Arguments.createMap()
    eventPayload.putString("deviceName", session.deviceName)
    reactApplicationContext
      .getJSModule(DeviceEventManagerModule.RCTDeviceEventEmitter::class.java)
      .emit(EVENT_DEVICE_DISCONNECTED_JS, eventPayload)
  }

  private val connectionEventListener = object {
    @Subscribe(threadMode = ThreadMode.MAIN)
    fun onEvent(event: DeviceConnectionEvent) {
      when (event.eventType) {
        ESPConstants.EVENT_DEVICE_CONNECTED -> {
          takePendingConnect()?.let { pendingConnect ->
            val espDevice = pendingConnect.device
            if (espDevice != null && hasSecurityMismatch(espDevice)) {
              pendingConnect.promise.reject(Error("Security mismatch. The configured security type does not match the device."))
            } else {
              synchronized(connectLock) {
                connectedDeviceName = pendingConnect.deviceName
                connectedDevice = espDevice
              }
              val result = Arguments.createMap()
              result.putString("status", "connected")
              pendingConnect.promise.resolve(result)
            }
          }
        }
        ESPConstants.EVENT_DEVICE_CONNECTION_FAILED -> {
          val pendingConnect = takePendingConnect()
          if (pendingConnect != null) {
            pendingConnect.promise.reject(Error("Device connection failed."))
          } else {
            // A dropped connection is reported as a failure for some GATT statuses (e.g. 133)
            onConnectionLost()
          }
        }
        ESPConstants.EVENT_DEVICE_DISCONNECTED -> {
          // Do not settle a pending connect from this event; the failure event and timeout
          // are the only reliable settlement sources for it.
          onConnectionLost()
        }
        else -> {
          // Ignore intermediate events
        }
      }
    }
  }

  init {
    EventBus.getDefault().register(connectionEventListener)
  }

  override fun invalidate() {
    takePendingConnect()?.promise?.reject(Error("Native module was invalidated."))
    takeSession()?.let { endSession(it) }

    if (EventBus.getDefault().isRegistered(connectionEventListener)) {
      EventBus.getDefault().unregister(connectionEventListener)
    }

    super.invalidate()
  }

  // Needs no runtime permission. Never "unauthorized": that state only exists on iOS.
  private fun bluetoothState(): String {
    // Null on devices without Bluetooth
    val adapter: BluetoothAdapter = bluetoothAdapter ?: return "unsupported"
    return when (adapter.state) {
      BluetoothAdapter.STATE_ON -> "poweredOn"
      BluetoothAdapter.STATE_OFF -> "poweredOff"
      BluetoothAdapter.STATE_TURNING_ON, BluetoothAdapter.STATE_TURNING_OFF -> "resetting"
      else -> "unknown"
    }
  }

  @ReactMethod
  override fun getBluetoothState(promise: Promise?) {
    promise?.resolve(bluetoothState())
  }

  private fun hasBluetoothPermissions(): Boolean {
    if (Build.VERSION.SDK_INT <= 30) {
      return ContextCompat.checkSelfPermission(reactApplicationContext, Manifest.permission.BLUETOOTH) == PackageManager.PERMISSION_GRANTED &&
             ContextCompat.checkSelfPermission(reactApplicationContext, Manifest.permission.BLUETOOTH_ADMIN) == PackageManager.PERMISSION_GRANTED
    }

    return ContextCompat.checkSelfPermission(reactApplicationContext, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED &&
           ContextCompat.checkSelfPermission(reactApplicationContext, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
  }

  private fun hasWifiPermission(): Boolean {
    return ContextCompat.checkSelfPermission(reactApplicationContext, Manifest.permission.CHANGE_WIFI_STATE) == PackageManager.PERMISSION_GRANTED &&
           ContextCompat.checkSelfPermission(reactApplicationContext, Manifest.permission.ACCESS_WIFI_STATE) == PackageManager.PERMISSION_GRANTED &&
           ContextCompat.checkSelfPermission(reactApplicationContext, Manifest.permission.ACCESS_NETWORK_STATE) == PackageManager.PERMISSION_GRANTED
  }

  private fun hasFineLocationPermission(): Boolean {
    return ContextCompat.checkSelfPermission(reactApplicationContext, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
  }

  /**
   * From API 31 an app can declare BLUETOOTH_SCAN with usesPermissionFlags="neverForLocation",
   * which decouples BLE scanning from location. Apps that do so must not be asked for
   * ACCESS_FINE_LOCATION - there is no prompt for the user to grant. Apps that do not declare
   * it still need location for scan results to be delivered, so the check is kept for them.
   */
  private fun requiresFineLocationForBleScan(): Boolean {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
      return !declaresNeverForLocation()
    }

    return true
  }

  @RequiresApi(Build.VERSION_CODES.S)
  private fun declaresNeverForLocation(): Boolean {
    return try {
      val packageInfo = reactApplicationContext.packageManager.getPackageInfo(
        reactApplicationContext.packageName,
        PackageManager.GET_PERMISSIONS
      )
      val index = packageInfo.requestedPermissions?.indexOf(Manifest.permission.BLUETOOTH_SCAN) ?: -1

      index >= 0 &&
        ((packageInfo.requestedPermissionsFlags?.getOrNull(index) ?: 0) and
          PackageInfo.REQUESTED_PERMISSION_NEVER_FOR_LOCATION) != 0
    } catch (e: PackageManager.NameNotFoundException) {
      false
    }
  }

  private fun isSecureSecurityType(securityType: ESPConstants.SecurityType): Boolean {
    return securityType != ESPConstants.SecurityType.SECURITY_0
  }

  private fun getReportedSecurityType(espDevice: ESPDevice): ESPConstants.SecurityType? {
    val versionInfo = espDevice.versionInfo ?: return null

    return try {
      val provInfo = JSONObject(versionInfo).getJSONObject("prov")

      if (provInfo.has("sec_ver")) {
        when (provInfo.optInt("sec_ver")) {
          0 -> ESPConstants.SecurityType.SECURITY_0
          1 -> ESPConstants.SecurityType.SECURITY_1
          2 -> ESPConstants.SecurityType.SECURITY_2
          else -> ESPConstants.SecurityType.SECURITY_2
        }
      } else if (espDevice.securityType == ESPConstants.SecurityType.SECURITY_2) {
        ESPConstants.SecurityType.SECURITY_1
      } else {
        espDevice.securityType
      }
    } catch (e: JSONException) {
      null
    }
  }

  private fun hasSecurityMismatch(espDevice: ESPDevice): Boolean {
    val reportedSecurityType = getReportedSecurityType(espDevice) ?: return false

    return isSecureSecurityType(espDevice.securityType) !=
      isSecureSecurityType(reportedSecurityType)
  }

  @SuppressLint("MissingPermission")
  @ReactMethod
  override fun searchESPDevices(devicePrefix: String, transport: String, security: Double, promise: Promise?) {
    val safePromise = GuardedPromise(promise)
    val transportEnum = when (transport) {
      "softap" -> ESPConstants.TransportType.TRANSPORT_SOFTAP
      "ble" -> ESPConstants.TransportType.TRANSPORT_BLE
      else -> ESPConstants.TransportType.TRANSPORT_BLE
    }
    val securityEnum = when (security.toInt()) {
      0 -> ESPConstants.SecurityType.SECURITY_0
      1 -> ESPConstants.SecurityType.SECURITY_1
      2 -> ESPConstants.SecurityType.SECURITY_2
      else -> ESPConstants.SecurityType.SECURITY_2
    }

    clearDevices()
    if (transportEnum == ESPConstants.TransportType.TRANSPORT_BLE) {
      // Permission checks
      if (!hasBluetoothPermissions() || (requiresFineLocationForBleScan() && !hasFineLocationPermission())) {
        safePromise.reject(Error("Missing one of the following permissions: BLUETOOTH, BLUETOOTH_ADMIN, BLUETOOTH_CONNECT, BLUETOOTH_SCAN, ACCESS_FINE_LOCATION"))
        return
      }

      // A scan with Bluetooth off finds nothing, which would otherwise look like no device nearby
      if (bluetoothAdapter == null) {
        safePromise.reject(Error("This device does not support Bluetooth."))
        return
      }
      if (bluetoothState() == "poweredOff" || bluetoothAdapter.state == BluetoothAdapter.STATE_TURNING_OFF) {
        safePromise.reject(E_BLUETOOTH_DISABLED, "Bluetooth is turned off.")
        return
      }

      espProvisionManager.searchBleEspDevices(devicePrefix, object : BleScanListener {
        override fun scanStartFailed() {
          safePromise.reject(Error("Scan could not be started."))
        }

        override fun onPeripheralFound(device: BluetoothDevice?, scanResult: ScanResult?) {
          // Can this happen?
          if (device == null) {
            return
          }

          val deviceName = scanResult?.scanRecord?.deviceName

          // No device name
          if (deviceName.isNullOrEmpty()) {
            return
          }

          val serviceUuid = scanResult.scanRecord?.serviceUuids?.getOrNull(0)?.toString()
          if (serviceUuid != null && !espDevices.containsKey(deviceName)) {
            val espDevice = ESPDevice(reactApplicationContext, transportEnum, securityEnum)
            espDevice.bluetoothDevice = device
            espDevice.deviceName = deviceName
            espDevice.primaryServiceUuid = serviceUuid
            espDevices[deviceName] = espDevice
          }
        }

        override fun scanCompleted() {
          if (espDevices.size == 0) {
            safePromise.reject(Error("No bluetooth device found with given prefix"))
            return
          }

          val resultArray = Arguments.createArray()

          espDevices.values.forEach { espDevice ->
            val resultMap = Arguments.createMap()
            resultMap.putString("name", espDevice.deviceName)
            resultMap.putString("transport", transport)
            resultMap.putInt("security", security.toInt())

            resultArray.pushMap(resultMap)
          }

          safePromise.resolve(resultArray)
        }

        override fun onFailure(e: Exception?) {
          safePromise.reject(e ?: Exception("Unknown error"))
        }
      })
    } else {
      if (!hasWifiPermission() || !hasFineLocationPermission()) {
        safePromise.reject(Error("Missing one of the following permissions: CHANGE_WIFI_STATE, ACCESS_WIFI_STATE, ACCESS_NETWORK_STATE, ACCESS_FINE_LOCATION"))
        return
      }

      espProvisionManager.searchWiFiEspDevices(devicePrefix, object : WiFiScanListener {
        override fun onWifiListReceived(wifiList: ArrayList<WiFiAccessPoint>?) {
          if (wifiList?.size == 0) {
            safePromise.reject(Error("No wifi device found with given prefix"))
            return
          }

          val resultArray = Arguments.createArray()

          wifiList?.forEach { wiFiAccessPoint ->
            val espDevice = ESPDevice(reactApplicationContext, transportEnum, securityEnum)
            espDevice.wifiDevice = wiFiAccessPoint
            espDevice.deviceName = wiFiAccessPoint.wifiName
            espDevices[wiFiAccessPoint.wifiName] = espDevice

            val resultMap = Arguments.createMap()

            resultMap.putString("name", wiFiAccessPoint.wifiName)
            resultMap.putString("transport", transport)
            resultMap.putInt("security", wiFiAccessPoint.security)

            resultArray.pushMap(resultMap)
          }

          safePromise.resolve(resultArray)
        }

        override fun onWiFiScanFailed(e: Exception?) {
          safePromise.reject(e ?: Exception("Unknown error"))
        }
      })
    }
  }

  @SuppressLint("MissingPermission")
  @ReactMethod
  override fun stopESPDevicesSearch() {
    // Permission checks
    if (!hasBluetoothPermissions() || (requiresFineLocationForBleScan() && !hasFineLocationPermission())) {
      // If we don't have permissions we are probably not scanning either, so just return
      return
    }

    espProvisionManager.stopBleScan()
  }

  @SuppressLint("MissingPermission")
  @ReactMethod
  override fun createESPDevice(
    deviceName: String,
    transport: String,
    security: Double,
    proofOfPossession: String?,
    softAPPassword: String?,
    username: String?,
    promise: Promise?
  ) {
    val safePromise = GuardedPromise(promise)
    val transportEnum = when (transport) {
      "softap" -> ESPConstants.TransportType.TRANSPORT_SOFTAP
      "ble" -> ESPConstants.TransportType.TRANSPORT_BLE
      else -> ESPConstants.TransportType.TRANSPORT_BLE
    }
    val securityEnum = when (security.toInt()) {
      0 -> ESPConstants.SecurityType.SECURITY_0
      1 -> ESPConstants.SecurityType.SECURITY_1
      2 -> ESPConstants.SecurityType.SECURITY_2
      else -> ESPConstants.SecurityType.SECURITY_2
    }
    val normalizedProofOfPossession =
      if (securityEnum == ESPConstants.SecurityType.SECURITY_0) {
        proofOfPossession ?: ""
      } else {
        proofOfPossession
      }

    // If no ESP device found in list (no scan has been performed), create a new one
    var espDevice = espDevices[deviceName];
    if (espDevice == null) {
      espDevice = espProvisionManager.createESPDevice(transportEnum, securityEnum)
      espDevices[deviceName] = espDevice
    } else {
      // This looks weird on first glance, but it catches the edge case when
      // a user unpairs the device from Android bluetooth menu and then tries to reconnect
      // to it.
      //
      // I found out it connects just fine but fails to write characteristics and is
      // disconnected immediately after trying to write characteristic (by the device).
      //
      // Pre-emptively disconnecting the device upon creation if it's in bond state NONE seems
      // to fix this issue. Don't ask me why ;)
      if (espDevice.bluetoothDevice?.bondState == BluetoothDevice.BOND_NONE) {
        espDevice.disconnectDevice()
      }
    }

    if (transportEnum == ESPConstants.TransportType.TRANSPORT_BLE) {
      if (!hasBluetoothPermissions()) {
        safePromise.reject(Error("Missing one of the following permissions: BLUETOOTH, BLUETOOTH_ADMIN, BLUETOOTH_CONNECT, BLUETOOTH_SCAN"))
        return
      }

      // If the bluetooth device does not exist, try using the bonded one (if it exists)
      if (espDevice?.bluetoothDevice == null) {
        espDevice?.bluetoothDevice = bluetoothAdapter?.bondedDevices?.find { bondedDevice ->
          bondedDevice.name == deviceName
        }
      }

      // If the bluetooth device exists and we have a primary service uuid, we will be able to connect to it
      if (espDevice?.bluetoothDevice != null && espDevice.primaryServiceUuid != null) {
        espDevice.proofOfPossession = normalizedProofOfPossession
        if (username != null) {
          espDevice.userName = username
        }

        val result = Arguments.createMap()
        result.putString("name", espDevice.deviceName)
        result.putString("transport", transport)
        result.putInt("security", security.toInt())

        safePromise.resolve(result)
        return
      }
    } else {
      // Ensure WiFi access point info is present and password is non-null for SoftAP.
      if (espDevice?.wifiDevice == null) {
        val wifiDevice = WiFiAccessPoint()
        wifiDevice.wifiName = deviceName
        // For open AP we pass empty string, avoid null which crashes setWpa2Passphrase in SDK
        wifiDevice.password = softAPPassword ?: ""
        espDevice?.wifiDevice = wifiDevice
      } else {
        // If WiFi device originates from scan, password may be null. Force non-null.
        if (espDevice?.wifiDevice?.password == null) {
          espDevice?.wifiDevice?.password = softAPPassword ?: ""
        } else {
          // Always overwrite with provided password to ensure correctness
          espDevice?.wifiDevice?.password = softAPPassword ?: ""
        }
      }

      // Apply PoP and optional username for SoftAP as well
      espDevice?.proofOfPossession = normalizedProofOfPossession
      if (username != null) {
        espDevice?.userName = username
      }

      val result = Arguments.createMap()
      result.putString("name", espDevice?.deviceName)
      result.putString("transport", transport)
      result.putInt("security", security.toInt())

      safePromise.resolve(result)
      return
    }

    if (requiresFineLocationForBleScan() && !hasFineLocationPermission()) {
      safePromise.reject(Error("Missing one of the following permissions: ACCESS_FINE_LOCATION"))
      return
    }

    clearDevices()
    espProvisionManager.searchBleEspDevices(deviceName, object : BleScanListener {
      override fun scanStartFailed() {
        safePromise.reject(Error("Scan could not be started."))
      }

      override fun onPeripheralFound(device: BluetoothDevice?, scanResult: ScanResult?) {
        if (device == null) {
          return
        }

        val scannedDeviceName = scanResult?.scanRecord?.deviceName
        if (scannedDeviceName.isNullOrEmpty()) {
          return
        }

        val serviceUuid = scanResult.scanRecord?.serviceUuids?.getOrNull(0)?.toString()
        if (serviceUuid != null && !espDevices.containsKey(scannedDeviceName)) {
          val scannedEspDevice = ESPDevice(reactApplicationContext, transportEnum, securityEnum)
          scannedEspDevice.bluetoothDevice = device
          scannedEspDevice.deviceName = scannedDeviceName
          scannedEspDevice.primaryServiceUuid = serviceUuid
          espDevices[scannedDeviceName] = scannedEspDevice
        }
      }

      override fun scanCompleted() {
        val scannedEspDevice = espDevices[deviceName].guard {
          safePromise.reject(Error("Device not found."))
          return
        }

        scannedEspDevice.proofOfPossession = normalizedProofOfPossession
        if (username != null) {
          scannedEspDevice.userName = username
        }

        val result = Arguments.createMap()
        result.putString("name", scannedEspDevice.deviceName)
        result.putString("transport", transport)
        result.putInt("security", security.toInt())

        safePromise.resolve(result)
      }

      override fun onFailure(e: Exception?) {
        safePromise.reject(e ?: Exception("Unknown error"))
      }
    })
  }

  @SuppressLint("MissingPermission")
  @ReactMethod
  override fun connect(deviceName: String, promise: Promise?) {
    val safePromise = GuardedPromise(promise)
    val espDevice = espDevices[deviceName].guard {
      safePromise.reject(Error("No ESP device found. Call createESPDevice first."))
      return
    }

    if (espDevice.transportType == ESPConstants.TransportType.TRANSPORT_SOFTAP) {
      // Permission checks
      if (!hasWifiPermission() || !hasFineLocationPermission()) {
        safePromise.reject(Error("Missing one of the following permissions: CHANGE_WIFI_STATE, ACCESS_WIFI_STATE, ACCESS_NETWORK_STATE, ACCESS_FINE_LOCATION"))
        return
      }
    }

    // Only one device is connected at a time: end the previous session first
    val previousSession = synchronized(connectLock) {
      if (connectPromise != null) {
        safePromise.reject(Error("Another device connection is already in progress."))
        return
      }
      if (connectedDevice !== espDevice) takeSession() else null
    }
    previousSession?.let { endSession(it) }

    // If device is already connected, exit early. Checks the session rather than the GATT link,
    // which outlives the ESPDevice that endSession replaced.
    if (isConnected(deviceName, espDevice)) {
      val result = Arguments.createMap()
      result.putString("status", "connected")
      safePromise.resolve(result)
      return
    }

    synchronized(connectLock) {
      if (connectPromise != null) {
        safePromise.reject(Error("Another device connection is already in progress."))
        return
      }

      val timeoutRunnable = Runnable {
        takePendingConnect()?.promise?.reject(Error("Device connection timed out."))
      }

      connectPromise = safePromise
      activeDevice = espDevice
      activeDeviceName = deviceName
      connectTimeoutRunnable = timeoutRunnable
      mainHandler.postDelayed(timeoutRunnable, 30000)
    }

    try {
      espDevice.connectToDevice()
    } catch (e: Exception) {
      takePendingConnect()?.promise?.reject(e)
    }
  }

  @ReactMethod
  override fun sendData(deviceName: String, path: String, data: String, promise: Promise?) {
    val espDevice = espDevices[deviceName].guard {
      promise?.reject(Error("No ESP device found. Call createESPDevice first."))
      return
    }

    val decodedData = try {
      Base64.getDecoder().decode(data)
    } catch (e: Exception) {
      promise?.reject(e)
      return
    }

    val safePromise = trackPromise(espDevice, promise)
    if (!isConnected(deviceName, espDevice)) {
      safePromise.reject(E_DEVICE_DISCONNECTED, "Device is not connected.")
      return
    }

    espDevice.sendDataToCustomEndPoint(path, decodedData, object : ResponseListener {
      override fun onSuccess(returnData: ByteArray?) {
        val encodedData = Base64.getEncoder().encode(returnData).toString(Charsets.UTF_8)
        safePromise.resolve(encodedData)
      }

      override fun onFailure(e: Exception?) {
        safePromise.reject(e ?: Exception("Unknown error"))
      }
    })
  }

  @ReactMethod
  override fun scanWifiList(deviceName: String, promise: Promise?) {
    val espDevice = espDevices[deviceName].guard {
      promise?.reject(Error("No ESP device found. Call createESPDevice first."))
      return
    }

    val safePromise = trackPromise(espDevice, promise)
    if (!isConnected(deviceName, espDevice)) {
      safePromise.reject(E_DEVICE_DISCONNECTED, "Device is not connected.")
      return
    }

    espDevice.scanNetworks(object : WiFiScanListener {
      override fun onWifiListReceived(wifiList: ArrayList<WiFiAccessPoint>?) {
        val resultArray = Arguments.createArray()

        wifiList?.forEach { item ->
          val resultMap = Arguments.createMap()
          resultMap.putString("ssid", item.wifiName)
          resultMap.putInt("rssi", item.rssi)
          resultMap.putInt("auth", item.security)
          resultArray.pushMap(resultMap)
        }

        safePromise.resolve(resultArray)
      }

      override fun onWiFiScanFailed(e: Exception?) {
        safePromise.reject(e ?: Exception("Unknown WiFi scan error"))
      }
    })
  }

  @ReactMethod
  override fun disconnect(deviceName: String) {
    // Clear the session first so the resulting disconnect isn't reported as unexpected
    val session = synchronized(connectLock) {
      if (connectedDeviceName == deviceName) takeSession() else null
    }

    if (session != null) {
      endSession(session)
      return
    }

    espDevices[deviceName]?.let { espDevice ->
      rejectPendingPromises(espDevice)
      espDevice.disconnectDevice()
    }
  }

  @ReactMethod
  override fun addListener(eventName: String) {
    // Events are emitted regardless of listeners; required by NativeEventEmitter
  }

  @ReactMethod
  override fun removeListeners(count: Double) {
    // Events are emitted regardless of listeners; required by NativeEventEmitter
  }

  @ReactMethod
  override fun provision(deviceName: String, ssid: String, passphrase: String, promise: Promise?) {
    val espDevice = espDevices[deviceName].guard {
      promise?.reject(Error("No ESP device found. Call createESPDevice first."))
      return
    }

    val safePromise = trackPromise(espDevice, promise)
    if (!isConnected(deviceName, espDevice)) {
      safePromise.reject(E_DEVICE_DISCONNECTED, "Device is not connected.")
      return
    }

    espDevice.provision(ssid, passphrase, object : ProvisionListener {
      override fun createSessionFailed(e: Exception?) {
        safePromise.reject(e ?: Exception("Unknown error"))
      }

      override fun wifiConfigSent() {
        return
      }

      override fun wifiConfigFailed(e: Exception?) {
        safePromise.reject(e ?: Exception("Unknown error"))
      }

      override fun wifiConfigApplied() {
        return
      }

      override fun wifiConfigApplyFailed(e: Exception?) {
        safePromise.reject(e ?: Exception("Unknown error"))
      }

      override fun provisioningFailedFromDevice(failureReason: ESPConstants.ProvisionFailureReason?) {
        safePromise.reject(Error(failureReason.toString()))
      }

      override fun deviceProvisioningSuccess() {
        val result = Arguments.createMap()
        result.putString("status", "success")
        safePromise.resolve(result)
      }

      override fun onProvisioningFailed(e: Exception?) {
        safePromise.reject(e ?: Exception("Unknown error"))
      }
    })
  }

  @ReactMethod
  override fun getProofOfPossession(deviceName: String, promise: Promise?) {
    val espDevice = espDevices[deviceName].guard {
      promise?.reject(Error("No ESP device found. Call createESPDevice first."))
      return
    }

    promise?.resolve(espDevice.proofOfPossession)
  }

  @ReactMethod
  override fun setProofOfPossession(deviceName: String, proofOfPossession: String, promise: Promise?) {
    val espDevice = espDevices[deviceName].guard {
      promise?.reject(Error("No ESP device found. Call createESPDevice first."))
      return
    }

    espDevice.proofOfPossession = proofOfPossession
    promise?.resolve(proofOfPossession)
  }

  @ReactMethod
  override fun getUsername(deviceName: String, promise: Promise?) {
    val espDevice = espDevices[deviceName].guard {
      promise?.reject(Error("No ESP device found. Call createESPDevice first."))
      return
    }

    promise?.resolve(espDevice.userName)
  }

  @ReactMethod
  override fun setUsername(deviceName: String, username: String, promise: Promise?) {
    val espDevice = espDevices[deviceName].guard {
      promise?.reject(Error("No ESP device found. Call createESPDevice first."))
      return
    }

    espDevice.userName = username
    promise?.resolve(username)
  }

  @ReactMethod
  override fun getDeviceName(deviceName: String, promise: Promise?) {
    val espDevice = espDevices[deviceName].guard {
      promise?.reject(Error("No ESP device found. Call createESPDevice first."))
      return
    }

    promise?.resolve(espDevice.deviceName)
  }

  @ReactMethod
  override fun setDeviceName(deviceName: String, newDeviceName: String, promise: Promise?) {
    val espDevice = espDevices[deviceName].guard {
      promise?.reject(Error("No ESP device found. Call createESPDevice first."))
      return
    }

    if (newDeviceName == "") {
      promise?.reject(Error("Cannot set empty device name."))
      return
    }

    // Not sure what this does
    espDevice.deviceName = newDeviceName

    promise?.resolve(newDeviceName)
  }

  override fun getPrimaryServiceUuid(deviceName: String, promise: Promise?) {
    val espDevice = espDevices[deviceName].guard {
      promise?.reject(Error("No ESP device found. Call createESPDevice first."))
      return
    }

    promise?.resolve(espDevice.primaryServiceUuid)
  }

  @ReactMethod
  override fun setPrimaryServiceUuid(deviceName: String, primaryServiceUuid: String, promise: Promise?) {
    val espDevice = espDevices[deviceName].guard {
      promise?.reject(Error("No ESP device found. Call createESPDevice first."))
      return
    }

    espDevice.primaryServiceUuid = primaryServiceUuid
    promise?.resolve(primaryServiceUuid)
  }

  @ReactMethod
  override fun getSecurityType(deviceName: String, promise: Promise?) {
    val espDevice = espDevices[deviceName].guard {
      promise?.reject(Error("No ESP device found. Call createESPDevice first."))
      return
    }

    promise?.resolve(espDevice.securityType.ordinal)
  }

  @ReactMethod
  override fun setSecurityType(deviceName: String, security: Double, promise: Promise?) {
    val espDevice = espDevices[deviceName].guard {
      promise?.reject(Error("No ESP device found. Call createESPDevice first."))
      return
    }

    val securityEnum = when (security.toInt()) {
      0 -> ESPConstants.SecurityType.SECURITY_0
      1 -> ESPConstants.SecurityType.SECURITY_1
      2 -> ESPConstants.SecurityType.SECURITY_2
      else -> ESPConstants.SecurityType.SECURITY_2
    }

    espDevice.securityType = securityEnum

    promise?.resolve(securityEnum.ordinal)
  }

  @ReactMethod
  override fun getTransportType(deviceName: String, promise: Promise?) {
    val espDevice = espDevices[deviceName].guard {
      promise?.reject(Error("No ESP device found. Call createESPDevice first."))
      return
    }

    promise?.resolve(espDevice.transportType.toString())
  }

  @ReactMethod
  override fun getVersionInfo(deviceName: String, promise: Promise?) {
    val espDevice = espDevices[deviceName].guard {
      promise?.reject(Error("No ESP device found. Call createESPDevice first."))
      return
    }

    val result = Arguments.createMap()

    if (espDevice.versionInfo !== null) {
      try {
        val protoVersion = JSONObject(espDevice.versionInfo).getJSONObject("prov")

        val prov = Arguments.createMap()
        if (protoVersion.has("sec_ver")) {
          prov.putInt("sec_ver", protoVersion.optInt("sec_ver"))
        }
        if (protoVersion.has("ver")) {
          prov.putString("ver", protoVersion.optString("ver"))
        }
        if (protoVersion.has("cap")) {
          val capabilities = Arguments.createArray()
          val cap = protoVersion.getJSONArray("cap")
          for (i in 0..<cap.length()) {
            capabilities.pushString(cap.getString(i))
          }
          prov.putArray("cap", capabilities)
        }

        result.putMap("prov", prov)
      } catch (e: JSONException) {
        // Ignore error
      }
    }

    promise?.resolve(result)
  }

  @ReactMethod
  override fun getDeviceCapabilities(deviceName: String, promise: Promise?) {
    val espDevice = espDevices[deviceName].guard {
      promise?.reject(Error("No ESP device found. Call createESPDevice first."))
      return
    }

    val capabilities = Arguments.createArray()

    if (espDevice.deviceCapabilities != null) {
      for (capability in espDevice.deviceCapabilities!!) {
        capabilities.pushString(capability)
      }
    }

    promise?.resolve(capabilities)
  }
}
