package dev.drdpov.imudatagen

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.BatteryManager
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

class LoggerService : Service(), SensorEventListener, LocationListener {

    inner class LocalBinder : Binder() {
        fun getService(): LoggerService = this@LoggerService
    }

    private val binder = LocalBinder()
    private lateinit var sensorManager: SensorManager
    private lateinit var locationManager: LocationManager

    private var imuWriter: BufferedWriter? = null
    private var imuRawWriter: BufferedWriter? = null
    private var orientationWriter: BufferedWriter? = null
    private var gpsWriter: BufferedWriter? = null
    private var outputDir: File? = null

    val isRecording = AtomicBoolean(false)
    var sessionName: String = ""
    var imuSampleCount = 0L
    var gpsSampleCount = 0L

    enum class GpsStatus { DISABLED, WAITING, CONNECTED }
    @Volatile var gpsStatus = GpsStatus.DISABLED

    // Track latest GPS for combined logging if needed
    @Volatile var lastLat = Double.NaN
    @Volatile var lastLon = Double.NaN
    @Volatile var lastAlt = Double.NaN
    @Volatile var lastSpeed = Float.NaN
    @Volatile var lastGpsAccuracy = Float.NaN
    @Volatile var lastGpsTimestamp = 0L

    override fun onBind(intent: Intent): IBinder = binder

    override fun onCreate() {
        super.onCreate()
        sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        locationManager = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIFICATION_ID, buildNotification("Ready — tap to record"))
        return START_STICKY
    }

    fun startRecording() {
        if (isRecording.get()) return

        val sdf = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
        sessionName = sdf.format(Date())

        outputDir = File(getExternalFilesDir(null), "sessions/$sessionName").also {
            it.mkdirs()
        }

        imuWriter = BufferedWriter(FileWriter(File(outputDir, "imu.csv"))).apply {
            write("timestamp_ns,elapsed_ms,accel_x,accel_y,accel_z,gyro_x,gyro_y,gyro_z,mag_x,mag_y,mag_z")
            newLine()
        }

        imuRawWriter = BufferedWriter(FileWriter(File(outputDir, "imu_raw.csv"))).apply {
            write("timestamp_ns,elapsed_ms," +
                    "accel_x,accel_y,accel_z,accel_bias_x,accel_bias_y,accel_bias_z," +
                    "gyro_x,gyro_y,gyro_z,gyro_drift_x,gyro_drift_y,gyro_drift_z," +
                    "mag_x,mag_y,mag_z,mag_hard_iron_x,mag_hard_iron_y,mag_hard_iron_z")
            newLine()
        }

        orientationWriter = BufferedWriter(FileWriter(File(outputDir, "orientation.csv"))).apply {
            write("timestamp_ns,elapsed_ms," +
                    "rot_w,rot_x,rot_y,rot_z,rot_heading_accuracy," +
                    "game_rot_w,game_rot_x,game_rot_y,game_rot_z," +
                    "gravity_x,gravity_y,gravity_z," +
                    "battery_temp_c")
            newLine()
        }

        gpsWriter = BufferedWriter(FileWriter(File(outputDir, "gps.csv"))).apply {
            write("timestamp_ms,elapsed_ms,latitude,longitude,altitude,speed_ms,accuracy_m,provider")
            newLine()
        }

        registerSensors()
        registerGps()
        startBatteryPolling()

        isRecording.set(true)
        imuSampleCount = 0
        gpsSampleCount = 0

        // Update notification text to reflect recording state
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIFICATION_ID, buildNotification("Recording..."))
    }

    fun stopRecording(): File? {
        if (!isRecording.get()) return null

        isRecording.set(false)

        sensorManager.unregisterListener(this)
        locationManager.removeUpdates(this)
        stopBatteryPolling()

        imuWriter?.flush()
        imuWriter?.close()
        imuWriter = null

        imuRawWriter?.flush()
        imuRawWriter?.close()
        imuRawWriter = null

        orientationWriter?.flush()
        orientationWriter?.close()
        orientationWriter = null

        gpsWriter?.flush()
        gpsWriter?.close()
        gpsWriter = null

        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIFICATION_ID, buildNotification("Ready — tap to record"))

        return outputDir
    }

    @SuppressLint("MissingPermission")
    private fun registerSensors() {
        listOf(
            Sensor.TYPE_ACCELEROMETER,
            Sensor.TYPE_GYROSCOPE,
            Sensor.TYPE_MAGNETIC_FIELD,
            Sensor.TYPE_ACCELEROMETER_UNCALIBRATED,
            Sensor.TYPE_GYROSCOPE_UNCALIBRATED,
            Sensor.TYPE_MAGNETIC_FIELD_UNCALIBRATED,
            Sensor.TYPE_ROTATION_VECTOR,
            Sensor.TYPE_GAME_ROTATION_VECTOR,
            Sensor.TYPE_GRAVITY
        ).forEach { type ->
            sensorManager.getDefaultSensor(type)?.let {
                sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_FASTEST)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun registerGps() {
        if (locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
            locationManager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, this)
            gpsStatus = GpsStatus.WAITING
        } else {
            gpsStatus = GpsStatus.DISABLED
        }
    }

    // --- Sensor data accumulation per frame ---
    private val accel = FloatArray(3)
    private val gyro = FloatArray(3)
    private val mag = FloatArray(3)
    private var hasAccel = false
    private var hasGyro = false
    private var hasMag = false

    // Uncalibrated buffers (6 values each: measurement + bias/drift)
    private val accelRaw = FloatArray(6)
    private val gyroRaw = FloatArray(6)
    private val magRaw = FloatArray(6)
    private var hasAccelRaw = false
    private var hasGyroRaw = false
    private var hasMagRaw = false

    // Orientation buffers
    private val rotVec = FloatArray(5)      // w, x, y, z, heading_accuracy
    private val gameRotVec = FloatArray(4)  // w, x, y, z
    private val gravity = FloatArray(3)
    private var hasRotVec = false
    private var hasGameRotVec = false
    private var hasGravity = false

    // Battery temperature (polled at 1Hz)
    @Volatile private var lastBatteryTemp = Float.NaN
    private val batteryHandler = Handler(Looper.getMainLooper())
    private val batteryRunnable = object : Runnable {
        override fun run() {
            if (!isRecording.get()) return
            val intent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val temp = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
            if (temp != null && temp != Int.MIN_VALUE) {
                lastBatteryTemp = temp / 10f  // Android reports in tenths of degrees
            }
            batteryHandler.postDelayed(this, 1000L)
        }
    }

    private fun startBatteryPolling() = batteryHandler.post(batteryRunnable)
    private fun stopBatteryPolling() = batteryHandler.removeCallbacks(batteryRunnable)

    private val startElapsedNs = SystemClock.elapsedRealtimeNanos()

    override fun onSensorChanged(event: SensorEvent) {
        if (!isRecording.get()) return

        val elapsedMs = (event.timestamp - startElapsedNs) / 1_000_000L

        when (event.sensor.type) {
            // --- Calibrated ---
            Sensor.TYPE_ACCELEROMETER -> { event.values.copyInto(accel); hasAccel = true }
            Sensor.TYPE_GYROSCOPE -> { event.values.copyInto(gyro); hasGyro = true }
            Sensor.TYPE_MAGNETIC_FIELD -> { event.values.copyInto(mag); hasMag = true }

            // --- Uncalibrated ---
            Sensor.TYPE_ACCELEROMETER_UNCALIBRATED -> { event.values.copyInto(accelRaw); hasAccelRaw = true }
            Sensor.TYPE_GYROSCOPE_UNCALIBRATED -> { event.values.copyInto(gyroRaw); hasGyroRaw = true }
            Sensor.TYPE_MAGNETIC_FIELD_UNCALIBRATED -> { event.values.copyInto(magRaw); hasMagRaw = true }

            // --- Orientation ---
            Sensor.TYPE_ROTATION_VECTOR -> { event.values.copyInto(rotVec); hasRotVec = true }
            Sensor.TYPE_GAME_ROTATION_VECTOR -> { event.values.copyInto(gameRotVec); hasGameRotVec = true }
            Sensor.TYPE_GRAVITY -> { event.values.copyInto(gravity); hasGravity = true }
        }

        // Write calibrated row when all three calibrated sensors ready
        if (hasAccel && hasGyro && hasMag) {
            try {
                imuWriter?.apply {
                    write("${event.timestamp},$elapsedMs,")
                    write("${accel[0]},${accel[1]},${accel[2]},")
                    write("${gyro[0]},${gyro[1]},${gyro[2]},")
                    write("${mag[0]},${mag[1]},${mag[2]}")
                    newLine()
                }
                imuSampleCount++
            } catch (e: Exception) { }
            hasAccel = false; hasGyro = false; hasMag = false
        }

        // Write uncalibrated row when all three uncalibrated sensors ready
        if (hasAccelRaw && hasGyroRaw && hasMagRaw) {
            try {
                imuRawWriter?.apply {
                    write("${event.timestamp},$elapsedMs,")
                    write("${accelRaw[0]},${accelRaw[1]},${accelRaw[2]},${accelRaw[3]},${accelRaw[4]},${accelRaw[5]},")
                    write("${gyroRaw[0]},${gyroRaw[1]},${gyroRaw[2]},${gyroRaw[3]},${gyroRaw[4]},${gyroRaw[5]},")
                    write("${magRaw[0]},${magRaw[1]},${magRaw[2]},${magRaw[3]},${magRaw[4]},${magRaw[5]}")
                    newLine()
                }
            } catch (e: Exception) { }
            hasAccelRaw = false; hasGyroRaw = false; hasMagRaw = false
        }

        // Write orientation row when rotation vectors and gravity ready
        if (hasRotVec && hasGameRotVec && hasGravity) {
            try {
                orientationWriter?.apply {
                    // rotVec has 5 elements on most devices (4 + heading accuracy)
                    // but may have only 4 — guard with getOrElse
                    write("${event.timestamp},$elapsedMs,")
                    write("${rotVec[0]},${rotVec[1]},${rotVec[2]},${rotVec[3]},${rotVec.getOrElse(4) { Float.NaN }},")
                    write("${gameRotVec[0]},${gameRotVec[1]},${gameRotVec[2]},${gameRotVec[3]},")
                    write("${gravity[0]},${gravity[1]},${gravity[2]},")
                    write("$lastBatteryTemp")
                    newLine()
                }
            } catch (e: Exception) { }
            hasRotVec = false; hasGameRotVec = false; hasGravity = false
        }
    }

    override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) {}

    override fun onLocationChanged(location: Location) {
        if (!isRecording.get()) return

        gpsStatus = GpsStatus.CONNECTED
        lastLat = location.latitude
        lastLon = location.longitude
        lastAlt = location.altitude
        lastSpeed = location.speed
        lastGpsAccuracy = location.accuracy
        lastGpsTimestamp = location.time

        val elapsedMs = (SystemClock.elapsedRealtimeNanos() - startElapsedNs) / 1_000_000L

        try {
            gpsWriter?.apply {
                write("${location.time},$elapsedMs,")
                write("${location.latitude},${location.longitude},${location.altitude},")
                write("${location.speed},${location.accuracy},${location.provider}")
                newLine()
            }
            gpsSampleCount++
        } catch (e: Exception) { /* disk full guard */ }
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID, "IMU Logger", NotificationManager.IMPORTANCE_LOW
        ).apply { description = "IMU and GPS recording in progress" }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun buildNotification(text: String): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("IMU Logger")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setOngoing(true)
            .build()

    override fun onDestroy() {
        stopRecording()
        super.onDestroy()
    }

    companion object {
        const val CHANNEL_ID = "imu_logger_channel"
        const val NOTIFICATION_ID = 1
    }
}
