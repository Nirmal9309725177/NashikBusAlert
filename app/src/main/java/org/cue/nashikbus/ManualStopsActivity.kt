package org.cue.nashikbus

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.location.Location
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.cue.nashikbus.data.ManualStopStore
import org.cue.nashikbus.logic.AppLanguage
import java.util.Locale
import kotlin.math.roundToInt

/** Screen for adding, editing and managing user-created bus stops. */
class ManualStopsActivity : AppCompatActivity() {

    private lateinit var speaker: Speaker
    private lateinit var fusedLocationClient: FusedLocationProviderClient

    private lateinit var englishNameEdit: EditText
    private lateinit var marathiNameEdit: EditText
    private lateinit var routesEdit: EditText
    private lateinit var latitudeEdit: EditText
    private lateinit var longitudeEdit: EditText
    private lateinit var errorText: TextView
    private lateinit var statusText: TextView
    private lateinit var locationText: TextView
    private lateinit var listContainer: LinearLayout

    private lateinit var requestPermissionLauncher: ActivityResultLauncher<String>
    private var pendingLocationRequest = false
    private var editingId: String? = null
    private var entries: List<ManualStopStore.ManualEntry> = emptyList()

    private var proximityJob: Job? = null
    private var locationUpdatesActive = false
    private var latestLocation: Location? = null
    private val announcedStopIds = mutableSetOf<String>()

    private val locationCallback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            result.lastLocation?.let { latestLocation = it }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        speaker = Speaker(this, AppLanguage.defaultForDevice())
        fusedLocationClient = LocationServices.getFusedLocationProviderClient(this)

        requestPermissionLauncher =
            registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
                if (!granted) {
                    announce("Location permission denied. Please grant it to save your current location.")
                } else if (pendingLocationRequest) {
                    pendingLocationRequest = false
                    saveCurrentLocation()
                }
            }

        val scroll = ScrollView(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            contentDescription = "Manual stops screen"
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            val pad = dp(16)
            setPadding(pad, pad, pad, pad)
            contentDescription = "Manual stops form and saved entries"
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        }

        root.addView(TextView(this).apply {
            text = "Add Bus Stop / Bus Number"
            textSize = 22f
            contentDescription = text.toString()
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        })

        root.addView(TextView(this).apply {
            text = "Saved stops are kept in a separate file. Updating the bus stop list never deletes them. Normal alerts start at 300 m and arrival at 150 m; a 30 m warning is announced for your own saved stops."
            textSize = 14f
            contentDescription = text.toString()
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        })

        errorText = TextView(this).apply {
            textSize = 14f
            visibility = View.GONE
            contentDescription = ""
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        root.addView(errorText)

        statusText = TextView(this).apply {
            text = ""
            textSize = 14f
            contentDescription = "Status"
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        root.addView(statusText)

        englishNameEdit = labeledEditText(root, "English stop name (required)", "English stop name")
        marathiNameEdit = labeledEditText(root, "Marathi stop name (optional)", "Marathi stop name")
        routesEdit = labeledEditText(root, "Bus or route numbers, comma-separated (optional)", "Bus or route numbers")
        latitudeEdit = labeledEditText(root, "Latitude - optional, -90 to 90", "Latitude")
        longitudeEdit = labeledEditText(root, "Longitude - optional, -180 to 180", "Longitude")

        root.addView(Button(this).apply {
            text = "Save Current Location"
            contentDescription = "Save Current Location"
            minHeight = dp(56)
            isAllCaps = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
            setOnClickListener { onSaveCurrentLocationClicked() }
        })

        locationText = TextView(this).apply {
            text = "No location saved yet."
            textSize = 14f
            contentDescription = text.toString()
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        root.addView(locationText)

        root.addView(Button(this).apply {
            text = "Save stop"
            contentDescription = "Save stop"
            minHeight = dp(56)
            isAllCaps = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
            setOnClickListener { onSaveClicked() }
        })

        root.addView(TextView(this).apply {
            text = "Saved manual stops"
            textSize = 18f
            contentDescription = text.toString()
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(20) }
        })

        listContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            contentDescription = "List of saved manual stops"
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        root.addView(listContainer)

        scroll.addView(root)
        setContentView(scroll)
        refreshList()
    }

    private fun labeledEditText(parent: LinearLayout, label: String, description: String): EditText {
        parent.addView(TextView(this).apply {
            text = label
            textSize = 16f
            contentDescription = label
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        })
        return EditText(this).apply {
            contentDescription = description
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            minHeight = dp(56)
            inputType = android.text.InputType.TYPE_CLASS_TEXT
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
        }.also { parent.addView(it) }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    private fun announce(message: String) {
        statusText.text = message
        statusText.contentDescription = message
        speaker.speak { message }
    }

    private fun showError(message: String) {
        errorText.text = message
        errorText.contentDescription = message
        errorText.visibility = View.VISIBLE
        speaker.speak { message }
    }

    private fun clearError() {
        errorText.text = ""
        errorText.contentDescription = ""
        errorText.visibility = View.GONE
    }

    private fun onSaveCurrentLocationClicked() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            saveCurrentLocation()
        } else {
            pendingLocationRequest = true
            requestPermissionLauncher.launch(Manifest.permission.ACCESS_FINE_LOCATION)
        }
    }

    @SuppressLint("MissingPermission")
    private fun saveCurrentLocation() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            announce("Location permission is not granted.")
            return
        }
        val tokenSource = CancellationTokenSource()
        try {
            fusedLocationClient.getCurrentLocation(
                Priority.PRIORITY_HIGH_ACCURACY,
                tokenSource.token
            ).addOnSuccessListener { location ->
                if (location != null) applyLocation(location) else useLastLocation()
            }.addOnFailureListener { useLastLocation() }
        } catch (securityException: SecurityException) {
            announce("Location access was denied by the system.")
        }
    }

    @SuppressLint("MissingPermission")
    private fun useLastLocation() {
        fusedLocationClient.lastLocation
            .addOnSuccessListener { last ->
                if (last != null) applyLocation(last)
                else announce("Could not determine current location. Please enter coordinates manually.")
            }
            .addOnFailureListener {
                announce("Could not determine current location. Please enter coordinates manually.")
            }
    }

    private fun applyLocation(location: Location) {
        val lat = location.latitude
        val lon = location.longitude
        latitudeEdit.setText(String.format(Locale.US, "%.4f", lat))
        longitudeEdit.setText(String.format(Locale.US, "%.4f", lon))
        val accuracy = if (location.hasAccuracy()) location.accuracy.roundToInt() else 0
        val message = String.format(Locale.US, "Location saved: %.4f, %.4f (±%d m)", lat, lon, accuracy)
        locationText.text = message
        locationText.contentDescription = message
        announce(message)
    }

    private fun onSaveClicked() {
        clearError()
        val name = englishNameEdit.text?.toString()?.trim().orEmpty()
        if (name.isEmpty()) {
            showError("English stop name is required.")
            return
        }
        val nameMr = marathiNameEdit.text?.toString()?.trim().orEmpty()
        val routes = ManualStopStore.parseRoutes(routesEdit.text?.toString().orEmpty())
        val lat = latitudeEdit.text?.toString()?.trim().orEmpty().toDoubleOrNull()
        val lon = longitudeEdit.text?.toString()?.trim().orEmpty().toDoubleOrNull()
        if (lat == null || lon == null || lat !in -90.0..90.0 || lon !in -180.0..180.0) {
            showError("Please tap Save Current Location or enter valid latitude and longitude.")
            return
        }
        val entry = ManualStopStore.ManualEntry(
            id = editingId ?: ManualStopStore.newId(),
            name = name,
            nameMr = nameMr,
            lat = lat,
            lon = lon,
            routes = routes,
            accuracyMeters = parseAccuracy(locationText.text?.toString().orEmpty())
        )
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) { ManualStopStore.upsert(this@ManualStopsActivity, entry) }
            if (ok) {
                editingId = null
                clearForm()
                refreshList()
                announce("Stop saved: $name")
            } else {
                announce("Could not save stop: $name. Please try again.")
            }
        }
    }

    private fun parseAccuracy(raw: String): Float? {
        val start = raw.indexOf('±')
        if (start < 0) return null
        val end = raw.indexOf(' ', start + 1)
        val number = if (end > start) raw.substring(start + 1, end) else raw.substring(start + 1)
        return number.toFloatOrNull()
    }

    private fun clearForm() {
        englishNameEdit.setText("")
        marathiNameEdit.setText("")
        routesEdit.setText("")
        latitudeEdit.setText("")
        longitudeEdit.setText("")
        locationText.text = "No location saved yet."
        locationText.contentDescription = locationText.text.toString()
        clearError()
    }

    private fun refreshList() {
        lifecycleScope.launch {
            entries = withContext(Dispatchers.IO) { ManualStopStore.load(this@ManualStopsActivity).entries }
            renderList()
        }
    }

    private fun renderList() {
        listContainer.removeAllViews()
        if (entries.isEmpty()) {
            listContainer.addView(TextView(this).apply {
                text = "No manual stops saved yet."
                contentDescription = text.toString()
                textSize = 14f
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            })
            return
        }
        for (entry in entries) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                val pad = dp(12)
                setPadding(pad, pad, pad, pad)
                contentDescription = "Manual stop ${entry.name}"
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(8) }
            }
            val displayMarathi = entry.nameMr.ifBlank { entry.name }
            val routesText = if (entry.routes.isEmpty()) "No routes" else entry.routes.joinToString(", ")
            val accuracyText = entry.accuracyMeters?.let { "±${it.roundToInt()} m" } ?: "accuracy unknown"
            val latLabel = String.format(Locale.US, "%.4f", entry.lat)
            val lonLabel = String.format(Locale.US, "%.4f", entry.lon)
            card.addView(TextView(this).apply {
                text = "${entry.name}\n$displayMarathi\nRoutes: $routesText\n" +
                    "Coordinates: $latLabel, $lonLabel ($accuracyText)"
                contentDescription = text.toString()
                textSize = 15f
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            })
            val buttons = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(8) }
            }
            buttons.addView(Button(this).apply {
                text = "Edit"
                contentDescription = "Edit ${entry.name}"
                minHeight = dp(56)
                isAllCaps = false
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener { loadForEdit(entry) }
            })
            buttons.addView(Button(this).apply {
                text = "Delete"
                contentDescription = "Delete ${entry.name}"
                minHeight = dp(56)
                isAllCaps = false
                layoutParams = LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                ).apply { marginStart = dp(8) }
                setOnClickListener { confirmDelete(entry) }
            })
            card.addView(buttons)
            listContainer.addView(card)
        }
    }

    private fun loadForEdit(entry: ManualStopStore.ManualEntry) {
        editingId = entry.id
        englishNameEdit.setText(entry.name)
        marathiNameEdit.setText(entry.nameMr)
        routesEdit.setText(entry.routes.joinToString(", "))
        latitudeEdit.setText(String.format(Locale.US, "%.4f", entry.lat))
        longitudeEdit.setText(String.format(Locale.US, "%.4f", entry.lon))
        announce("Editing ${entry.name}")
    }

    private fun confirmDelete(entry: ManualStopStore.ManualEntry) {
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Delete stop")
            .setMessage("Delete ${entry.name}?")
            .setPositiveButton("Delete") { dialog, _ ->
                lifecycleScope.launch {
                    val ok = withContext(Dispatchers.IO) {
                        ManualStopStore.delete(this@ManualStopsActivity, entry.id)
                    }
                    if (ok) {
                        if (editingId == entry.id) {
                            editingId = null
                            clearForm()
                        }
                        refreshList()
                        announce("Deleted ${entry.name}")
                    } else {
                        announce("Could not delete ${entry.name}. Please try again.")
                    }
                }
                dialog.dismiss()
            }
            .setNegativeButton("Cancel") { dialog, _ -> dialog.dismiss() }
            .show()
    }

    override fun onResume() {
        super.onResume()
        startProximityMonitoring()
    }

    override fun onPause() {
        stopProximityMonitoring()
        super.onPause()
    }

    @SuppressLint("MissingPermission")
    private fun startProximityMonitoring() {
        stopProximityMonitoring()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) !=
            PackageManager.PERMISSION_GRANTED
        ) return
        val request = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 5_000L).build()
        try {
            fusedLocationClient.requestLocationUpdates(request, locationCallback, Looper.getMainLooper())
            locationUpdatesActive = true
        } catch (securityException: SecurityException) {
            locationUpdatesActive = false
            return
        }
        proximityJob = lifecycleScope.launch {
            while (isActive) {
                checkProximity()
                delay(5_000L)
            }
        }
    }

    private fun stopProximityMonitoring() {
        proximityJob?.cancel()
        proximityJob = null
        if (locationUpdatesActive) {
            try {
                fusedLocationClient.removeLocationUpdates(locationCallback)
            } catch (ignored: SecurityException) {
            }
            locationUpdatesActive = false
        }
        latestLocation = null
        announcedStopIds.clear()
    }

    private fun checkProximity() {
        val location = latestLocation ?: return
        for (entry in entries) {
            val results = FloatArray(1)
            Location.distanceBetween(
                location.latitude, location.longitude, entry.lat, entry.lon, results
            )
            val distance = results[0]
            val displayName = entry.nameMr.ifBlank { entry.name }
            if (distance <= 30f) {
                if (announcedStopIds.add(entry.id)) {
                    announce("You are within 30 metres of $displayName")
                }
            } else if (distance >= 50f) {
                announcedStopIds.remove(entry.id)
            }
        }
    }
}
