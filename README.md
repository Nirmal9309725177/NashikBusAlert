# Nashik Bus Alert 2.0

A small, TalkBack-friendly Android app that tracks your location in Nashik and speaks bus stop alerts
(Citilinc, NMC and MSRTC stops). Refactored from "Virtual Eyes 1.4.0": everything unrelated was removed.

## What was removed from Virtual Eyes
Camera / CameraX, ML Kit (face, object, text), document scanner, live vision, shopping finder, gesture surface,
AI provider API-key manager (Gemini / OpenAI / Anthropic), Keystore vault, Room + kapt, speech recognition,
`CAMERA` / `RECORD_AUDIO` permissions, the 2,400-line `MainActivity`, GTFS asset folder, ride tracker.
Dependencies went from 12 to 7; no annotation processor remains.

## Bus stop data: internet only, nothing hardcoded
`StopSync` downloads stops from the OpenStreetMap Overpass API (3x3 tiles over Nashik's bounding box
19.84-20.12 N, 73.66-73.96 E, with fail-over between three public mirrors):
`highway=bus_stop`, `public_transport=platform` + `bus=yes`, `amenity=bus_station`, plus bus-route relations
(for operator and route numbers). The project contains no stop list; on a fresh install the list is empty until
the first download succeeds.

A pin is accepted only if it:
- has a real `name` (generic names such as "bus stop", numbers-only or under 3 characters are rejected);
- is not disused / abandoned / `bus=no` / private, and not a railway-only platform;
- lies inside the Nashik bounding box;
- is not a duplicate (same name within 40 m; the pin with most operator/route data is kept).

Operator is classified from `operator` / `network` / `brand` tags and route relations into Citilinc, MSRTC, NMC or other.
A stop is flagged *verified* when it has operator data or belongs to a bus route. The checkbox
"Only stops with operator or route data" restricts announcements to verified stops.

The accepted list is saved in `files/nashik_stops_v2.json` as an offline backup. WorkManager refreshes it daily
(only when internet is available, and only if the list is older than 3 days) and the "Update" button forces a refresh.
If some tiles fail, earlier stops are kept and the sync retries automatically.

## Alerts
`StopDetector` (pure Kotlin, unit-tested):
- APPROACHING at <= 300 m, ARRIVING at <= 150 m (Haversine);
- PASSED once you travel more than 120 m past an announced stop while still moving - the third announcement;
- only stops ahead of the travel direction (GPS bearing, or heading derived from movement; +/-75 degrees);
- stops whose distance is growing are skipped; fixes worse than 80 m accuracy are ignored;
- cooldown: a stop is not repeated until you are >450 m away and 5 minutes have passed; same-name stops within 150 m count as one.

Current area / road is spoken when the area changes (Nominatim reverse geocoding, throttled to one request per
45 s and 200 m), and on demand with "Where am I?".

## Background
`TrackingService` is a `location` foreground service using `FusedLocationProviderClient`:
2 s high-accuracy updates when a stop is within ~1 km, 10 s balanced updates when none is near.
Permissions: FINE / COARSE / BACKGROUND location, FOREGROUND_SERVICE(_LOCATION), POST_NOTIFICATIONS, INTERNET
(+ ACCESS_NETWORK_STATE). Background location is requested once, after precise location, in a separate step as Android requires.

## Build
Open in Android Studio (JDK 17+), or run `./gradlew assembleDebug`
or push to GitHub - the included Actions workflow builds the debug APK and uploads it as an artifact.
