package com.nilogax.audibleHR

import android.Manifest
import android.bluetooth.*
import android.bluetooth.le.*
import android.content.*
import android.content.pm.PackageManager
import android.os.*
import android.util.Log
import android.view.View
import android.widget.*
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView

class MainActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "AudibleHR"
        private const val PREFS_NAME = "audibleHR_prefs"
        private const val PREF_LOWER_THRESHOLD = "lower_threshold"
        private const val PREF_UPPER_THRESHOLD = "upper_threshold"
        private const val PREF_TREND_WINDOW = "trend_window"
        private const val PREF_BONDED_DEVICE_ADDRESS = "bonded_device_address"
        private const val PREF_BONDED_DEVICE_NAME = "bonded_device_name"
        private const val REQUEST_PERMISSIONS = 100
        private const val SCAN_PERIOD_MS = 15000L
        private const val HR_SEEK_BAR_MIN = 90
    }

    // UI elements
    private lateinit var tvStatus: TextView
    private lateinit var tvHR: TextView
    private lateinit var tvTrend: TextView
    private lateinit var btnScan: Button
    private lateinit var btnDisconnect: Button
    private lateinit var btnForget: Button
    private lateinit var sliderLower: SeekBar
    private lateinit var sliderUpper: SeekBar
    private lateinit var tvLowerVal: TextView
    private lateinit var tvUpperVal: TextView
    private lateinit var sliderTrendWindow: SeekBar
    private lateinit var tvTrendWindowVal: TextView
    private lateinit var switchTestMode: Switch
    private lateinit var sliderTestHR: SeekBar
    private lateinit var tvTestHRVal: TextView
    private lateinit var layoutTestSlider: View
    private lateinit var rvDevices: RecyclerView
    private lateinit var tvBondedDevice: TextView
    private lateinit var layoutDeviceList: View
    private lateinit var tvBeepRate: TextView

    // BLE (user-initiated scan for device selection)
    private var bluetoothAdapter: BluetoothAdapter? = null
    private var bleScanner: BluetoothLeScanner? = null
    private var scanning = false
    private val scanHandler = Handler(Looper.getMainLooper())
    private val scannedDevices = mutableListOf<BluetoothDevice>()
    private lateinit var deviceAdapter: BleDeviceAdapter

    // Service
    private var monitorService: HRMonitorService? = null
    private var serviceBound = false

    // Prefs
    private lateinit var prefs: SharedPreferences

    // Broadcast receiver for HR updates from service
    private val hrReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                HRMonitorService.ACTION_HR_UPDATE -> {
                    val hr = intent.getIntExtra(HRMonitorService.EXTRA_HR, 0)
                    val trend = intent.getIntExtra(HRMonitorService.EXTRA_TREND, 0)
                    val beepInterval = intent.getLongExtra(HRMonitorService.EXTRA_BEEP_INTERVAL, 0)
                    updateHRDisplay(hr, trend, beepInterval)
                }
                HRMonitorService.ACTION_STATUS_UPDATE -> {
                    val status = intent.getStringExtra(HRMonitorService.EXTRA_STATUS) ?: ""
                    tvStatus.text = status
                }
                HRMonitorService.ACTION_DEVICE_CONNECTED -> {
                    val name = intent.getStringExtra(HRMonitorService.EXTRA_DEVICE_NAME) ?: "Device"
                    tvStatus.text = "Connected: $name"
                    updateConnectionUI(true)
                }
                HRMonitorService.ACTION_DEVICE_DISCONNECTED -> {
                    tvStatus.text = "Disconnected"
                    updateConnectionUI(false)
                }
            }
        }
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            val binder = service as HRMonitorService.LocalBinder
            monitorService = binder.getService()
            serviceBound = true
            syncSettingsToService()

            // Ensure the service is properly started as a foreground service, not just
            // bound. BIND_AUTO_CREATE creates it but doesn't call onStartCommand, so
            // startForeground() never runs without this explicit start.
            val address = prefs.getString(PREF_BONDED_DEVICE_ADDRESS, null)
            if (address != null && !monitorService!!.connected) {
                ContextCompat.startForegroundService(
                    this@MainActivity,
                    Intent(this@MainActivity, HRMonitorService::class.java).apply {
                        putExtra(HRMonitorService.EXTRA_DEVICE_ADDRESS, address)
                    }
                )
            }

            if (switchTestMode.isChecked) {
                monitorService?.setTestMode(true)
                monitorService?.setTestHR(sliderTestHR.progress + HR_SEEK_BAR_MIN)
            }
            Log.d(TAG, "Service connected")
        }

        override fun onServiceDisconnected(name: ComponentName) {
            monitorService = null
            serviceBound = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        initViews()
        setupBluetooth()
        loadSettings()
        setupListeners()
        registerReceiver()

        val bondedAddress = prefs.getString(PREF_BONDED_DEVICE_ADDRESS, null)
        if (bondedAddress != null) {
            val bondedName = prefs.getString(PREF_BONDED_DEVICE_NAME, "HR Sensor") ?: "HR Sensor"
            tvBondedDevice.text = "Remembered: $bondedName"
            tvBondedDevice.visibility = View.VISIBLE
            btnForget.visibility = View.VISIBLE

            if (checkPermissions(PendingPermissionAction.RECONNECT)) {
                bindToReconnect()
            } else {
                tvStatus.text = "Remembered: $bondedName — waiting for permissions..."
            }
        }
    }

    private fun bindToReconnect() {
        val bondedName = prefs.getString(PREF_BONDED_DEVICE_NAME, "HR Sensor") ?: "HR Sensor"
        tvStatus.text = "Remembered: $bondedName — connecting..."

        // Bind to the service — if it's already running (connected mid-activity) this
        // will attach to it. If not, BIND_AUTO_CREATE creates it and
        // onServiceConnected will kick off the connection attempt.
        bindService(
            Intent(this, HRMonitorService::class.java),
            serviceConnection,
            Context.BIND_AUTO_CREATE
        )
    }

    private fun initViews() {
        tvStatus = findViewById(R.id.tvStatus)
        tvHR = findViewById(R.id.tvHR)
        tvTrend = findViewById(R.id.tvTrend)
        btnScan = findViewById(R.id.btnScan)
        btnDisconnect = findViewById(R.id.btnDisconnect)
        btnForget = findViewById(R.id.btnForget)
        sliderLower = findViewById(R.id.sliderLower)
        sliderUpper = findViewById(R.id.sliderUpper)
        tvLowerVal = findViewById(R.id.tvLowerVal)
        tvUpperVal = findViewById(R.id.tvUpperVal)
        sliderTrendWindow = findViewById(R.id.sliderTrendWindow)
        tvTrendWindowVal = findViewById(R.id.tvTrendWindowVal)
        switchTestMode = findViewById(R.id.switchTestMode)
        sliderTestHR = findViewById(R.id.sliderTestHR)
        tvTestHRVal = findViewById(R.id.tvTestHRVal)
        layoutTestSlider = findViewById(R.id.layoutTestSlider)
        rvDevices = findViewById(R.id.rvDevices)
        tvBondedDevice = findViewById(R.id.tvBondedDevice)
        layoutDeviceList = findViewById(R.id.layoutDeviceList)
        tvBeepRate = findViewById(R.id.tvBeepRate)

        deviceAdapter = BleDeviceAdapter(scannedDevices) { device -> onDeviceSelected(device) }
        rvDevices.layoutManager = LinearLayoutManager(this)
        rvDevices.adapter = deviceAdapter

        btnDisconnect.visibility = View.GONE
        btnForget.visibility = View.GONE
        tvBondedDevice.visibility = View.GONE
        layoutDeviceList.visibility = View.GONE
        layoutTestSlider.visibility = View.GONE
    }

    private fun setupBluetooth() {
        val btManager = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        bluetoothAdapter = btManager.adapter
        if (bluetoothAdapter == null) {
            Toast.makeText(this, "Bluetooth not supported", Toast.LENGTH_LONG).show()
            btnScan.isEnabled = false
        }
    }

    private fun loadSettings() {
        val lower = prefs.getInt(PREF_LOWER_THRESHOLD, 120)
        val upper = prefs.getInt(PREF_UPPER_THRESHOLD, 130)
        val trendWindow = prefs.getInt(PREF_TREND_WINDOW, 6)

        sliderLower.progress = lower - HR_SEEK_BAR_MIN
        sliderUpper.progress = upper - HR_SEEK_BAR_MIN
        sliderTrendWindow.progress = trendWindow - 3

        tvLowerVal.text = "$lower bpm"
        tvUpperVal.text = "$upper bpm"
        tvTrendWindowVal.text = "${trendWindow}s"

        sliderTestHR.progress = lower - HR_SEEK_BAR_MIN
        tvTestHRVal.text = "$lower bpm"
    }

    private fun setupListeners() {
        btnScan.setOnClickListener {
            if (checkPermissions()) {
                if (scanning) stopScan() else startScan()
            }
        }

        btnDisconnect.setOnClickListener {
            monitorService?.disconnect()
            stopMonitorService()
            updateConnectionUI(false)
            tvStatus.text = "Disconnected."
        }

        btnForget.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("Forget Device")
                .setMessage("Forget the remembered HR sensor?")
                .setPositiveButton("Forget") { _, _ ->
                    prefs.edit()
                        .remove(PREF_BONDED_DEVICE_ADDRESS)
                        .remove(PREF_BONDED_DEVICE_NAME)
                        .apply()
                    tvBondedDevice.visibility = View.GONE
                    btnForget.visibility = View.GONE
                    monitorService?.disconnect()
                    stopMonitorService()
                    updateConnectionUI(false)
                    tvStatus.text = "Device forgotten. Scan to connect."
                }
                .setNegativeButton("Cancel", null)
                .show()
        }

        sliderLower.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, p: Int, user: Boolean) {
                val value = p + HR_SEEK_BAR_MIN
                tvLowerVal.text = "$value bpm"
                if (value >= sliderUpper.progress + HR_SEEK_BAR_MIN) {
                    sliderUpper.progress = p + 5
                }
                saveAndSyncSettings()
            }
            override fun onStartTrackingTouch(sb: SeekBar) {}
            override fun onStopTrackingTouch(sb: SeekBar) {}
        })

        sliderUpper.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, p: Int, user: Boolean) {
                val value = p + HR_SEEK_BAR_MIN
                tvUpperVal.text = "$value bpm"
                if (value <= sliderLower.progress + HR_SEEK_BAR_MIN) {
                    sliderLower.progress = p - 5
                }
                saveAndSyncSettings()
            }
            override fun onStartTrackingTouch(sb: SeekBar) {}
            override fun onStopTrackingTouch(sb: SeekBar) {}
        })

        sliderTrendWindow.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, p: Int, user: Boolean) {
                val value = p + 3
                tvTrendWindowVal.text = "${value}s"
                saveAndSyncSettings()
            }
            override fun onStartTrackingTouch(sb: SeekBar) {}
            override fun onStopTrackingTouch(sb: SeekBar) {}
        })

        switchTestMode.setOnCheckedChangeListener { _, checked ->
            if (checked && !serviceBound && !checkPermissions(PendingPermissionAction.TEST_MODE)) {
                // Permission dialog is in flight — bail and let onRequestPermissionsResult
                // re-trigger this once the user grants (or finally denies) the request.
                switchTestMode.isChecked = false
                return@setOnCheckedChangeListener
            }
            layoutTestSlider.visibility = if (checked) View.VISIBLE else View.GONE
            if (checked && !serviceBound) {
                val intent = Intent(this, HRMonitorService::class.java)
                ContextCompat.startForegroundService(this, intent)
                bindService(Intent(this, HRMonitorService::class.java), serviceConnection, Context.BIND_AUTO_CREATE)
            }
            monitorService?.setTestMode(checked)
            if (!checked) monitorService?.setTestHR(0)
        }

        sliderTestHR.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, p: Int, user: Boolean) {
                val hr = p + HR_SEEK_BAR_MIN
                tvTestHRVal.text = "$hr bpm"
                if (switchTestMode.isChecked) monitorService?.setTestHR(hr)
            }
            override fun onStartTrackingTouch(sb: SeekBar) {}
            override fun onStopTrackingTouch(sb: SeekBar) {}
        })
    }

    private fun saveAndSyncSettings() {
        val lower = sliderLower.progress + HR_SEEK_BAR_MIN
        val upper = sliderUpper.progress + HR_SEEK_BAR_MIN
        val trendWindow = sliderTrendWindow.progress + 3
        prefs.edit()
            .putInt(PREF_LOWER_THRESHOLD, lower)
            .putInt(PREF_UPPER_THRESHOLD, upper)
            .putInt(PREF_TREND_WINDOW, trendWindow)
            .apply()
        syncSettingsToService()
    }

    private fun syncSettingsToService() {
        val lower = sliderLower.progress + HR_SEEK_BAR_MIN
        val upper = sliderUpper.progress + HR_SEEK_BAR_MIN
        val trendWindow = sliderTrendWindow.progress + 3
        monitorService?.updateSettings(lower, upper, trendWindow)
    }

    private fun startScan() {
        if (!checkPermissions()) return
        scannedDevices.clear()
        deviceAdapter.notifyDataSetChanged()
        layoutDeviceList.visibility = View.VISIBLE
        scanning = true
        btnScan.text = "Stop Scan"
        tvStatus.text = "Scanning for HR sensors..."

        val filters = listOf(
            ScanFilter.Builder()
                .setServiceUuid(android.os.ParcelUuid(HRMonitorService.HR_SERVICE_UUID))
                .build()
        )
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        bleScanner = bluetoothAdapter?.bluetoothLeScanner
        bleScanner?.startScan(filters, settings, scanCallback)
        scanHandler.postDelayed({ stopScan() }, SCAN_PERIOD_MS)
    }

    private fun stopScan() {
        if (!scanning) return
        scanning = false
        btnScan.text = "Scan for HR Sensor"
        bleScanner?.stopScan(scanCallback)
        if (scannedDevices.isEmpty()) {
            tvStatus.text = "No HR sensors found. Is your sensor on?"
        } else {
            tvStatus.text = "Found ${scannedDevices.size} device(s). Tap to connect."
        }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val device = result.device
            if (scannedDevices.none { it.address == device.address }) {
                scannedDevices.add(device)
                runOnUiThread { deviceAdapter.notifyDataSetChanged() }
            }
        }

        override fun onScanFailed(errorCode: Int) {
            runOnUiThread {
                tvStatus.text = "Scan failed (error $errorCode). Check BT permissions."
                scanning = false
                btnScan.text = "Scan for HR Sensor"
            }
        }
    }

    private fun onDeviceSelected(device: BluetoothDevice) {
        stopScan()
        layoutDeviceList.visibility = View.GONE

        val name = if (ActivityCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT)
            == PackageManager.PERMISSION_GRANTED) device.name ?: device.address else device.address

        prefs.edit()
            .putString(PREF_BONDED_DEVICE_ADDRESS, device.address)
            .putString(PREF_BONDED_DEVICE_NAME, name)
            .apply()

        tvBondedDevice.text = "Remembered: $name"
        tvBondedDevice.visibility = View.VISIBLE
        btnForget.visibility = View.VISIBLE

        tvStatus.text = "Connecting to $name..."
        startMonitorService(device.address)
    }

    private fun startMonitorService(deviceAddress: String) {
        val intent = Intent(this, HRMonitorService::class.java).apply {
            putExtra(HRMonitorService.EXTRA_DEVICE_ADDRESS, deviceAddress)
        }
        ContextCompat.startForegroundService(this, intent)
        bindService(Intent(this, HRMonitorService::class.java), serviceConnection, Context.BIND_AUTO_CREATE)
    }

    private fun stopMonitorService() {
        if (serviceBound) {
            unbindService(serviceConnection)
            serviceBound = false
        }
        stopService(Intent(this, HRMonitorService::class.java))
    }

    private fun updateConnectionUI(connected: Boolean) {
        btnDisconnect.visibility = if (connected) View.VISIBLE else View.GONE
        btnScan.text = if (connected) "Scan for Different Sensor" else "Scan for HR Sensor"
        if (!connected) {
            tvHR.text = "--"
            tvTrend.text = ""
            tvBeepRate.text = ""
        }
    }

    private fun updateHRDisplay(hr: Int, trend: Int, beepIntervalMs: Long) {
        tvHR.text = if (hr > 0) "$hr" else "--"
        tvTrend.text = when {
            trend > 0 -> "▲ Rising"
            trend < 0 -> "▼ Falling"
            else      -> "— Steady"
        }
        tvBeepRate.text = if (beepIntervalMs > 0) {
            val bps = 1000.0 / beepIntervalMs
            "Beep rate: %.1f/s".format(bps)
        } else ""
    }

    private fun registerReceiver() {
        val filter = IntentFilter().apply {
            addAction(HRMonitorService.ACTION_HR_UPDATE)
            addAction(HRMonitorService.ACTION_STATUS_UPDATE)
            addAction(HRMonitorService.ACTION_DEVICE_CONNECTED)
            addAction(HRMonitorService.ACTION_DEVICE_DISCONNECTED)
        }
        LocalBroadcastManager.getInstance(this).registerReceiver(hrReceiver, filter)
    }

    private enum class PendingPermissionAction { SCAN, RECONNECT, TEST_MODE }
    private var pendingPermissionAction = PendingPermissionAction.SCAN

    private fun checkPermissions(action: PendingPermissionAction = PendingPermissionAction.SCAN): Boolean {
        val needed = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN)
                != PackageManager.PERMISSION_GRANTED) needed.add(Manifest.permission.BLUETOOTH_SCAN)
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT)
                != PackageManager.PERMISSION_GRANTED) needed.add(Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
                != PackageManager.PERMISSION_GRANTED) needed.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        return if (needed.isEmpty()) {
            true
        } else {
            pendingPermissionAction = action
            ActivityCompat.requestPermissions(this, needed.toTypedArray(), REQUEST_PERMISSIONS)
            false
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_PERMISSIONS) {
            if (grantResults.all { it == PackageManager.PERMISSION_GRANTED }) {
                when (pendingPermissionAction) {
                    PendingPermissionAction.SCAN -> startScan()
                    PendingPermissionAction.RECONNECT -> bindToReconnect()
                    PendingPermissionAction.TEST_MODE -> switchTestMode.isChecked = true
                }
            } else {
                val message = when (pendingPermissionAction) {
                    PendingPermissionAction.RECONNECT -> "Permissions required to reconnect to your HR sensor"
                    PendingPermissionAction.TEST_MODE -> "Permissions required to start Test Mode"
                    else -> "Permissions required for BLE scanning"
                }
                Toast.makeText(this, message, Toast.LENGTH_LONG).show()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        monitorService?.setActivityInForeground(true)
        if (switchTestMode.isChecked) {
            monitorService?.setTestMode(true)
            monitorService?.setTestHR(sliderTestHR.progress + HR_SEEK_BAR_MIN)
        }
    }

    override fun onPause() {
        super.onPause()
        monitorService?.setActivityInForeground(false)
        if (switchTestMode.isChecked) {
            monitorService?.setTestMode(false)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        LocalBroadcastManager.getInstance(this).unregisterReceiver(hrReceiver)
        if (serviceBound) {
            unbindService(serviceConnection)
            serviceBound = false
        }
        stopScan()
    }
}