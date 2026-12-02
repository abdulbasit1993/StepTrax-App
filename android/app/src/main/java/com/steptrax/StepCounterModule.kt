package com.steptrax

import android.app.Activity
import android.net.Uri
import com.facebook.react.bridge.ActivityEventListener
import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.facebook.react.bridge.Arguments
import com.facebook.react.bridge.Promise
import com.facebook.react.bridge.ReactApplicationContext
import com.facebook.react.module.annotations.ReactModule

@ReactModule(name = StepCounterModule.NAME)
class StepCounterModule(private val reactContext: ReactApplicationContext) :
    NativeStepCounterSpec(reactContext), ActivityEventListener {

    private val sensorManager =
        reactContext.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val prefs =
        reactContext.getSharedPreferences(StepCounterService.PREFS_NAME, Context.MODE_PRIVATE)

    private val busListener: (StepSnapshot) -> Unit = { emit(it) }

    private var pendingExportPromise: Promise? = null
    private var pendingExportJson: String? = null
    private var pendingImportPromise: Promise? = null

    init {
        StepBus.listener = busListener
        reactContext.addActivityEventListener(this)
    }

    override fun getName() = NAME

    override fun getSensorType(promise: Promise) {
        val type = when {
            sensorManager.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR) != null ->
                StepCounterService.SOURCE_DETECTOR
            sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) != null ->
                StepCounterService.SOURCE_ACCEL
            else -> StepCounterService.SOURCE_NONE
        }
        promise.resolve(type)
    }

    override fun start(
        initialSteps: Double,
        todaySteps: Double,
        forceAccelerometer: Boolean,
        promise: Promise,
    ) {
        val hasDetector = !forceAccelerometer &&
            sensorManager.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR) != null
        val hasAccel = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) != null
        val source = when {
            hasDetector -> StepCounterService.SOURCE_DETECTOR
            hasAccel -> StepCounterService.SOURCE_ACCEL
            else -> {
                promise.reject("E_NO_SENSOR", "No usable motion sensor on this device.")
                return
            }
        }

        if (Build.VERSION.SDK_INT >= 29 &&
            ContextCompat.checkSelfPermission(reactContext, Manifest.permission.ACTIVITY_RECOGNITION)
                != PackageManager.PERMISSION_GRANTED
        ) {
            promise.reject("E_PERMISSION", "Physical activity permission is required to count in the background.")
            return
        }

        val intent = Intent(reactContext, StepCounterService::class.java)
            .putExtra(StepCounterService.EXTRA_INITIAL_STEPS, initialSteps.toLong().coerceAtLeast(0L))
            .putExtra(StepCounterService.EXTRA_TODAY_STEPS, todaySteps.toLong().coerceAtLeast(0L))
            .putExtra(StepCounterService.EXTRA_FORCE_ACCEL, forceAccelerometer)
        try {
            ContextCompat.startForegroundService(reactContext, intent)
            promise.resolve(source)
        } catch (e: Exception) {
            promise.reject("E_SERVICE", e.message ?: "Could not start the step service.", e)
        }
    }

    override fun pause() {
        reactContext.stopService(Intent(reactContext, StepCounterService::class.java))
    }

    override fun reset() {
        val service = StepCounterService.instance
        if (service != null) {
            service.resetSession()
        } else {
            StepCounterService.clearSavedSession(prefs)
            emit(StepCounterService.readSnapshot(prefs))
        }
    }

    override fun getServiceState(promise: Promise) {
        promise.resolve(StepCounterService.currentSnapshot(prefs).toJson())
    }

    override fun getItem(key: String, promise: Promise) {
        promise.resolve(prefs.getString(key, "") ?: "")
    }

    override fun setItem(key: String, value: String) {
        prefs.edit().putString(key, value).apply()
    }

    override fun exportBackup(suggestedName: String, jsonContent: String, promise: Promise) {
        val activity = reactContext.currentActivity
        if (activity == null) {
            promise.reject("E_NO_ACTIVITY", "No active screen available to open file picker.")
            return
        }
        if (pendingExportPromise != null || pendingImportPromise != null) {
            promise.reject("E_BUSY", "Another file operation is already in progress.")
            return
        }

        pendingExportPromise = promise
        pendingExportJson = jsonContent

        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/json"
            putExtra(Intent.EXTRA_TITLE, suggestedName)
        }
        try {
            activity.startActivityForResult(intent, REQ_EXPORT_BACKUP)
        } catch (e: Exception) {
            pendingExportPromise = null
            pendingExportJson = null
            promise.reject("E_PICKER", e.message ?: "Could not open save dialog.", e)
        }
    }

    override fun importBackup(promise: Promise) {
        val activity = reactContext.currentActivity
        if (activity == null) {
            promise.reject("E_NO_ACTIVITY", "No active screen available to open file picker.")
            return
        }
        if (pendingExportPromise != null || pendingImportPromise != null) {
            promise.reject("E_BUSY", "Another file operation is already in progress.")
            return
        }

        pendingImportPromise = promise

        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            // Use */* + EXTRA_MIME_TYPES because some Android file managers tag .json as octet-stream
            type = "*/*"
            putExtra(
                Intent.EXTRA_MIME_TYPES,
                arrayOf("application/json", "text/plain", "application/octet-stream"),
            )
        }
        try {
            activity.startActivityForResult(intent, REQ_IMPORT_BACKUP)
        } catch (e: Exception) {
            pendingImportPromise = null
            promise.reject("E_PICKER", e.message ?: "Could not open file picker.", e)
        }
    }

    override fun onActivityResult(
        activity: Activity,
        requestCode: Int,
        resultCode: Int,
        data: Intent?,
    ) {
        when (requestCode) {
            REQ_EXPORT_BACKUP -> {
                val promise = pendingExportPromise
                val json = pendingExportJson
                pendingExportPromise = null
                pendingExportJson = null
                if (promise == null) return

                if (resultCode != Activity.RESULT_OK || data?.data == null || json == null) {
                    promise.resolve(false) // User cancelled
                    return
                }
                writeUriText(data.data!!, json, promise)
            }
            REQ_IMPORT_BACKUP -> {
                val promise = pendingImportPromise
                pendingImportPromise = null
                if (promise == null) return

                if (resultCode != Activity.RESULT_OK || data?.data == null) {
                    promise.resolve("") // User cancelled
                    return
                }
                readUriText(data.data!!, promise)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        // No-op
    }

    private fun writeUriText(uri: Uri, content: String, promise: Promise) {
        try {
            reactContext.contentResolver.openOutputStream(uri, "wt")?.use { out ->
                out.write(content.toByteArray(Charsets.UTF_8))
                out.flush()
            } ?: run {
                promise.reject("E_WRITE", "Could not open output stream for selected file.")
                return
            }
            promise.resolve(true)
        } catch (e: Exception) {
            promise.reject("E_WRITE", e.message ?: "Failed to write backup file.", e)
        }
    }

    private fun readUriText(uri: Uri, promise: Promise) {
        try {
            val text = reactContext.contentResolver.openInputStream(uri)?.use { input ->
                input.bufferedReader(Charsets.UTF_8).readText()
            }
            if (text == null) {
                promise.reject("E_READ", "Could not open selected file.")
                return
            }
            promise.resolve(text)
        } catch (e: Exception) {
            promise.reject("E_READ", e.message ?: "Failed to read backup file.", e)
        }
    }

    override fun invalidate() {
        // Do NOT stop the service here. The service must outlive the React host.
        if (StepBus.listener === busListener) StepBus.listener = null
        reactContext.removeActivityEventListener(this)
        super.invalidate()
    }

    private fun emit(s: StepSnapshot) {
        val payload = Arguments.createMap()
        payload.putDouble("steps", s.steps.toDouble())
        payload.putDouble("today", s.today.toDouble())
        payload.putString("dayKey", s.dayKey)
        payload.putString("source", s.source)
        emitOnStepUpdate(payload)
    }

    companion object {
        const val NAME = "NativeStepCounter"
        private const val REQ_EXPORT_BACKUP = 4101
        private const val REQ_IMPORT_BACKUP = 4102
    }
}