"""Harmonic predictions for other UK tide gauges (Poole has its own fit_model.py).

Usage: python3 fit_gauges.py <ea-dir> <out-dir>

<ea-dir> holds EA flood-monitoring daily archive lines (dateTime,measure,value),
one file per day, e.g. from
  curl .../flood-monitoring/archive/readings-YYYY-MM-DD.csv | grep tidal_level
The archive keeps about a year.

For each gauge in GAUGES:
1. QC the 15-minute record (physical bounds, spikes, flat-lined stretches) and mask a
   drying floor: a gauge that bottoms out at low water shows a pile of readings at
   its lowest level, and those lows are dropped rather than fitted.
2. UTide fit on the hourly means (no trend: a year can't separate it from Sa).
3. Chart datum: where the EA also publishes the gauge in metres above chart datum
   (the National Tide Gauge Network "m" measures), the offset is the median of the
   two; otherwise Lowest Astronomical Tide from a 19-year prediction, rounded down
   to 0.1 m as UKHO does.

The app does not ship a table per gauge. It gets one shared table of nodal
corrections and astronomical arguments (harmonic_args.bin: for each day, each
constituent's f and V+u at 00:00 UTC) and each gauge's amplitudes and phases
(gauges.json), and sums the constituents itself (Gauges.kt). Adding a gauge then
costs a few hundred bytes.
"""
import glob, json, sys, os
import numpy as np, pandas as pd, utide
from utide.harmonics import FUV
from utide._ut_constants import ut_constants
from utide._time_conversion import _normalize_time

EA, OUT = sys.argv[1], sys.argv[2]
os.makedirs(OUT, exist_ok=True)
EPOCH = "1970-01-01"
REF_LAT = 51.0                       # latitude for the shared nodal table (effect is < 1 mm)
TABLE_FROM, TABLE_YEARS = pd.Timestamp("2026-01-01", tz="UTC"), 6
ROOT = "http://environment.data.gov.uk/flood-monitoring/id/measures/"

# id, name shown in the app, level measure (m AOD), optional chart-datum measure, lat, lon, region.
# Listed clockwise round Great Britain from the Isles of Scilly; the app keeps this order.
GAUGES = [
    ("E72339", "St Mary's, Scilly", "E72339-level-tidal_level-Mean-15_min-mAOD", "E72324-level-tidal_level-Mean-15_min-m", 49.9179, -6.3172, "South coast"),
    ("E72239", "Newlyn", "E72239-level-tidal_level-Mean-15_min-mAOD", "E72224-level-tidal_level-Mean-15_min-m", 50.1030, -5.5428, "South coast"),
    ("48184", "Fowey", "48184-level-tidal_level-i-15_min-mAOD", None, 50.3361, -4.6336, "South coast"),
    ("E72139", "Plymouth (Devonport)", "E72139-level-tidal_level-Mean-15_min-mAOD", "E72124-level-tidal_level-Mean-15_min-m", 50.3684, -4.1852, "South coast"),
    ("46163", "Salcombe", "46163-level-tidal_level-i-15_min-mAOD", None, 50.2355, -3.7676, "South coast"),
    ("46164", "Kingsbridge", "46164-level-tidal_level-i-15_min-mAOD", None, 50.2770, -3.7723, "South coast"),
    ("46154", "Dartmouth", "46154-level-tidal_level-i-15_min-mAOD", None, 50.3512, -3.5772, "South coast"),
    ("TORQ", "Torquay", "TORQ-level-tidal_level-i-15_min-mAOD", None, 50.4582, -3.5251, "South coast"),
    ("46121", "Teignmouth", "46121-level-tidal_level-i-15_min-mAOD", None, 50.5443, -3.4991, "South coast"),
    ("45127", "Exmouth", "45127-level-tidal_level-i-15_min-mAOD", None, 50.6168, -3.4242, "South coast"),
    ("44105", "West Bay", "44105-level-tidal_level-i-15_min-mAOD", None, 50.7116, -2.7628, "South coast"),
    ("E72039", "Weymouth", "E72039-level-tidal_level-Mean-15_min-mAOD", "E72024-level-tidal_level-Mean-15_min-m", 50.6085, -2.4479, "South coast"),
    ("44106", "Portland", "44106-level-tidal_level-i-15_min-mAOD", None, 50.5699, -2.4410, "South coast"),
    ("E71939", "Bournemouth", "E71939-level-tidal_level-Mean-15_min-mAOD", "E71924-level-tidal_level-Mean-15_min-m", 50.7143, -1.8749, "South coast"),
    ("43106", "Christchurch", "43106-level-tidal_level-i-15_min-mAOD", None, 50.7303, -1.7734, "South coast"),
    ("E14521", "Lymington", "E14521-level-tidal_level-i-15_min-mAOD", None, 50.7636, -1.5377, "South coast"),
    ("E14980", "Yarmouth, IoW", "E14980-level-tidal_level-i-15_min-mAOD", None, 50.7053, -1.5030, "South coast"),
    ("E14330", "Beaulieu", "E14330-level-tidal_level-i-15_min-mAOD", None, 50.8190, -1.4508, "South coast"),
    ("E14111", "Eling", "E14111-level-tidal_level-i-15_min-mAOD", None, 50.9110, -1.4820, "South coast"),
    ("E12660", "Southampton (Woolston)", "E12660-level-tidal_level-i-15_min-mAOD", None, 50.8901, -1.3880, "South coast"),
    ("E12672", "Hamble", "E12672-level-tidal_level-i-15_min-mAOD", None, 50.8487, -1.3073, "South coast"),
    ("E15040", "Cowes", "E15040-level-tidal_level-i-15_min-mAOD", None, 50.7633, -1.2967, "South coast"),
    ("E71839", "Portsmouth", "E71839-level-tidal_level-Mean-15_min-mAOD", "E71824-level-tidal_level-Mean-15_min-m", 50.8023, -1.1112, "South coast"),
    ("E14993", "Bembridge", "E14993-level-tidal_level-i-15_min-mAOD", None, 50.6936, -1.1080, "South coast"),
    ("E8980", "Shoreham", "E8980-level-tidal_level-i-15_min-mAOD", None, 50.8288, -0.2488, "South coast"),
    ("E71739", "Newhaven", "E71739-level-tidal_level-Mean-15_min-mAOD", "E71724-level-tidal_level-Mean-15_min-m", 50.7818, 0.0570, "South coast"),
    ("E7290", "Pevensey", "E7290-level-tidal_level-i-15_min-mAOD", None, 50.8147, 0.3571, "South coast"),
    ("E6415", "Rye Harbour", "E6415-level-tidal_level-i-15_min-mAOD", None, 50.9474, 0.7348, "South coast"),
    ("E71639", "Dover", "E71639-level-tidal_level-Mean-15_min-mAOD", "E71624-level-tidal_level-Mean-15_min-m", 51.1144, 1.3226, "South coast"),
    ("E71539", "Sheerness", "E71539-level-tidal_level-Mean-15_min-mAOD", "E71524-level-tidal_level-Mean-15_min-m", 51.4456, 0.7434, "Thames and Kent"),
    ("0019", "Southend", "0019-level-tidal_level-i-15_min-mAOD", None, 51.5145, 0.7233, "Thames and Kent"),
    ("0020", "Tilbury", "0020-level-tidal_level-i-15_min-mAOD", None, 51.4567, 0.3350, "Thames and Kent"),
    ("0007", "London (Tower Pier)", "0007-level-tidal_level-i-15_min-mAOD", None, 51.5068, -0.0787, "Thames and Kent"),
    ("E71439", "Harwich", "E71439-level-tidal_level-Mean-15_min-mAOD", "E71424-level-tidal_level-Mean-15_min-m", 51.9480, 1.2921, "East of England"),
    ("E24861", "Clacton Pier", "E24861-level-tidal_level-i-15_min-mAOD", None, 51.7848, 1.1570, "East of England"),
    ("E24826", "Orford Ness", "E24826-level-tidal_level-i-15_min-mAOD", None, 52.0895, 1.5407, "East of England"),
    ("E42196", "Southwold", "E42196-level-tidal_level-i-15_min-mAOD", None, 52.3158, 1.6701, "East of England"),
    ("E70039", "Lowestoft", "E70039-level-tidal_level-Mean-15_min-mAOD", "E70024-level-tidal_level-Mean-15_min-m", 52.4731, 1.7501, "East of England"),
    ("E41137", "Great Yarmouth", "E41137-level-tidal_level-i-15_min-mAOD", None, 52.5719, 1.7384, "East of England"),
    ("E71239", "Cromer", "E71239-level-tidal_level-Mean-15_min-mAOD", "E71224-level-tidal_level-Mean-15_min-m", 52.9343, 1.3016, "East of England"),
    ("L3370", "Spurn Point", "L3370-level-tidal_level-i-15_min-mAOD", None, 53.5779, 0.1070, "North East England"),
    ("E71139", "Immingham", "E71139-level-tidal_level-Mean-15_min-mAOD", "E71124-level-tidal_level-Mean-15_min-m", 53.6302, -0.1874, "North East England"),
    ("E71039", "Whitby", "E71039-level-tidal_level-Mean-15_min-mAOD", "E71024-level-tidal_level-Mean-15_min-m", 54.4900, -0.6146, "North East England"),
    ("L3901", "Tees Dock", "L3901-level-tidal_level-i-15_min-mAOD", None, 54.6038, -1.1608, "North East England"),
    ("E70939", "North Shields", "E70939-level-tidal_level-Mean-15_min-mAOD", "E70924-level-tidal_level-Mean-15_min-m", 55.0074, -1.4398, "North East England"),
    ("022999", "Blyth", "022999-level-tidal_level-i-15_min-mAOD", None, 55.1286, -1.4950, "North East England"),
    ("021999", "Berwick", "021999-level-tidal_level-i-15_min-mAOD", None, 55.7671, -2.0051, "North East England"),
    ("E70839", "Leith", "E70839-level-tidal_level-Mean-15_min-mAOD", "E70824-level-tidal_level-Mean-15_min-m", 55.9898, -3.1817, "Scotland"),
    ("E70739", "Aberdeen", "E70739-level-tidal_level-Mean-15_min-mAOD", "E70724-level-tidal_level-Mean-15_min-m", 57.1441, -2.0801, "Scotland"),
    ("E70639", "Wick", "E70639-level-tidal_level-Mean-15_min-mAOD", "E70624-level-tidal_level-Mean-15_min-m", 58.4410, -3.0863, "Scotland"),
    ("E74439", "Lerwick, Shetland", "E74439-level-tidal_level-Mean-15_min-mAOD", "E74424-level-tidal_level-Mean-15_min-m", 60.1540, -1.1403, "Scotland"),
    ("E70339", "Kinlochbervie", "E70339-level-tidal_level-Mean-15_min-mAOD", "E70324-level-tidal_level-Mean-15_min-m", 58.4567, -5.0502, "Scotland"),
    ("E74339", "Stornoway", "E74339-level-tidal_level-Mean-15_min-mAOD", "E74324-level-tidal_level-Mean-15_min-m", 58.2078, -6.3890, "Scotland"),
    ("E70439", "Ullapool", "E70439-level-tidal_level-Mean-15_min-mAOD", "E70424-level-tidal_level-Mean-15_min-m", 57.8953, -5.1579, "Scotland"),
    ("E74239", "Tobermory", "E74239-level-tidal_level-Mean-15_min-mAOD", "E74224-level-tidal_level-Mean-15_min-m", 56.6231, -6.0642, "Scotland"),
    ("E74039", "Millport", "E74039-level-tidal_level-Mean-15_min-mAOD", "E74024-level-tidal_level-Mean-15_min-m", 55.7498, -4.9063, "Scotland"),
    ("E73739", "Portpatrick", "E73739-level-tidal_level-Mean-15_min-mAOD", "E73724-level-tidal_level-Mean-15_min-m", 54.8425, -5.1200, "Scotland"),
    ("E73839", "Bangor", "E73839-level-tidal_level-Mean-15_min-mAOD", "E73824-level-tidal_level-Mean-15_min-m", 54.6652, -5.6704, "Northern Ireland"),
    ("E73939", "Portrush", "E73939-level-tidal_level-Mean-15_min-mAOD", "E73924-level-tidal_level-Mean-15_min-m", 55.2011, -6.6512, "Northern Ireland"),
    ("E73639", "Workington", "E73639-north_west-level-tidal_level-Mean-15_min-mAOD", "E73624-level-tidal_level-Mean-15_min-m", 54.6507, -3.5672, "North West England and Isle of Man"),
    ("E73539", "Port Erin, Isle of Man", "E73539-level-tidal_level-Mean-15_min-mAOD", "E73524-level-tidal_level-Mean-15_min-m", 54.0854, -4.7681, "North West England and Isle of Man"),
    ("E73439", "Heysham", "E73439-north_west-level-tidal_level-Mean-15_min-mAOD", "E73424-level-tidal_level-Mean-15_min-m", 54.0318, -2.9203, "North West England and Isle of Man"),
    ("E70139", "Liverpool", "E70139-north_west-level-tidal_level-Mean-15_min-mAOD", "E70124-level-tidal_level-Mean-15_min-m", 53.4497, -3.0180, "North West England and Isle of Man"),
    ("E73339", "Llandudno", "E73339-level-tidal_level-Mean-15_min-mAOD", "E73324-level-tidal_level-Mean-15_min-m", 53.3316, -3.8252, "Wales"),
    ("E70539", "Holyhead", "E70539-level-tidal_level-Mean-15_min-mAOD", "E70524-level-tidal_level-Mean-15_min-m", 53.3139, -4.6204, "Wales"),
    ("E73239", "Barmouth", "E73239-level-tidal_level-Mean-15_min-mAOD", "E73224-level-tidal_level-Mean-15_min-m", 52.7193, -4.0450, "Wales"),
    ("E73139", "Fishguard", "E73139-level-tidal_level-Mean-15_min-mAOD", "E73124-level-tidal_level-Mean-15_min-m", 52.0132, -4.9837, "Wales"),
    ("E73039", "Milford Haven", "E73039-level-tidal_level-Mean-15_min-mAOD", "E73024-level-tidal_level-Mean-15_min-m", 51.7074, -5.0518, "Wales"),
    ("E72939", "Mumbles", "E72939-level-tidal_level-Mean-15_min-mAOD", "E72924-level-tidal_level-Mean-15_min-m", 51.5700, -3.9754, "Wales"),
    ("E72839", "Newport", "E72839-level-tidal_level-Mean-15_min-mAOD", "E72824-level-tidal_level-Mean-15_min-m", 51.5500, -2.9874, "Wales"),
    ("E72639", "Avonmouth", "E72639-level-tidal_level-Mean-15_min-mAOD", "E72624-level-tidal_level-Mean-15_min-m", 51.5000, -2.7285, "Bristol Channel, north Devon and Cornwall"),
    ("E72539", "Hinkley Point", "E72539-level-tidal_level-Mean-15_min-mAOD", "E72524-level-tidal_level-Mean-15_min-m", 51.2106, -3.1313, "Bristol Channel, north Devon and Cornwall"),
    ("51103", "Minehead", "51103-level-tidal_level-i-15_min-mAOD", None, 51.2139, -3.4744, "Bristol Channel, north Devon and Cornwall"),
    ("E72439", "Ilfracombe", "E72439-level-tidal_level-Mean-15_min-mAOD", "E72424-level-tidal_level-Mean-15_min-m", 51.2111, -4.1124, "Bristol Channel, north Devon and Cornwall"),
    ("48160", "St Ives", "48160-level-tidal_level-i-15_min-mAOD", None, 50.2152, -5.4764, "Bristol Channel, north Devon and Cornwall"),
]
# Published chart datum for gauges the EA has no chart-datum measure for (NTSLF datum table)
OFFICIAL_CD = {"E12660": (2.74, "NTSLF datum table (Southampton)")}
MIN_DAYS = int(os.environ.get("MIN_DAYS", 120))         # need at least this much good data for a fit
MAX_RMS = 0.30          # a residual bigger than this means the fit isn't fit for use

# ---------- read the archive once ----------
cache = f"{OUT}/readings.pkl"
want = {m for g in GAUGES for m in g[2:4] if m}
if os.path.exists(cache):
    r = pd.read_pickle(cache)
else:
    parts = []
    for f in sorted(glob.glob(f"{EA}/*.csv")):
        d = pd.read_csv(f, header=None, names=["t", "m", "v"], dtype=str)
        d["m"] = d["m"].str.replace(ROOT, "", regex=False)
        parts.append(d[d["m"].isin(want)])
    r = pd.concat(parts)
    r["t"] = pd.to_datetime(r["t"], utc=True, format="ISO8601")
    r["v"] = pd.to_numeric(r["v"], errors="coerce")
    r = r.dropna()
    r.to_pickle(cache)
series = {m: g.drop_duplicates("t", keep="last").set_index("t")["v"].sort_index() for m, g in r.groupby("m")}
days = lambda idx: ((idx - pd.Timestamp(EPOCH, tz="UTC")) / pd.Timedelta("1D")).values


def qc(s):
    s = s.resample("15min").mean()
    # stuck sensor or outage: the same value for 3 h or more (Dover read a flat -3.67 for weeks)
    same = s.diff().abs() < 1e-6
    run = same.groupby((~same).cumsum()).transform("sum")
    s[run >= 12] = np.nan
    lo, hi = s.quantile(0.01), s.quantile(0.99)
    s[(s < lo - 0.5) | (s > hi + 0.5)] = np.nan
    med = s.rolling("75min", center=True, min_periods=3).median()
    s[(s - med).abs() > max(0.15, 0.05 * (hi - lo))] = np.nan
    # days whose mean level is far off the usual (datum steps, faults)
    dm = s.resample("1D").mean()
    bad = dm[(dm - dm.median()).abs() > 0.6].index
    for d in bad:
        s[d:d + pd.Timedelta("1D") - pd.Timedelta("1s")] = np.nan
    # drying floor: many readings within 3 cm of the lowest level
    floor = s.quantile(0.002)
    near = (s <= floor + 0.03).mean()
    dry = None
    if near > 0.01:
        dry = float(floor + 0.05)
        s[s <= dry] = np.nan
    return s, dry


def fit(h, lat):
    return utide.solve(days(h.index), h.values, lat=lat, method="ols", conf_int="none",
                       trend=False, nodal=True, verbose=False, constit="auto", epoch=EPOCH)


out, report, anchors = [], [], []
all_names = set()
for gid, name, meas, cdm, lat, lon, region in GAUGES:
    if meas not in series:
        report.append({"id": gid, "name": name, "skip": "no data"}); continue
    s, dry = qc(series[meas])
    hourly = s.resample("1h").mean()
    good_days = hourly.notna().sum() / 24
    span = (hourly.last_valid_index() - hourly.first_valid_index()) / pd.Timedelta("1D")
    if good_days < MIN_DAYS:
        report.append({"id": gid, "name": name, "skip": f"only {good_days:.0f} days"}); continue
    coef = fit(hourly, lat)
    pred = pd.Series(utide.reconstruct(days(hourly.index), coef, verbose=False, epoch=EPOCH).h, index=hourly.index)
    res = hourly - pred
    rms = float(np.sqrt(np.nanmean(res ** 2)))
    rng = float(hourly.quantile(0.99) - hourly.quantile(0.01))
    # chart datum
    lt = pd.date_range("2026-01-01", "2045-01-01", freq="20min", tz="UTC")
    lat_aod = float(utide.reconstruct(days(lt), coef, verbose=False, epoch=EPOCH).h.min())
    cd, cd_src = None, None
    if cdm and cdm in series:
        both = pd.concat([series[cdm], series[meas]], axis=1, join="inner").dropna()
        if len(both) > 1000:
            cd, cd_src = float(np.round((both.iloc[:, 0] - both.iloc[:, 1]).median(), 2)), "EA chart-datum measure"
    if cd is None and gid in OFFICIAL_CD:
        cd, cd_src = OFFICIAL_CD[gid]
    if cd is None:
        cd, cd_src = None, "pending"
    rep = {"id": gid, "name": name, "days": round(float(good_days)), "span_days": round(float(span)),
           "rms_m": round(rms, 3), "range_m": round(rng, 2), "cd_offset": cd, "cd_source": cd_src,
           "lat_below_aod": round(-lat_aod, 2), "drying_floor_aod": dry, "n_const": len(coef.name)}
    if rms > MAX_RMS or rms > 0.12 * rng:
        rep["skip"] = "poor fit"
        report.append(rep); continue
    report.append(rep)
    if cd_src != "pending":
        anchors.append((lat, lon, cd + lat_aod))
    all_names.update(coef.name)
    out.append({"id": gid, "name": name, "region": region, "lat": lat, "lon": lon,
                "measure": meas, "cdOffset": cd, "cdSource": cd_src,
                "dryingBelow": dry,
                "rms": round(rms, 3),
                "record": [str(hourly.first_valid_index().date()), str(hourly.last_valid_index().date())],
                "mean": float(coef.mean),
                "constituents": [[str(n), round(float(a), 4), round(float(g), 2)]
                                 for n, a, g in zip(coef.name, coef.A, coef.g)],
                "_coef": coef, "_lat_aod": lat_aod})

# Chart datum for the rest. UK chart datum was set near LAT decades ago and sea level has
# risen since, so at the National Network gauges it sits 0-0.4 m below the LAT of a fit to
# today's data. Carry that gap over to the local gauges, weighting the two nearest network
# gauges by inverse distance, and round to the centimetre.
print("network gauges: chart datum below fitted LAT:", [f"{a[0]:.1f},{a[1]:.1f}:{a[2]:.2f}" for a in anchors])
def gap_at(lat, lon):
    dist = sorted((np.hypot((a[1] - lon) * np.cos(np.radians(lat)), a[0] - lat), a[2]) for a in anchors)[:2]
    w = [1 / max(d, 1e-3) for d, _ in dist]
    return sum(wi * v for wi, (_, v) in zip(w, dist)) / sum(w)
for g in out:
    if g["cdSource"] == "pending":
        d = float(gap_at(g["lat"], g["lon"]))
        g["cdOffset"] = round(-g["_lat_aod"] + d, 2)
        g["cdSource"] = f"approximate: fitted LAT + {d:.2f} m (from nearby network gauges)"
        next(r for r in report if r["id"] == g["id"])["cd_offset"] = g["cdOffset"]
for g in out:
    if g["dryingBelow"] is not None: g["dryingBelow"] = round(g["dryingBelow"] + g["cdOffset"], 2)

print(pd.DataFrame(report).to_string())
json.dump(report, open(f"{OUT}/gauges_report.json", "w"), indent=1)

# ---------- shared nodal/astronomical table ----------
cnames = [n.strip() for n in ut_constants.const.name]
names = sorted(all_names, key=lambda n: cnames.index(n))
lind = np.array([cnames.index(n) for n in names])
freq = ut_constants.const.freq[lind]                      # cycles per hour
nd = int(TABLE_YEARS * 365.25)
td = pd.date_range(TABLE_FROM, periods=nd, freq="1D")
tdn = _normalize_time(days(td), EPOCH)                      # the day numbers UTide uses inside
F, U, V = FUV(tdn, tdn[0], lind, REF_LAT, [0, 0, 0, 0])
ph = np.mod(U + V, 1.0)
with open(f"{OUT}/harmonic_args.bin", "wb") as f:
    f.write(np.array([int(TABLE_FROM.timestamp()), 86400, nd, len(names)], dtype="<i8").tobytes())
    for n in names:
        b = n.encode().ljust(8, b" "); f.write(b)
    f.write(freq.astype("<f8").tobytes())
    f.write(np.stack([F, ph], axis=2).astype("<f4").tobytes())   # [day][const][f, phase cycles]
print("table:", nd, "days x", len(names), "constituents")


def table_pred(g, t):
    """What Gauges.kt computes: the reference implementation for the unit test."""
    t = np.asarray(t, dtype=np.int64)
    di = (t - int(TABLE_FROM.timestamp())) // 86400
    hrs = (t - int(TABLE_FROM.timestamp()) - di * 86400) / 3600.0
    h = np.full(len(t), g["mean"])
    for n, a, gg in g["constituents"]:
        k = names.index(n)
        h += a * F[di, k] * np.cos(2 * np.pi * (ph[di, k] + freq[k] * hrs) - np.deg2rad(gg))
    return h


# check against UTide itself and write the unit-test fixtures
chk = pd.date_range("2026-03-01", "2031-06-01", freq="7h13min", tz="UTC")
fx = []
for g in out:
    ref = utide.reconstruct(days(chk), g["_coef"], verbose=False, epoch=EPOCH).h
    secs = ((chk - pd.Timestamp(EPOCH, tz="UTC")) // pd.Timedelta("1s")).values
    mine = table_pred(g, secs)
    err = np.abs(ref - mine).max()
    print(f"{g['name']:24s} table vs UTide max err {err*1000:.1f} mm")
    assert err < 0.01
    for k in range(0, len(secs), 40):
        fx.append((g["id"], int(secs[k]), float(mine[k] + g["cdOffset"])))
with open(f"{OUT}/gauges_expected.csv", "w") as f:
    f.write("id,t,h_cd\n")
    for i, t, h in fx: f.write(f"{i},{t},{h:.4f}\n")

for g in out: del g["_coef"], g["_lat_aod"]
json.dump({"source": "Harmonic fits to EA flood-monitoring tide gauge readings (model/fit_gauges.py)",
           "heights": "mean and amplitudes in metres AOD; add cdOffset for metres above chart datum",
           "gauges": out}, open(f"{OUT}/gauges.json", "w"), indent=0)
print("gauges:", len(out))
