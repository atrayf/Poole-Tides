# Actual Tides UK (formerly Poole Tides)

Android app showing tide curves for Poole Quay, in metres above Poole chart datum, UK local time:

1. **Observed**: Environment Agency tide gauge 44232 "POOLE RNLI" beside Poole Quay. It reads every 15 minutes in m AOD, and the app adds 1.32 m to get chart datum. The nominal figure is 1.40 m, but 1.32 m is the offset the old Lilliput app calibrated against WorldTides.
2. **Poole Tides model**: harmonic constituents fitted to the gauge record, plus a meteorological surge correction driven by Bournemouth Airport pressure and wind.
3. **WorldTides** (optional): only if the user enters their own WorldTides key in Settings, a third curve shows WorldTides v3 continuous heights (Poole Town Quay, chart datum). This is the source the old Lilliput widget used. It is paid by credits, so a fetch is reused for 12 hours. With no key the app shows the gauge and the model only.

UKHO (ADMIRALTY UK Tidal API) data was removed in v0.15.0: the UKHO said its free Discovery tier may not be used in a public app, even with keys entered by users. Phones upgrading from an older version have their saved UKHO key and data deleted on first start.

## Data used for the model

| Input | Source | Period |
|---|---|---|
| Poole Quay water level | EA export of gauge 44232 supplied by Andrew (`hist/`, Unchecked/Good rows only) | Nov 2009 – Mar 2025 |
| Poole Quay water level | EA flood-monitoring daily archive (`environment.data.gov.uk/flood-monitoring/archive`), Open Government Licence | Oct 2025 – now (rolling ~12 months) |
| Pressure (MSLP), wind speed/direction | NOAA GHCN-hourly station UKI0000EGHH (Bournemouth Airport, WMO 03862) | 1953 to now |

**Parkstone Yacht Club wind:** I couldn't find a public archive of their station's readings, so the model uses Bournemouth Airport wind. If PYC (or Poole Harbour Commissioners) can export their logged history, it can replace or supplement the airport wind in `fit_model.py`.

**Gauge QC:** rows flagged Suspect or Missing are dropped, along with readings outside −1.4 to +2.0 m AOD (instrument faults, e.g. −3.4 / +5.9 m in 2013–14) and spikes more than 0.3 m from a 2-hour rolling median. The gauge bottoms out at about −1.00 m AOD, so readings at or below −0.99 m AOD are dropped too, rather than letting clipped low waters pull the fit up. There is a gap from mid-March to late October 2025 between the two sources.

**Accuracy (out of sample).** Harmonics and surge were fitted on 2009–2023 only and scored on Jan 2024 – Nov 2026 (19,063 hours):

| | Hourly RMSE | Daily-max (HW height) RMSE |
|---|---|---|
| Harmonics only | 17.2 cm | 17.7 cm |
| Harmonics + Bournemouth pressure/wind | **11.1 cm** | **11.6 cm** |

The fitted pressure response is −0.97 cm/hPa, close to the theoretical inverse-barometer −1.0 cm/hPa. The gauge's mean level rises about 11 mm/year over the record, and that trend is included in the predictions. See `model/validation_out_of_sample.png`.

## Model (`model/fit_model.py`)

1. QC the 15-minute gauge data: remove spikes more than 0.5 m from a 2-hour rolling median. Then average to hourly.
2. Harmonic analysis with UTide: OLS, nodal corrections, automatic constituent selection by the Rayleigh criterion. Poole's double high waters need the shallow-water constituents (M4, MS4, M6 and others), and UTide includes them.
3. Residual = observed − harmonic. Regress the residual on:
   * pressure anomaly (MSLP − 1013.25 hPa), and
   * quadratic wind stress components (wind toward east × speed, wind toward north × speed),
   
   each as a trailing 6-hour mean at lags 0, 3, 6, 12 and 24 hours.
4. Validate: fit the surge coefficients on the first 75% of the record and test on the last 25%. The results are written to `surge_model.json`.
5. Write a precomputed 10-minute astronomical prediction table for 2026–2028 (`poole_astro_10min.bin`), which the app ships as an asset.

In the app, the surge term uses Open-Meteo's free hourly pressure and wind for Bournemouth Airport: the past 3 days and a 7-day forecast. Outside that window the model curve is astronomical only.

## Other UK gauges (`model/fit_gauges.py`)

Tap the gauge name at the top of the screen to pick another gauge, from a list (with search
and starred Favourites) or a map (OpenStreetMap with OpenSeaMap seamarks, like the flow
page and the weather place picker): 71 tide gauges round the UK from the EA feed, which
carries the whole National Tide Gauge Network (Scotland, Wales, Northern Ireland, Isle of Man)
as well as England's local gauges. For each one the app shows the EA readings,
a harmonic prediction (UTide fit to a year of the EA daily archive, Dec 2025 to Dec 2026, no
weather), and WorldTides at the gauge's position if the user has a key.

- Chart datum: the National Tide Gauge Network gauges (St Mary's, Newlyn, Devonport,
  Weymouth, Bournemouth, Portsmouth, Newhaven, Dover) have an EA measure in metres above
  chart datum, so the offset is exact; Southampton uses the NTSLF published value. Elsewhere
  it is estimated as the fitted LAT plus the gap between published datum and fitted LAT at
  the network gauges either side (0 to 0.4 m), so it may be out by 10 to 20 cm.
- Gauges that dry out at low water (Kingsbridge, Teignmouth, Exmouth, West Bay, Beaulieu,
  Eling) have their bed-level readings masked in the fit and in the app.
- Left out: Ryde, Langstone, Stornoway, Mumbles, Minehead (no archive data), Avonmouth
  (fits badly), Queenborough and Padstow (drying creeks), Chiswell (Chesil beach, its readings
  fit badly), river gauges (Wareham, Lewes, Newport IoW).
- The app does not ship a table per gauge: `harmonic_args.bin` holds each constituent's
  nodal factor and astronomical argument for every day 2026 to 2031, shared by all gauges,
  and `gauges.json` holds each gauge's amplitudes and phases (`Gauges.kt` sums them). The
  script checks this against UTide itself (under 1 mm) and writes `gauges_expected.csv` for
  the Kotlin unit test. Fit statistics are in `model/gauges_report.json`.

## Building

```
cd android
echo "sdk.dir=/path/to/android-sdk" > local.properties
./gradlew assembleRelease testReleaseUnitTest
```

The release APK is signed with the debug key so it can be sideloaded. Use a proper key before publishing to Play.

To refresh the model, run `python3 model/fit_model.py <data-dir> <out-dir>`. Then copy `poole_astro_10min.bin` and `surge_model.json` into `android/app/src/main/assets/`, and the `test_fixtures/*` files into `android/app/src/test/resources/`.

## Watch app (Wear OS)

`android/wear` is the watch version: height now (gauge if it read within 45 minutes, else the
model), rising or falling, a curve from 3 hours ago to 21 hours ahead, the next high and low
waters, a gauge list (Poole Quay, then every gauge by region), and a "Tide now" tile.

It has no model code of its own. At build time it takes `TideModel.kt`, `Gauges.kt`, `Store.kt`
and `Sources.kt` from the phone app, with the model data in `assets`, so the watch predicts
exactly what the phone does. It runs on its own (standalone), fetching gauge readings over the
watch's connection. Same application id and signing key as the phone app; watch version codes
start at 100001.

```
cd android
./gradlew :wear:assembleRelease    # wear/build/outputs/apk/release/wear-release.apk
adb -s <watch> install -r wear/build/outputs/apk/release/wear-release.apk
```
