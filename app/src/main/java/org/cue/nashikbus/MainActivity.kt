package org.cue.nashikbus

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.cue.nashikbus.data.Agency
import org.cue.nashikbus.data.GeocodeClient
import org.cue.nashikbus.data.Prefs
import org.cue.nashikbus.data.StopStore
import org.cue.nashikbus.data.SyncProgress
import org.cue.nashikbus.data.SyncResult
import org.cue.nashikbus.data.SyncState
import org.cue.nashikbus.data.SyncWorker
import org.cue.nashikbus.logic.Messages
import org.cue.nashikbus.logic.NearestFinder
import org.cue.nashikbus.service.Speaker
import org.cue.nashikbus.service.TrackingService
import org.cue.nashikbus.service.TrackingState
import java.text.DateFormat
import java.util.Date

/** The only screen: big, labeled buttons that work with TalkBack, plus spoken feedback. */
class MainActivity : ComponentActivity() {

    private lateinit var prefs: Prefs
    private lateinit var speaker: Speaker
    private lateinit var fused: FusedLocationProviderClient

    private lateinit var statusText: TextView
    private lateinit var toggleButton: Button
    private lateinit var languageButton: Button
    private lateinit var stopsInfo: TextView

    private var pendingAction: (() -> Unit)? = null
    private var afterBackground: (() -> Unit)? = null
    private var syncLine = ""
    private var userRequestedSync = false
    private var lastSyncResult = SyncResult.NONE

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            val action = pendingAction
            pendingAction = null
            if (hasFineLocation()) action?.invoke() else showPermissionDialog()
        }

    private val backgroundLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            val next = afterBackground
            afterBackground = null
            next?.invoke()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        prefs = Prefs(this)
        speaker = Speaker(this, prefs.language)
        fused = LocationServices.getFusedLocationProviderClient(this)

        val root = findViewById<View>(R.id.root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }

        ViewCompat.setAccessibilityHeading(findViewById<TextView>(R.id.title), true)
        statusText = findViewById(R.id.statusText)
        toggleButton = findViewById(R.id.toggleButton)
        languageButton = findViewById(R.id.languageButton)
        stopsInfo = findViewById(R.id.stopsInfo)

        toggleButton.setOnClickListener { onToggle() }
        findViewById<Button>(R.id.whereButton).setOnClickListener { report(includeAddress = true) }
        findViewById<Button>(R.id.nearestButton).setOnClickListener { report(includeAddress = false) }
        findViewById<Button>(R.id.syncButton).setOnClickListener { onSyncClicked() }
        languageButton.setOnClickListener { onLanguageClicked() }

        findViewById<CheckBox>(R.id.localityCheck).apply {
            isChecked = prefs.announceLocality
            setOnCheckedChangeListener { _, checked -> prefs.announceLocality = checked }
        }
        findViewById<CheckBox>(R.id.verifiedCheck).apply {
            isChecked = prefs.verifiedOnly
            setOnCheckedChangeListener { _, checked -> prefs.verifiedOnly = checked }
        }
        renderLanguage()

        // Keep the offline list fresh: daily check whenever the phone is online.
        SyncWorker.schedulePeriodic(this)
        lifecycleScope.launch {
            // First launch: load the bundled offline baseline into the store.
            withContext(Dispatchers.IO) { StopStore.ensureBundled(applicationContext) }
            val empty = withContext(Dispatchers.IO) { StopStore.load(applicationContext).stops.isEmpty() }
            if (empty) {
                SyncWorker.syncNow(this@MainActivity, force = false)
                if (!isOnline()) syncLine = getString(R.string.sync_waiting)
            }
            refreshStopsInfo()
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { TrackingState.running.collect { renderStatus() } }
                launch { TrackingState.lastAnnouncement.collect { renderStatus() } }
                launch { StopStore.updates.collect { refreshStopsInfo() } }
                launch { SyncState.progress.collect { onSyncProgress(it) } }
            }
        }
    }

    override fun onDestroy() {
        speaker.shutdown()
        super.onDestroy()
    }

    // ---- rendering

    private fun renderStatus() {
        val running = TrackingState.running.value
        toggleButton.setText(if (running) R.string.btn_stop else R.string.btn_start)
        val announcement = TrackingState.lastAnnouncement.value
        statusText.text = when {
            !running -> getString(R.string.status_idle)
            announcement.isNotBlank() -> announcement
            else -> getString(R.string.status_running)
        }
    }

    private fun renderLanguage() {
        languageButton.text = getString(R.string.btn_language, prefs.language.nativeName)
    }

    private fun refreshStopsInfo() {
        lifecycleScope.launch {
            val snapshot = withContext(Dispatchers.IO) { StopStore.load(applicationContext) }
            val info = if (snapshot.stops.isEmpty()) {
                getString(R.string.stops_none)
            } else {
                val updated = if (snapshot.updatedAt > 0) {
                    DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(snapshot.updatedAt))
                } else getString(R.string.never)
                getString(
                    R.string.stops_info,
                    snapshot.stops.size,
                    snapshot.stops.count { it.agency == Agency.CITILINC },
                    updated
                )
            }
            stopsInfo.text = listOf(syncLine, info).filter { it.isNotBlank() }.joinToString("\n")
        }
    }

    private fun onSyncProgress(p: SyncProgress) {
        if (p.running) {
            syncLine = if (p.total <= 1) {
                getString(R.string.sync_progress_single)
            } else {
                getString(R.string.sync_progress, p.done, p.total)
            }
        } else {
            syncLine = when (p.result) {
                SyncResult.OK -> getString(R.string.sync_ok, p.count)
                SyncResult.PARTIAL -> getString(R.string.sync_partial, p.count)
                // Exact diagnostic when the fetch failed, instead of a silent restart.
                SyncResult.FAILED -> if (p.error.isNotBlank())
                    getString(R.string.sync_failed_detail, p.error)
                else getString(R.string.sync_failed)
                SyncResult.NONE -> syncLine
            }
            if (userRequestedSync && p.result != SyncResult.NONE && p.result != lastSyncResult) {
                userRequestedSync = false
                val line = syncLine
                speaker.speak { line }
            }
            lastSyncResult = p.result
        }
        refreshStopsInfo()
    }

    // ---- button actions

    private fun onToggle() {
        if (TrackingState.running.value) {
            TrackingService.stop(this)
            speaker.speak { Messages.trackingOff(it) }
        } else {
            requireFineLocation {
                if (!isLocationEnabled()) {
                    showLocationOffDialog()
                } else {
                    askBackgroundThen { TrackingService.start(this) }
                }
            }
        }
    }

    private fun onSyncClicked() {
        userRequestedSync = true
        lastSyncResult = SyncResult.NONE
        SyncWorker.syncNow(this, force = true)
        val message = getString(if (isOnline()) R.string.sync_started else R.string.sync_waiting)
        syncLine = message
        refreshStopsInfo()
        speaker.speak { message }
    }

    private fun onLanguageClicked() {
        val next = prefs.language.next()
        prefs.language = next
        speaker.setPreferredLanguage(next)
        renderLanguage()
        speaker.speak { Messages.languageSample(it) }
    }

    /** "Where am I?" (address + nearest stop) or just the nearest stop. */
    private fun report(includeAddress: Boolean) = requireFineLocation {
        lifecycleScope.launch {
            statusText.text = getString(R.string.finding_location)
            val location = currentLocation()
            if (location == null) {
                statusText.text = speaker.speak { Messages.noLocation(it) }
                return@launch
            }
            val stops = withContext(Dispatchers.IO) { StopStore.load(applicationContext).stops }
            val nearest = withContext(Dispatchers.Default) {
                NearestFinder.find(stops, location.latitude, location.longitude)
            }
            val address = if (includeAddress) {
                withContext(Dispatchers.IO) {
                    GeocodeClient.reverse(location.latitude, location.longitude, prefs.language.tag)
                }
            } else null
            statusText.text = speaker.speak { lang ->
                when {
                    includeAddress -> Messages.whereAmI(address, nearest, lang)
                    nearest != null -> Messages.nearestStop(nearest, lang)
                    else -> Messages.noStops(lang)
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun currentLocation(): Location? {
        val token = CancellationTokenSource()
        val fresh = withTimeoutOrNull(15_000L) {
            runCatching { fused.getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, token.token).await() }.getOrNull()
        }
        token.cancel()
        if (fresh != null) return fresh
        return runCatching { fused.lastLocation.await() }.getOrNull()
    }

    // ---- permissions

    private fun hasFineLocation() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun hasBackgroundLocation() =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun hasNotificationPermission() =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    /** Runs [action] once precise location is granted, asking first if needed. */
    private fun requireFineLocation(action: () -> Unit) {
        if (hasFineLocation()) {
            action()
            return
        }
        pendingAction = action
        val permissions = arrayListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
        if (!hasNotificationPermission()) permissions.add(Manifest.permission.POST_NOTIFICATIONS)
        permissionLauncher.launch(permissions.toTypedArray())
    }

    /** Android asks for "Allow all the time" separately, after the normal location permission. */
    private fun askBackgroundThen(next: () -> Unit) {
        if (hasBackgroundLocation() || prefs.askedBackgroundLocation) {
            next()
            return
        }
        prefs.askedBackgroundLocation = true
        AlertDialog.Builder(this)
            .setTitle(R.string.bg_title)
            .setMessage(R.string.bg_message)
            .setPositiveButton(R.string.bg_continue) { _, _ ->
                afterBackground = next
                backgroundLauncher.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
            }
            .setNegativeButton(R.string.bg_skip) { _, _ -> next() }
            .setOnCancelListener { next() }
            .show()
    }

    private fun isLocationEnabled(): Boolean {
        val manager = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        return LocationManagerCompat.isLocationEnabled(manager)
    }

    private fun isOnline(): Boolean {
        val manager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = manager.getNetworkCapabilities(manager.activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun showPermissionDialog() {
        speaker.speak { getString(R.string.perm_precise) }
        AlertDialog.Builder(this)
            .setTitle(R.string.perm_title)
            .setMessage(R.string.perm_precise)
            .setPositiveButton(R.string.perm_settings) { _, _ ->
                startActivity(
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", packageName, null)
                    )
                )
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showLocationOffDialog() {
        speaker.speak { getString(R.string.loc_off_message) }
        AlertDialog.Builder(this)
            .setTitle(R.string.loc_off_title)
            .setMessage(R.string.loc_off_message)
            .setPositiveButton(R.string.perm_settings) { _, _ ->
                startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }
}