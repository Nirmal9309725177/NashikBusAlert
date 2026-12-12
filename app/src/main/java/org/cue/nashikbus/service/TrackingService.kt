package org.cue.nashikbus.service

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.os.HandlerThread
import android.os.IBinder
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.cue.nashikbus.MainActivity
import org.cue.nashikbus.R
import org.cue.nashikbus.data.BusStop
import org.cue.nashikbus.data.GeocodeClient
import org.cue.nashikbus.data.Prefs
import org.cue.nashikbus.data.StopStore
import org.cue.nashikbus.logic.AppLanguage
import org.cue.nashikbus.logic.Fix
import org.cue.nashikbus.logic.Messages
import org.cue.nashikbus.logic.StopDetector

/**
 * Foreground service: listens to GPS through the Fused Location Provider and speaks bus stop alerts
 * (approaching at ~300 m, arriving at ~150 m) and the current area / road name, also with the screen off.
 *
 * Battery: high-accuracy 2 s updates only while a stop is within ~1 km; otherwise a balanced 10 s mode.
 */
class TrackingService : Service() {

    private enum class PowerMode { FAST, ECO }

    private lateinit var client: FusedLocationProviderClient
    private lateinit var prefs: Prefs
    private lateinit var speaker: Speaker
    private lateinit var locationThread: HandlerThread
    private val detector = StopDetector()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile private var allStops: List<BusStop> = emptyList()
    @Volatile private var activeStops: List<BusStop> = emptyList()
    @Volatile private var activeVerifiedOnly = false

    private var started = false
    private var powerMode = PowerMode.FAST
    private var farFixes = 0
    private var lastNotificationText = ""
    private var appliedLanguage: AppLanguage? = null
    private var lastNotificationAt = 0L

    private var lastGeocodePoint: Location? = null
    private var lastGeocodeAt = 0L
    @Volatile private var geocoding = false
    private var lastLocalityKey: String? = null

    private val callback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            for (location in result.locations) onFix(location)
        }
    }

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        client = LocationServices.getFusedLocationProviderClient(this)
        locationThread = HandlerThread("bus-location").also { it.start() }
        speaker = Speaker(this, prefs.language)
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopTracking()
            return START_NOT_STICKY
        }
        // A null intent means Android restarted the service; only continue if tracking was wanted.
        if (intent == null && !prefs.trackingWanted) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (!hasFineLocation()) {
            prefs.trackingWanted = false
            stopSelf()
            return START_NOT_STICKY
        }
        if (!started) {
            try {
                ServiceCompat.startForeground(
                    this, NOTIFICATION_ID, buildNotification(getString(R.string.notif_listening)),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
                )
            } catch (e: Exception) {
                prefs.trackingWanted = false
                stopSelf()
                return START_NOT_STICKY
            }
            started = true
            prefs.trackingWanted = true
            TrackingState.setRunning(true)
            reloadStops()
            scope.launch {
                StopStore.updates.collect { reloadStops() }
            }
            speaker.setPreferredLanguage(prefs.language)
            val text = speaker.speak { Messages.trackingOn(it) }
            TrackingState.setAnnouncement(text)
            requestUpdates(PowerMode.FAST)
        }
        return START_STICKY
    }

    private fun reloadStops() {
        allStops = StopStore.load(applicationContext).stops
        activeVerifiedOnly = !prefs.verifiedOnly
        activeStops = emptyList() // force rebuild on next fix
    }

    private fun currentStops(): List<BusStop> {
        val verifiedOnly = prefs.verifiedOnly
        if (activeVerifiedOnly != verifiedOnly || activeStops.isEmpty()) {
            activeStops = if (verifiedOnly) allStops.filter { it.verified } else allStops
            activeVerifiedOnly = verifiedOnly
        }
        return activeStops
    }

    @SuppressLint("MissingPermission")
    private fun requestUpdates(mode: PowerMode) {
        val request = when (mode) {
            PowerMode.FAST -> LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 2_000L)
                .setMinUpdateIntervalMillis(1_000L)
                .setMinUpdateDistanceMeters(5f)
                .build()
            PowerMode.ECO -> LocationRequest.Builder(Priority.PRIORITY_BALANCED_POWER_ACCURACY, 10_000L)
                .setMinUpdateIntervalMillis(5_000L)
                .setMinUpdateDistanceMeters(25f)
                .build()
        }
        try {
            client.requestLocationUpdates(request, callback, locationThread.looper)
            powerMode = mode
        } catch (e: SecurityException) {
            stopTracking()
        }
    }

    private fun onFix(location: Location) {
        val fix = Fix(
            lat = location.latitude,
            lon = location.longitude,
            accuracy = if (location.hasAccuracy()) location.accuracy else null,
            speedMps = if (location.hasSpeed()) location.speed else null,
            bearingDeg = if (location.hasBearing()) location.bearing else null
        )
        val now = SystemClock.elapsedRealtime()

        val language = prefs.language
        if (language != appliedLanguage) {
            appliedLanguage = language
            speaker.setPreferredLanguage(language)
        }

        val alert = detector.update(currentStops(), fix, now)
        if (alert != null) {
            val text = speaker.speak(interrupt = true) { Messages.alert(alert, it) }
            TrackingState.setAnnouncement(text)
            updateNotification(text, now, force = true)
        }

        adjustPower(detector.nearestMeters)
        maybeAnnounceLocality(location, now)
    }

    private fun adjustPower(nearestMeters: Double) {
        if (powerMode == PowerMode.FAST) {
            if (nearestMeters > FAR_METERS) {
                if (++farFixes >= 3) {
                    farFixes = 0
                    requestUpdates(PowerMode.ECO)
                }
            } else {
                farFixes = 0
            }
        } else if (nearestMeters < NEAR_METERS) {
            farFixes = 0
            requestUpdates(PowerMode.FAST)
        }
    }

    private fun maybeAnnounceLocality(location: Location, now: Long) {
        if (!prefs.announceLocality || geocoding) return
        if (location.hasAccuracy() && location.accuracy > 100f) return
        val last = lastGeocodePoint
        if (last != null && (location.distanceTo(last) < 200f || now - lastGeocodeAt < 45_000L)) return
        geocoding = true
        lastGeocodeAt = now
        lastGeocodePoint = Location(location)
        val lang = prefs.language
        scope.launch {
            try {
                val address = GeocodeClient.reverse(location.latitude, location.longitude, lang.tag) ?: return@launch
                val key = address.localityKey()
                if (key.isNotEmpty() && key != lastLocalityKey) {
                    lastLocalityKey = key
                    val text = speaker.speak(interrupt = false) { Messages.locality(address, it, includeCity = false) }
                    if (text.isNotBlank()) TrackingState.setAnnouncement(text)
                }
            } finally {
                geocoding = false
            }
        }
    }

    private fun stopTracking() {
        prefs.trackingWanted = false
        runCatching { client.removeLocationUpdates(callback) }
        TrackingState.setRunning(false)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        runCatching { client.removeLocationUpdates(callback) }
        TrackingState.setRunning(false)
        speaker.shutdown()
        locationThread.quitSafely()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun hasFineLocation() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun createChannel() {
        val channel = NotificationChannel(CHANNEL_ID, getString(R.string.notif_channel), NotificationManager.IMPORTANCE_LOW)
        channel.description = getString(R.string.notif_channel_description)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun buildNotification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, TrackingService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .addAction(0, getString(R.string.notif_stop), stop)
            .build()
    }

    private fun updateNotification(text: String, now: Long, force: Boolean) {
        if (text == lastNotificationText) return
        if (!force && now - lastNotificationAt < 5_000L) return
        lastNotificationText = text
        lastNotificationAt = now
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification(text))
    }

    companion object {
        private const val ACTION_START = "org.cue.nashikbus.action.START"
        private const val ACTION_STOP = "org.cue.nashikbus.action.STOP"
        private const val CHANNEL_ID = "bus_stop_alerts"
        private const val NOTIFICATION_ID = 0x4E42
        private const val FAR_METERS = 1_400.0
        private const val NEAR_METERS = 1_000.0

        fun start(context: Context) {
            val intent = Intent(context, TrackingService::class.java).setAction(ACTION_START)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            context.startService(Intent(context, TrackingService::class.java).setAction(ACTION_STOP))
        }
    }
}

