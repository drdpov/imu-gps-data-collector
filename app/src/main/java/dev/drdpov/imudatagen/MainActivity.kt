package dev.drdpov.imudatagen

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import dev.drdpov.imudatagen.ui.theme.IMUDataGenTheme
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class MainActivity : ComponentActivity() {

    private var loggerService: LoggerService? = null
    private var isBound = false

    private val isRecording = mutableStateOf(false)
    private val imuCount = mutableStateOf(0L)
    private val gpsCount = mutableStateOf(0L)
    private val statusText = mutableStateOf("Idle")
    private val lastGps = mutableStateOf("")
    private val sessionSaved = mutableStateOf(false)
    private val gpsStatus = mutableStateOf(LoggerService.GpsStatus.DISABLED)

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            loggerService = (service as LoggerService.LocalBinder).getService()
            isBound = true
        }
        override fun onServiceDisconnected(name: ComponentName) {
            isBound = false
            loggerService = null
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        if (permissions.values.all { it }) startRecording()
        else Toast.makeText(this, "Location permission required", Toast.LENGTH_LONG).show()
    }

    private val statsRunnable = object : Runnable {
        override fun run() {
            val service = loggerService ?: return
            if (!service.isRecording.get()) return
            imuCount.value = service.imuSampleCount
            gpsCount.value = service.gpsSampleCount
            gpsStatus.value = service.gpsStatus
            statusText.value = "Recording: ${service.sessionName}"
            val lat = service.lastLat
            val lon = service.lastLon
            if (!lat.isNaN()) lastGps.value = "Last GPS: %.6f, %.6f".format(lat, lon)
            Handler(mainLooper).postDelayed(this, 500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        Intent(this, LoggerService::class.java).also {
            ContextCompat.startForegroundService(this, it)
            bindService(it, serviceConnection, Context.BIND_AUTO_CREATE)
        }

        setContent {
            IMUDataGenTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    LoggerScreen(
                        isRecording = isRecording.value,
                        imuCount = imuCount.value,
                        gpsCount = gpsCount.value,
                        statusText = statusText.value,
                        lastGps = lastGps.value,
                        sessionSaved = sessionSaved.value,
                        gpsStatus = gpsStatus.value,
                        onRecordClick = {
                            if (isRecording.value) stopRecording()
                            else checkPermissionsAndRecord()
                        },
                        onShareClick = { shareLastSession() }
                    )
                }
            }
        }
    }

    private fun checkPermissionsAndRecord() {
        val required = arrayOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
        val missing = required.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) startRecording()
        else permissionLauncher.launch(missing.toTypedArray())
    }

    private fun startRecording() {
        loggerService?.startRecording()
        isRecording.value = true
        sessionSaved.value = false
        imuCount.value = 0
        gpsCount.value = 0
        lastGps.value = ""
        Handler(mainLooper).post(statsRunnable)
    }

    private fun stopRecording() {
        val outputDir = loggerService?.stopRecording()
        isRecording.value = false
        outputDir?.let {
            statusText.value = "Saved: ${it.name}"
            sessionSaved.value = true
        }
    }

    private fun shareLastSession() {
        val sessionsDir = File(getExternalFilesDir(null), "sessions")
        val latest = sessionsDir.listFiles()?.maxByOrNull { it.lastModified() } ?: run {
            Toast.makeText(this, "No sessions found", Toast.LENGTH_SHORT).show()
            return
        }
        val zipFile = File(cacheDir, "${latest.name}.zip")
        ZipOutputStream(zipFile.outputStream().buffered()).use { zos ->
            latest.listFiles()?.filter { it.extension == "csv" }?.forEach { csv ->
                zos.putNextEntry(ZipEntry(csv.name))
                csv.inputStream().use { it.copyTo(zos) }
                zos.closeEntry()
            }
        }
        val uri = FileProvider.getUriForFile(this, "$packageName.provider", zipFile)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "application/zip"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(intent, "Share IMU session"))
    }

    override fun onDestroy() {
        if (isBound) unbindService(serviceConnection)
        super.onDestroy()
    }
}

@Composable
fun LoggerScreen(
    isRecording: Boolean,
    imuCount: Long,
    gpsCount: Long,
    statusText: String,
    lastGps: String,
    sessionSaved: Boolean,
    gpsStatus: LoggerService.GpsStatus,
    onRecordClick: () -> Unit,
    onShareClick: () -> Unit
) {
    val gpsColor = when (gpsStatus) {
        LoggerService.GpsStatus.CONNECTED -> Color(0xFF43A047)
        LoggerService.GpsStatus.WAITING   -> Color(0xFFFFA000)
        LoggerService.GpsStatus.DISABLED  -> Color(0xFFE53935)
    }
    val gpsLabel = when (gpsStatus) {
        LoggerService.GpsStatus.CONNECTED -> "GPS: connected"
        LoggerService.GpsStatus.WAITING   -> "GPS: waiting for fix..."
        LoggerService.GpsStatus.DISABLED  -> "GPS: disabled"
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Text("IMU Logger", style = MaterialTheme.typography.headlineMedium)

        Spacer(modifier = Modifier.height(8.dp))

        Button(
            onClick = onRecordClick,
            modifier = Modifier
                .fillMaxWidth()
                .height(64.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = if (isRecording) Color(0xFFE53935) else Color(0xFF43A047)
            )
        ) {
            Text(
                if (isRecording) "Stop Recording" else "Start Recording",
                style = MaterialTheme.typography.titleMedium
            )
        }

        Text(
            statusText,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        // GPS status badge
        Surface(
            shape = MaterialTheme.shapes.small,
            color = gpsColor.copy(alpha = 0.15f),
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                gpsLabel,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                style = MaterialTheme.typography.bodyMedium,
                color = gpsColor
            )
        }

        if (isRecording || imuCount > 0) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text("IMU samples: $imuCount", style = MaterialTheme.typography.bodyLarge)
                    Text("GPS samples: $gpsCount", style = MaterialTheme.typography.bodyLarge)
                    if (lastGps.isNotEmpty()) {
                        Text(
                            lastGps,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }

        Spacer(modifier = Modifier.weight(1f))

        Button(
            onClick = onShareClick,
            enabled = sessionSaved,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Share Last Session")
        }
    }
}