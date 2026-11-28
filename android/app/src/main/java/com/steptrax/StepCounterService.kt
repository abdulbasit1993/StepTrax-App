package com.steptrax

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.text.NumberFormat
import java.util.Calendar
import java.util.Locale
import kotlin.math.sqrt

data class StepSnapshot(
    val running: Boolean,
    val steps: Long,
    val today: Long,
    val dayKey: String,
    val source: String,
    val completedJson: String,
) {
    fun toJson(): String =
        JSONObject()
            .put("running", running)
            .put("steps", steps)
            .put("today", today)
            .put("dayKey", dayKey)
            .put("source", source)
            .put("completed", JSONObject(completedJson))
            .toString()
}

/** Process-wide channel from the service to the TurboModule (if it is alive). */
object StepBus {
    @Volatile var listener: ((StepSnapshot) -> Unit)? = null
}

class StepCounterService : Service(), SensorEventListener {

    private lateinit var sensorManager: SensorManager
    private lateinit var prefs: SharedPreferences
    private lateinit var notificationManager: NotificationManager
    private val handler = Handler(Looper.getMainLooper())
    private var wakeLock: PowerManager.WakeLock? = null

    @Volatile private var tracking = false
    @Volatile private var sessionSteps = 0L
    @Volatile private var todaySteps = 0L
    @Volatile private var dayKey = ""
    @Volatile private var source = SOURCE_NONE
    @Volatile private var completedJson = "{}"

    // Accelerometer detector state (main thread only)
    private var gravity = SensorManager.GRAVITY_EARTH
    private var aboveThreshold = false
    private var lastStepMs = 0L

    private var flushScheduled = false
    private val flushRunnable = Runnable {
        flushScheduled = false
        rolloverIfNeeded()
        persistNow()
        notificationManager.notify(NOTIF_ID, buildNotification())
    }

    private val dateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            rolloverIfNeeded()
            publish()
        }
    }

    override fun onCreate() {
        super.onCreate()
        sensorManager = getSystemService(SENSOR_SERVICE) as SensorManager
        prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        notificationManager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        createChannel()
        instance = this
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // A null intent means the system restarted us after killing the process.
        if (intent == null && !prefs.getBoolean(K_RUNNING, false)) {
            stopSelf()
            return START_NOT_STICKY
        }

        if (!tracking) {
            val forceAccel: Boolean
            if (intent != null) {
                sessionSteps = intent.getLongExtra(EXTRA_INITIAL_STEPS, 0L).coerceAtLeast(0L)
                todaySteps = intent.getLongExtra(EXTRA_TODAY_STEPS, 0L).coerceAtLeast(0L)
                dayKey = dayKeyNow()
                completedJson = prefs.getString(K_COMPLETED, "{}") ?: "{}"
                forceAccel = intent.getBooleanExtra(EXTRA_FORCE_ACCEL, false)
            } else {
                sessionSteps = prefs.getLong(K_STEPS, 0L)
                todaySteps = prefs.getLong(K_TODAY, 0L)
                dayKey = prefs.getString(K_DAY, "") ?: ""
                completedJson = prefs.getString(K_COMPLETED, "{}") ?: "{}"
                forceAccel = prefs.getString(K_SOURCE, "") == SOURCE_ACCEL
                rolloverIfNeeded()
            }
            resetAccelerometerState()

            // Must happen within a few seconds of startForegroundService().
            if (!enterForeground()) {
                stopSelf()
                return START_NOT_STICKY
            }
            if (!startSensor(forceAccel)) {
                stopSelf()
                return START_NOT_STICKY
            }

            tracking = true
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_DATE_CHANGED)
                addAction(Intent.ACTION_TIMEZONE_CHANGED)
            }
            ContextCompat.registerReceiver(this, dateReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            persistNow()
            publish()
        }
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // User swiped the app away. Keep counting; just make sure state is saved.
        persistNow()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        // onDestroy only runs on a deliberate stop; a process kill skips it,
        // which leaves K_RUNNING = true so START_STICKY can resume.
        handler.removeCallbacksAndMessages(null)
        sensorManager.unregisterListener(this)
        try { unregisterReceiver(dateReceiver) } catch (_: Exception) {}
        releaseWakeLock()
        tracking = false
        persistNow(commit = true)
        instance = null
        super.onDestroy()
    }

    // ---- foreground + notification ----

    private fun enterForeground(): Boolean {
        if (Build.VERSION.SDK_INT >= 29 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACTIVITY_RECOGNITION)
                != PackageManager.PERMISSION_GRANTED
        ) return false
        return try {
            val n = buildNotification()
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_HEALTH)
            } else {
                startForeground(NOTIF_ID, n)
            }
            true
        } catch (e: Exception) {
            false // e.g. ForegroundServiceStartNotAllowedException, SecurityException
        }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(CHANNEL_ID, "Step counting", NotificationManager.IMPORTANCE_LOW)
            channel.description = "Shown while StepTrax is counting your steps"
            channel.setShowBadge(false)
            notificationManager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val count = NumberFormat.getIntegerInstance().format(todaySteps)
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_steps)
            .setContentTitle("StepTrax is counting")
            .setContentText("$count steps today")
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    // ---- sensors ----

    private fun startSensor(forceAccel: Boolean): Boolean {
        val detector = if (forceAccel) null else sensorManager.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR)
        val accel = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

        val sensor: Sensor
        val name: String
        val rate: Int
        when {
            detector != null -> { sensor = detector; name = SOURCE_DETECTOR; rate = SensorManager.SENSOR_DELAY_NORMAL }
            accel != null -> { sensor = accel; name = SOURCE_ACCEL; rate = SensorManager.SENSOR_DELAY_GAME }
            else -> return false
        }
        if (!sensorManager.registerListener(this, sensor, rate)) return false
        source = name
        // The hardware step detector keeps working with the CPU asleep.
        // The accelerometer fallback needs the CPU awake to see motion.
        if (name == SOURCE_ACCEL) acquireWakeLock()
        return true
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "StepTrax:counter").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
            Sensor.TYPE_STEP_DETECTOR -> addStep()
            Sensor.TYPE_ACCELEROMETER -> handleAccelerometer(event)
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private fun handleAccelerometer(event: SensorEvent) {
        val x = event.values[0]
        val y = event.values[1]
        val z = event.values[2]
        val magnitude = sqrt(x * x + y * y + z * z)

        gravity = GRAVITY_ALPHA * gravity + (1 - GRAVITY_ALPHA) * magnitude
        val impulse = magnitude - gravity
        val nowMs = event.timestamp / 1_000_000L

        if (impulse > STEP_THRESHOLD) {
            if (!aboveThreshold && nowMs - lastStepMs >= MIN_STEP_INTERVAL_MS) {
                lastStepMs = nowMs
                addStep()
            }
            aboveThreshold = true
        } else if (impulse < STEP_THRESHOLD * 0.5f) {
            aboveThreshold = false
        }
    }

    private fun resetAccelerometerState() {
        gravity = SensorManager.GRAVITY_EARTH
        aboveThreshold = false
        lastStepMs = 0L
    }

    // ---- counting + state ----

    private fun addStep() {
        rolloverIfNeeded()
        sessionSteps += 1
        todaySteps += 1
        publish()
    }

    /** Called by the module's reset(). */
    fun resetSession() {
        handler.post {
            sessionSteps = 0L
            resetAccelerometerState()
            publish()
        }
    }

    private fun rolloverIfNeeded() {
        val now = dayKeyNow()
        if (now == dayKey) return
        if (dayKey.isNotEmpty() && todaySteps > 0) {
            val obj = JSONObject(completedJson)
            obj.put(dayKey, todaySteps)
            // keep only the 7 most recent finished days
            obj.keys().asSequence().sorted().toList().dropLast(7).forEach { obj.remove(it) }
            completedJson = obj.toString()
        }
        dayKey = now
        todaySteps = 0L
    }

    private fun publish() {
        try {
            StepBus.listener?.invoke(snapshot())
        } catch (_: Throwable) {
            // JS side may be torn down; never let that kill the service.
        }
        if (!flushScheduled) {
            flushScheduled = true
            handler.postDelayed(flushRunnable, FLUSH_INTERVAL_MS)
        }
    }

    fun snapshot() = StepSnapshot(tracking, sessionSteps, todaySteps, dayKey, source, completedJson)

    private fun persistNow(commit: Boolean = false) {
        val editor = prefs.edit()
            .putBoolean(K_RUNNING, tracking)
            .putLong(K_STEPS, sessionSteps)
            .putLong(K_TODAY, todaySteps)
            .putString(K_DAY, dayKey)
            .putString(K_SOURCE, source)
            .putString(K_COMPLETED, completedJson)
        if (commit) editor.commit() else editor.apply()
    }

    companion object {
        const val PREFS_NAME = "steptrax_store"
        const val EXTRA_INITIAL_STEPS = "initialSteps"
        const val EXTRA_TODAY_STEPS = "todaySteps"
        const val EXTRA_FORCE_ACCEL = "forceAccelerometer"

        const val SOURCE_DETECTOR = "STEP_DETECTOR"
        const val SOURCE_ACCEL = "ACCELEROMETER"
        const val SOURCE_NONE = "NONE"

        private const val CHANNEL_ID = "steptrax_counting"
        private const val NOTIF_ID = 1001
        private const val FLUSH_INTERVAL_MS = 2000L

        private const val K_RUNNING = "svc_running"
        private const val K_STEPS = "svc_steps"
        private const val K_TODAY = "svc_today"
        private const val K_DAY = "svc_day"
        private const val K_SOURCE = "svc_source"
        private const val K_COMPLETED = "svc_completed"

        private const val GRAVITY_ALPHA = 0.98f
        private const val STEP_THRESHOLD = 1.5f
        private const val MIN_STEP_INTERVAL_MS = 280L

        @Volatile var instance: StepCounterService? = null

        fun clearSavedSession(prefs: SharedPreferences) {
            prefs.edit().putLong(K_STEPS, 0L).apply()
        }

        fun readSnapshot(prefs: SharedPreferences) = StepSnapshot(
            running = false,
            steps = prefs.getLong(K_STEPS, 0L),
            today = prefs.getLong(K_TODAY, 0L),
            dayKey = prefs.getString(K_DAY, "") ?: "",
            source = prefs.getString(K_SOURCE, SOURCE_NONE) ?: SOURCE_NONE,
            completedJson = prefs.getString(K_COMPLETED, "{}") ?: "{}",
        )

        fun currentSnapshot(prefs: SharedPreferences): StepSnapshot =
            instance?.snapshot() ?: readSnapshot(prefs)

        fun dayKeyNow(): String {
            val c = Calendar.getInstance()
            return String.format(
                Locale.US, "%04d-%02d-%02d",
                c.get(Calendar.YEAR), c.get(Calendar.MONTH) + 1, c.get(Calendar.DAY_OF_MONTH),
            )
        }
    }
}