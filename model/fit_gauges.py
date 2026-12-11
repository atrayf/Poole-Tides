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

# id, name shown in the app, level measure (m AOD), optional chart-datum measure, lat, lon, region
GAUGES = [
    ("E72339", "St Mary's, Scilly", "E72339-level-tidal_level-Mean-15_min-mAOD", "E72324-level-tidal_level-Mean-15_min-m", 49.9179, -6.3172),
    ("E72239", "Newlyn", "E72239-level-tidal_level-Mean-15_min-mAOD", "E72224-level-tidal_level-Mean-15_min-m", 50.1030, -5.5428),
    ("48184", "Fowey", "48184-level-tidal_level-i-15_min-mAOD", None, 50.3361, -4.6336),
    ("E72139", "Plymouth (Devonport)", "E72139-level-tidal_level-Mean-15_min-mAOD", "E72124-level-tidal_level-Mean-15_min-m", 50.3684, -4.1852),
    ("46163", "Salcombe", "46163-level-tidal_level-i-15_min-mAOD", None, 50.2355, -3.7676),
    ("46164", "Kingsbridge", "46164-level-tidal_level-i-15_min-mAOD", None, 50.2770, -3.7723),
    ("46154", "Dartmouth", "46154-level-tidal_level-i-15_min-mAOD", None, 50.3512, -3.5772),
    ("TORQ", "Torquay", "TORQ-level-tidal_level-i-15_min-mAOD", None, 50.4582, -3.5251),
    ("46121", "Teignmouth", "46121-level-tidal_level-i-15_min-mAOD", None, 50.5443, -3.4991),
    ("45127", "Exmouth", "45127-level-tidal_level-i-15_min-mAOD", None, 50.6168, -3.4242),
    ("44105", "West Bay", "44105-level-tidal_level-i-15_min-mAOD", None, 50.7116, -2.7628),
    ("E72039", "Weymouth", "E72039-level-tidal_level-Mean-15_min-mAOD", "E72024-level-tidal_level-Mean-15_min-m", 50.6085, -2.4479),
    ("44106", "Portland", "44106-level-tidal_level-i-15_min-mAOD", None, 50.5699, -2.4410),
    ("E71939", "Bournemouth", "E71939-level-tidal_level-Mean-15_min-mAOD", "E71924-level-tidal_level-Mean-15_min-m", 50.7143, -1.8749),
    ("43106", "Christchurch", "43106-level-tidal_level-i-15_min-mAOD", None, 50.7303, -1.7734),
    ("E14521", "Lymington", "E14521-level-tidal_level-i-15_min-mAOD", None, 50.7636, -1.5377),
    ("E14980", "Yarmouth, IoW", "E14980-level-tidal_level-i-15_min-mAOD", None, 50.7053, -1.5030),
    ("E14330", "Beaulieu", "E14330-level-tidal_level-i-15_min-mAOD", None, 50.8190, -1.4508),
    ("E14111", "Eling", "E14111-level-tidal_level-i-15_min-mAOD", None, 50.9110, -1.4820),
    ("E12660", "Southampton (Woolston)", "E12660-level-tidal_level-i-15_min-mAOD", None, 50.8901, -1.3880),
    ("E12672", "Hamble", "E12672-level-tidal_level-i-15_min-mAOD", None, 50.8487, -1.3073),
    ("E15040", "Cowes", "E15040-level-tidal_level-i-15_min-mAOD", None, 50.7633, -1.2967),
    ("E71839", "Portsmouth", "E71839-level-tidal_level-Mean-15_min-mAOD", "E71824-level-tidal_level-Mean-15_min-m", 50.8023, -1.1112),
    ("E14993", "Bembridge", "E14993-level-tidal_level-i-15_min-mAOD", None, 50.6936, -1.1080),
    ("E8980", "Shoreham", "E8980-level-tidal_level-i-15_min-mAOD", None, 50.8288, -0.2488),
    ("E71739", "Newhaven", "E71739-level-tidal_level-Mean-15_min-mAOD", "E71724-level-tidal_level-Mean-15_min-m", 50.7818, 0.0570),
    ("E7290", "Pevensey", "E7290-level-tidal_level-i-15_min-mAOD", None, 50.8147, 0.3571),
    ("E6415", "Rye Harbour", "E6415-level-tidal_level-i-15_min-mAOD", None, 50.9474, 0.7348),
    ("E71639", "Dover", "E71639-level-tidal_level-Mean-15_min-mAOD", "E71624-level-tidal_level-Mean-15_min-m", 51.1144, 1.3226),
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
for gid, name, meas, cdm, lat, lon in GAUGES:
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
        anchors.append((lon, cd + lat_aod))
    all_names.update(coef.name)
    out.append({"id": gid, "name": name, "lat": lat, "lon": lon,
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
# today's data. Carry that gap over to the local gauges, interpolated along the coast from
# the network gauges either side, and round to the centimetre.
anchors.sort()
ax, ay = np.array([a[0] for a in anchors]), np.array([a[1] for a in anchors])
print("network gauges: chart datum below fitted LAT:", [f"{x:.2f}:{y:.2f}" for x, y in anchors])
for g in out:
    if g["cdSource"] == "pending":
        d = float(np.interp(g["lon"], ax, ay))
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
