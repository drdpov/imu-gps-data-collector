package dev.drdpov.imudatagen

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Binder
import android.os.IBinder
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

        gpsWriter = BufferedWriter(FileWriter(File(outputDir, "gps.csv"))).apply {
            write("timestamp_ms,elapsed_ms,latitude,longitude,altitude,speed_ms,accuracy_m,provider")
            newLine()
        }

        registerSensors()
        registerGps()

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

        imuWriter?.flush()
        imuWriter?.close()
        imuWriter = null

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
            Sensor.TYPE_MAGNETIC_FIELD
        ).forEach { type ->
            sensorManager.getDefaultSensor(type)?.let {
                // SENSOR_DELAY_FASTEST = ~100Hz on most devices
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
    private val startElapsedNs = SystemClock.elapsedRealtimeNanos()

    override fun onSensorChanged(event: SensorEvent) {
        if (!isRecording.get()) return

        when (event.sensor.type) {
            Sensor.TYPE_ACCELEROMETER -> { event.values.copyInto(accel); hasAccel = true }
            Sensor.TYPE_GYROSCOPE -> { event.values.copyInto(gyro); hasGyro = true }
            Sensor.TYPE_MAGNETIC_FIELD -> { event.values.copyInto(mag); hasMag = true }
        }

        // Write row when we have all three sensors for this timestamp window
        if (hasAccel && hasGyro && hasMag) {
            val elapsedMs = (event.timestamp - startElapsedNs) / 1_000_000L
            try {
                imuWriter?.apply {
                    write("${event.timestamp},$elapsedMs,")
                    write("${accel[0]},${accel[1]},${accel[2]},")
                    write("${gyro[0]},${gyro[1]},${gyro[2]},")
                    write("${mag[0]},${mag[1]},${mag[2]}")
                    newLine()
                }
                imuSampleCount++
            } catch (e: Exception) { /* disk full guard */ }
            hasAccel = false; hasGyro = false; hasMag = false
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
