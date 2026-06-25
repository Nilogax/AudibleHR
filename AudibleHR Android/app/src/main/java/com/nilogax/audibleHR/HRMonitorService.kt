package com.nilogax.audibleHR

import android.Manifest
import android.app.*
import android.bluetooth.*
import android.content.*
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.*
import android.util.Log
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import java.util.UUID
import kotlin.math.*

class HRMonitorService : Service() {

    companion object {
        private const val TAG = "AudibleHR_Service"
        const val CHANNEL_ID = "audibleHR_channel"
        const val NOTIF_ID = 1

        // HR BLE UUIDs
        val HR_SERVICE_UUID: UUID = UUID.fromString("0000180d-0000-1000-8000-00805f9b34fb")
        val HR_MEASUREMENT_UUID: UUID = UUID.fromString("00002a37-0000-1000-8000-00805f9b34fb")
        val CLIENT_CHARACTERISTIC_CONFIG_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        // Intent extras / actions
        const val EXTRA_DEVICE_ADDRESS = "device_address"
        const val EXTRA_DEVICE_NAME = "device_name"
        const val EXTRA_HR = "hr"
        const val EXTRA_TREND = "trend"
        const val EXTRA_BEEP_INTERVAL = "beep_interval"
        const val EXTRA_STATUS = "status"

        const val ACTION_HR_UPDATE = "com.nilogax.audibleHR.HR_UPDATE"
        const val ACTION_STATUS_UPDATE = "com.nilogax.audibleHR.STATUS_UPDATE"
        const val ACTION_DEVICE_CONNECTED = "com.nilogax.audibleHR.DEVICE_CONNECTED"
        const val ACTION_DEVICE_DISCONNECTED = "com.nilogax.audibleHR.DEVICE_DISCONNECTED"

        // Beep audio parameters
        private const val SAMPLE_RATE = 44100
        private const val BEEP_DURATION_MS = 80
        private const val TONE_RISING_HZ = 1320.0  // E6 - higher pitch for rising trend
        private const val TONE_FALLING_HZ = 660.0   // E5 - lower pitch for falling/steady trend

        // Beep timing
        private const val MIN_BEEP_INTERVAL_MS = 150L  // max speed at upper limit
        private const val MAX_BEEP_INTERVAL_MS = 2000L // slowest at lower threshold

        private const val TREND_RISING_DELTA_BPM = 0.5
        private const val TREND_FALLING_DELTA_BPM = 0.5
    }

    inner class LocalBinder : Binder() {
        fun getService(): HRMonitorService = this@HRMonitorService
    }

    private val binder = LocalBinder()
    private var bluetoothGatt: BluetoothGatt? = null
    private var targetDeviceAddress: String? = null

    // Settings
    private var lowerThreshold = 120
    private var upperThreshold = 130
    private var trendWindowSeconds = 6

    // HR state — CopyOnWriteArrayList so BLE callback threads can't race on it
    private val hrHistory = java.util.concurrent.CopyOnWriteArrayList<Pair<Long, Int>>()
    private var currentHR = 0
    private var currentTrend = 0 // -1 falling, 0 steady, 1 rising

    private var isBeepingActive = false
    private var consecutiveBelowThreshold = 0
    private val STOP_BEEP_DEBOUNCE_SAMPLES = 3

    // Test mode
    private var testMode = false
    private var testHR = 0
    private val testModeHandler = Handler(Looper.getMainLooper())
    private var testModeRunnable: Runnable? = null
    private val TEST_MODE_TICK_MS = 1000L

    // Audio
    private var beepThread: Thread? = null
    private var beepRunning = false
    private var currentBeepIntervalMs = 0L

    // Notification throttle
    private var lastNotificationUpdateMs = 0L

    // BLE reconnect
    private val reconnectHandler = Handler(Looper.getMainLooper())
    private var reconnectRunnable: Runnable? = null
    private var isConnected = false
    val connected: Boolean get() = isConnected

    private val bluetoothAdapter: BluetoothAdapter? by lazy {
        (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
    }

    // Whether MainActivity is currently in the foreground
    @Volatile private var isActivityInForeground = false

    // Delayed self-stop after disconnect
    private val stopHandler = Handler(Looper.getMainLooper())
    private var stopRunnable: Runnable? = null
    private val STOP_DELAY_MS = 30_000L

    // Wake lock
    private lateinit var wakeLock: PowerManager.WakeLock

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AudibleHR::WakeLock")
        wakeLock.acquire(10 * 60 * 60 * 1000L) // 10 hours max

        val prefs = getSharedPreferences("audibleHR_prefs", Context.MODE_PRIVATE)
        lowerThreshold = prefs.getInt("lower_threshold", 120)
        upperThreshold = prefs.getInt("upper_threshold", 130)
        trendWindowSeconds = prefs.getInt("trend_window", 6)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIF_ID, buildNotification("Waiting for HR sensor..."))

        val address = intent?.getStringExtra(EXTRA_DEVICE_ADDRESS)
        if (address != null && !(isConnected && address == targetDeviceAddress)) {
            targetDeviceAddress = address
            connectToDevice(address)
            return START_STICKY
        }

        return if (isConnected) START_STICKY else START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    // ---- Public API for Activity ----

    fun updateSettings(lower: Int, upper: Int, trendWindow: Int) {
        lowerThreshold = lower
        upperThreshold = upper
        trendWindowSeconds = trendWindow
    }

    fun setTestMode(enabled: Boolean) {
        testMode = enabled
        if (enabled) {
            startTestModeTicker()
        } else {
            stopTestModeTicker()
            currentHR = 0
            hrHistory.clear()
            stopBeeping()
        }
    }

    fun setTestHR(hr: Int) {
        testHR = hr
        if (!testMode) {
            stopBeeping()
            return
        }

        if (hr > 0) {
            processHR(hr)
        } else {
            stopBeeping()
        }
    }

    private fun startTestModeTicker() {
        if (testModeRunnable != null) return // already running
        testModeRunnable = object : Runnable {
            override fun run() {
                if (testMode && testHR > 0) {
                    processHR(testHR)
                }
                testModeHandler.postDelayed(this, TEST_MODE_TICK_MS)
            }
        }
        testModeHandler.postDelayed(testModeRunnable!!, TEST_MODE_TICK_MS)
    }

    private fun stopTestModeTicker() {
        testModeRunnable?.let { testModeHandler.removeCallbacks(it) }
        testModeRunnable = null
    }

    fun disconnect() {
        reconnectRunnable?.let { reconnectHandler.removeCallbacks(it) }
        cancelDelayedStop()
        bluetoothGatt?.disconnect()
        bluetoothGatt?.close()
        bluetoothGatt = null
        isConnected = false
        targetDeviceAddress = null
        stopBeeping()
    }

    fun setActivityInForeground(inForeground: Boolean) {
        isActivityInForeground = inForeground
        if (inForeground) {
            cancelDelayedStop()
        }
    }

    private fun scheduleDelayedStop() {
        cancelDelayedStop()
        stopRunnable = Runnable {
            if (!isConnected && !isActivityInForeground) {
                Log.d(TAG, "Delayed stop triggered - stopping service")
                stopForeground(true)
                stopSelf()
            }
        }.also { stopHandler.postDelayed(it, STOP_DELAY_MS) }
    }

    private fun cancelDelayedStop() {
        stopRunnable?.let { stopHandler.removeCallbacks(it) }
        stopRunnable = null
    }

    // ---- BLE ----

    fun connectToDevice(address: String) {
        cancelDelayedStop()
        broadcastStatus("Connecting to $address...")
        val device = bluetoothAdapter?.getRemoteDevice(address) ?: run {
            broadcastStatus("Invalid device address")
            return
        }

        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT)
            != PackageManager.PERMISSION_GRANTED) {
            broadcastStatus("Missing BLUETOOTH_CONNECT permission")
            return
        }

        bluetoothGatt = device.connectGatt(
            this, false, gattCallback, BluetoothDevice.TRANSPORT_LE
        )

        scheduleConnectionTimeout()
    }

    private val CONNECTION_TIMEOUT_MS = 10_000L
    private var connectionTimeoutRunnable: Runnable? = null

    private fun scheduleConnectionTimeout() {
        connectionTimeoutRunnable?.let { reconnectHandler.removeCallbacks(it) }
        connectionTimeoutRunnable = Runnable {
            if (!isConnected && targetDeviceAddress != null) {
                Log.d(TAG, "Connection timed out, retrying...")
                bluetoothGatt?.close()
                bluetoothGatt = null
                targetDeviceAddress?.let { connectToDevice(it) }
            }
        }
        reconnectHandler.postDelayed(connectionTimeoutRunnable!!, CONNECTION_TIMEOUT_MS)
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (ActivityCompat.checkSelfPermission(applicationContext, Manifest.permission.BLUETOOTH_CONNECT)
                != PackageManager.PERMISSION_GRANTED) return

            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    Log.d(TAG, "Connected to GATT server")
                    connectionTimeoutRunnable?.let { reconnectHandler.removeCallbacks(it) }
                    isConnected = true
                    cancelDelayedStop()
                    gatt.discoverServices()
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    Log.d(TAG, "Disconnected from GATT server")
                    isConnected = false
                    targetDeviceAddress = null
                    currentHR = 0
                    stopBeeping()
                    broadcastDisconnected()
                    updateNotification("HR sensor disconnected")
                    if (!isActivityInForeground) {
                        scheduleDelayedStop()
                    }
                }
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                Log.w(TAG, "onServicesDiscovered error: $status")
                return
            }
            if (ActivityCompat.checkSelfPermission(applicationContext, Manifest.permission.BLUETOOTH_CONNECT)
                != PackageManager.PERMISSION_GRANTED) return

            val hrService = gatt.getService(HR_SERVICE_UUID)
            val hrChar = hrService?.getCharacteristic(HR_MEASUREMENT_UUID)

            if (hrChar == null) {
                broadcastStatus("No HR characteristic found on this device")
                return
            }

            gatt.setCharacteristicNotification(hrChar, true)
            val descriptor = hrChar.getDescriptor(CLIENT_CHARACTERISTIC_CONFIG_UUID)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                gatt.writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
            } else {
                @Suppress("DEPRECATION")
                descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                @Suppress("DEPRECATION")
                gatt.writeDescriptor(descriptor)
            }
        }

        override fun onDescriptorWrite(
            gatt: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int
        ) {
            if (ActivityCompat.checkSelfPermission(applicationContext, Manifest.permission.BLUETOOTH_CONNECT)
                != PackageManager.PERMISSION_GRANTED) return

            if (descriptor.characteristic.uuid == HR_MEASUREMENT_UUID) {
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    Log.d(TAG, "HR notifications enabled successfully")
                    val name = try { gatt.device.name ?: gatt.device.address } catch (e: Exception) { gatt.device.address }
                    broadcastConnected(name)
                    updateNotification("Connected: $name")
                } else {
                    Log.w(TAG, "Failed to enable HR notifications, status: $status")
                    broadcastStatus("Failed to enable HR notifications (status $status) — try reconnecting")
                }
            }
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            if (characteristic.uuid == HR_MEASUREMENT_UUID) {
                val hr = parseHRMeasurement(characteristic.value)
                if (!testMode) processHR(hr)
            }
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            if (characteristic.uuid == HR_MEASUREMENT_UUID) {
                val hr = parseHRMeasurement(value)
                if (!testMode) processHR(hr)
            }
        }
    }

    private fun parseHRMeasurement(value: ByteArray): Int {
        if (value.isEmpty()) return 0
        val flags = value[0].toInt() and 0xFF
        return if (flags and 0x01 != 0) {
            if (value.size >= 3) (value[1].toInt() and 0xFF) or ((value[2].toInt() and 0xFF) shl 8) else 0
        } else {
            if (value.size >= 2) value[1].toInt() and 0xFF else 0
        }
    }

    // ---- HR Processing ----

    @Synchronized
    private fun processHR(hr: Int) {
        currentHR = hr
        val now = System.currentTimeMillis()
        hrHistory.add(Pair(now, hr))

        val windowMs = trendWindowSeconds * 1000L
        hrHistory.removeAll { now - it.first > windowMs }

        currentTrend = calculateTrend()

        val interval: Long
        if (hr >= lowerThreshold) {
            interval = calculateBeepInterval(hr)
            currentBeepIntervalMs = interval
        } else {
            interval = currentBeepIntervalMs
        }

        val wasBeepingActive = isBeepingActive
        if (hr >= lowerThreshold) {
            consecutiveBelowThreshold = 0
            isBeepingActive = true
        } else {
            consecutiveBelowThreshold++
            if (consecutiveBelowThreshold >= STOP_BEEP_DEBOUNCE_SAMPLES) {
                isBeepingActive = false
            }
            // else: still below threshold but not for long enough yet — keep beeping
        }
        val justStartedBeeping = isBeepingActive && !wasBeepingActive

        if (isBeepingActive) {
            // Crossing the lower threshold should always announce with the rising tone

            val trendForTone = if (justStartedBeeping) 1 else currentTrend
            startOrUpdateBeeping(interval, trendForTone, hr >= upperThreshold)
        } else {
            stopBeeping()
        }

        broadcastHRUpdate(hr, currentTrend, interval)

        val now2 = System.currentTimeMillis()
        if (now2 - lastNotificationUpdateMs >= 3000L) {
            updateNotification("HR: $hr bpm")
            lastNotificationUpdateMs = now2
        }
    }

    private fun calculateTrend(): Int {
        if (hrHistory.size < 3) return 0

        val newestTime = hrHistory.last().first
        val oldestTime = hrHistory.first().first
        // Split the window in half by time, not by sample count
        val midpoint = oldestTime + (newestTime - oldestTime) / 2

        val olderHalf = hrHistory.filter { it.first <= midpoint }
        val recentHalf = hrHistory.filter { it.first > midpoint }

        // Need at least one sample on each side to compare
        if (olderHalf.isEmpty() || recentHalf.isEmpty()) return 0

        val olderAvg = olderHalf.map { it.second }.average()
        val recentAvg = recentHalf.map { it.second }.average()
        val delta = recentAvg - olderAvg

        return when {
            delta > TREND_RISING_DELTA_BPM  ->  1  // rising
            delta < -TREND_FALLING_DELTA_BPM -> -1  // falling
            else                              ->  0  // steady
        }
    }

    private fun calculateBeepInterval(hr: Int): Long {
        if (hr < lowerThreshold) return 0L
        if (hr >= upperThreshold) return MIN_BEEP_INTERVAL_MS
        val fraction = (hr - lowerThreshold).toDouble() / (upperThreshold - lowerThreshold).toDouble()
        val curved = fraction.pow(0.4)
        val logMin = ln(MIN_BEEP_INTERVAL_MS.toDouble())
        val logMax = ln(MAX_BEEP_INTERVAL_MS.toDouble())
        return exp(logMax + curved * (logMin - logMax)).toLong()
    }

    // ---- Audio ----

    @Volatile private var beepIntervalTarget = MAX_BEEP_INTERVAL_MS
    @Volatile private var beepTone = TONE_RISING_HZ
    @Volatile private var continuousTone = false

    private val CHUNK_SAMPLES = 512

    private fun startOrUpdateBeeping(intervalMs: Long, trend: Int, atUpperThreshold: Boolean) {
        beepIntervalTarget = intervalMs
        beepTone = when (trend) {
            1    -> TONE_RISING_HZ
            -1   -> TONE_FALLING_HZ
            else -> beepTone  // steady — keep whatever tone was last playing
        }
        continuousTone = atUpperThreshold

        if (!beepRunning) {
            beepRunning = true
            beepThread = Thread { beepLoop() }.apply { isDaemon = true; start() }
        }
    }

    private fun stopBeeping() {
        beepRunning = false
        beepThread?.interrupt()
        beepThread = null
        currentBeepIntervalMs = 0L
    }

    private fun beepLoop() {
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ALARM)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        val format = AudioFormat.Builder()
            .setSampleRate(SAMPLE_RATE)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()

        val minBuf = AudioTrack.getMinBufferSize(SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val bufBytes = maxOf(minBuf, SAMPLE_RATE / 5 * 2)

        val track = AudioTrack(attrs, format, bufBytes,
            AudioTrack.MODE_STREAM, AudioManager.AUDIO_SESSION_ID_GENERATE)
        track.setVolume(1.0f)
        track.play()

        var sampleClock = 0L

        try {
            while (beepRunning) {
                val intervalMs = beepIntervalTarget
                val freq = beepTone
                val continuous = continuousTone

                if (continuous) {
                    val buf = ShortArray(CHUNK_SAMPLES)
                    for (i in 0 until CHUNK_SAMPLES) {
                        val angle = 2.0 * PI * (sampleClock + i) * freq / SAMPLE_RATE
                        buf[i] = (sin(angle) * Short.MAX_VALUE).toInt().toShort()
                    }
                    track.write(buf, 0, CHUNK_SAMPLES)
                    sampleClock += CHUNK_SAMPLES
                } else {
                    val beepSamples  = (SAMPLE_RATE * BEEP_DURATION_MS / 1000)
                    val totalSamples = (SAMPLE_RATE * intervalMs / 1000).toInt()
                        .coerceAtLeast(beepSamples)

                    var written = 0
                    while (written < beepSamples && beepRunning) {
                        val chunk = minOf(CHUNK_SAMPLES, beepSamples - written)
                        val buf = ShortArray(chunk)
                        for (i in 0 until chunk) {
                            val s = written + i
                            val angle = 2.0 * PI * (sampleClock + s) * freq / SAMPLE_RATE
                            val env = (1.0 - cos(2.0 * PI * s / (beepSamples - 1))) / 2.0
                            buf[i] = (sin(angle) * env * Short.MAX_VALUE).toInt().toShort()
                        }
                        track.write(buf, 0, chunk)
                        written += chunk
                    }
                    sampleClock += beepSamples

                    val silenceSamples = totalSamples - beepSamples
                    var silenceWritten = 0
                    while (silenceWritten < silenceSamples && beepRunning) {
                        val chunk = minOf(CHUNK_SAMPLES, silenceSamples - silenceWritten)
                        track.write(ShortArray(chunk), 0, chunk)
                        silenceWritten += chunk
                    }
                    sampleClock += silenceSamples
                }
            }
        } catch (e: InterruptedException) {
            // normal shutdown
        } finally {
            track.stop()
            track.release()
        }
    }

    // ---- Notifications ----

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "AudibleHR Monitor",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Heart rate monitoring service"
                setSound(null, null)
            }
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pi = PendingIntent.getActivity(this, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("AudibleHR")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentIntent(pi)
            .setOngoing(true)
            .setSilent(true)
            .build()
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildNotification(text))
    }

    // ---- Broadcasts ----

    private fun broadcastStatus(msg: String) {
        LocalBroadcastManager.getInstance(this)
            .sendBroadcast(Intent(ACTION_STATUS_UPDATE).putExtra(EXTRA_STATUS, msg))
    }

    private fun broadcastConnected(name: String) {
        LocalBroadcastManager.getInstance(this)
            .sendBroadcast(Intent(ACTION_DEVICE_CONNECTED).putExtra(EXTRA_DEVICE_NAME, name))
    }

    private fun broadcastDisconnected() {
        LocalBroadcastManager.getInstance(this)
            .sendBroadcast(Intent(ACTION_DEVICE_DISCONNECTED))
    }

    private fun broadcastHRUpdate(hr: Int, trend: Int, intervalMs: Long) {
        LocalBroadcastManager.getInstance(this)
            .sendBroadcast(Intent(ACTION_HR_UPDATE).apply {
                putExtra(EXTRA_HR, hr)
                putExtra(EXTRA_TREND, trend)
                putExtra(EXTRA_BEEP_INTERVAL, intervalMs)
            })
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        // If the sensor isn't connected when the user swipes away, clean up immediately
        if (!isConnected) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        cancelDelayedStop()
        stopTestModeTicker()
        stopForeground(true)
        disconnect()
        if (wakeLock.isHeld) wakeLock.release()
        val notifManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        notifManager.cancel(NOTIF_ID)
    }
}