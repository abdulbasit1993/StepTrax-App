package com.steptrax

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
    NativeStepCounterSpec(reactContext) {

    private val sensorManager =
        reactContext.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val prefs =
        reactContext.getSharedPreferences(StepCounterService.PREFS_NAME, Context.MODE_PRIVATE)

    private val busListener: (StepSnapshot) -> Unit = { emit(it) }

    init {
        StepBus.listener = busListener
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

    override fun invalidate() {
        // Do NOT stop the service here. The service must outlive the React host.
        if (StepBus.listener === busListener) StepBus.listener = null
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
    }
}