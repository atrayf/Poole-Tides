"""Tidal stream harmonics for the UK shelf, for the app's tidal flow map.

Source: Copernicus Marine NW European Shelf analysis and forecast
(NWSHELF_ANALYSISFORECAST_PHY_004_013), hourly surface currents at about 1.5 km,
from a model run with tides. We fit tidal constituents to about two months of
hourly currents at every sea point, so the app can predict the tidal stream for
any time, offline, with no data feed. Wind-driven flow in those two months
mostly averages out of the fit; the mean flow is left out.

Licence: Copernicus Marine Service licence (free, any purpose). Credit:
"Generated using E.U. Copernicus Marine Service Information", DOI 10.48670/moi-00054.

Needs a free Copernicus Marine account:
    pip install copernicusmarine numpy
    COPERNICUSMARINE_SERVICE_USERNAME=... COPERNICUSMARINE_SERVICE_PASSWORD=... \
        python model/fit_streams.py android/app/src/main/assets/tidal_streams.bin

    python model/fit_streams.py --selftest DIR   # synthetic check, no download

Output (little-endian): b"TSTR", int32 version=1, int32 constituent count,
per constituent an 8-byte ASCII name; int64 fit start, int64 fit end (epoch s);
int32 level count; per level: float64 lon0, lat0, dlon, dlat (cell centres),
int32 nx, ny, float32 scale (m/s per unit), then int16[ny][nx][ncon][4]
= (u cos, u sin, v cos, v sin) for each constituent, rows south to north.
A land cell has every value -32768.

u(t) = sum_k f_k(t) * (a_k cos(V_k(t) + u_k(t)) + b_k sin(V_k(t) + u_k(t))), and the same for v.
S2 carries K2 (0.27 x S2) and K1 carries P1 (0.33 x K1), inferred, as two months
cannot separate them. Astro.kt in the app mirrors the astronomy below.
"""
import math, os, struct, sys, time
import numpy as np

DATASET = "cmems_mod_nws_phy-cur_anfc_1.5km-2D_PT1H-i"
BOX = (-11.0, 4.0, 48.5, 61.5)          # lon min, lon max, lat min, lat max
# (name, box, block size in native cells) coarse to fine
LEVELS = [
    ("uk", BOX, 4),
    ("channel", (-6.5, 2.5, 49.2, 51.3), 2),
    ("poole", (-2.6, -0.7, 50.45, 50.9), 1),
]
DAYS = 59

# name: Doodson numbers on (tau, s, h, p, N', p1), phase offset in degrees,
# nodal type, inferred partner (name, Doodson, phase, amplitude ratio)
CONS = [
    ("M2", (2, 0, 0, 0, 0, 0), 0, "M2", None),
    ("S2", (2, 2, -2, 0, 0, 0), 0, "1", ("K2", (2, 2, 0, 0, 0, 0), 0, 0.27)),
    ("N2", (2, -1, 0, 1, 0, 0), 0, "M2", None),
    ("K1", (1, 1, 0, 0, 0, 0), 90, "K1", ("P1", (1, 1, -2, 0, 0, 0), -90, 0.33)),
    ("O1", (1, -1, 0, 0, 0, 0), -90, "O1", None),
    ("Q1", (1, -2, 0, 1, 0, 0), -90, "O1", None),
    ("M4", (4, 0, 0, 0, 0, 0), 0, "M2^2", None),
    ("MS4", (4, 2, -2, 0, 0, 0), 0, "M2", None),
    ("MN4", (4, -1, 0, 1, 0, 0), 0, "M2^2", None),
    ("M6", (6, 0, 0, 0, 0, 0), 0, "M2^3", None),
    ("2MS6", (6, 2, -2, 0, 0, 0), 0, "M2^2", None),
]


def astro(t):
    """Mean longitudes in degrees at epoch seconds t: tau, s, h, p, N, p1."""
    d = (np.asarray(t, dtype=float) - 946728000.0) / 86400.0   # days from J2000.0 (2000-01-01 12:00 UT)
    s = 218.3164477 + 13.17639648 * d
    h = 280.4664567 + 0.98564736 * d
    p = 83.3532465 + 0.11140353 * d
    n = 125.0445479 - 0.05295377 * d
    p1 = 282.9373 + 0.00004708 * d
    hours = (np.asarray(t, dtype=float) % 86400.0) / 3600.0
    tau = 15.0 * hours + 180.0 + h - s
    return tau, s, h, p, n, p1


def nodal(kind, n_deg):
    """Nodal factor f and angle u (degrees), Schureman's approximations."""
    n = np.radians(n_deg)
    if kind == "1":
        return np.ones_like(n), np.zeros_like(n)
    fm2 = 1.0004 - 0.0373 * np.cos(n) + 0.0002 * np.cos(2 * n)
    um2 = -2.14 * np.sin(n)
    if kind == "M2": return fm2, um2
    if kind == "M2^2": return fm2 ** 2, 2 * um2
    if kind == "M2^3": return fm2 ** 3, 3 * um2
    if kind == "K1":
        return (1.0060 + 0.1150 * np.cos(n) - 0.0088 * np.cos(2 * n) + 0.0006 * np.cos(3 * n),
                -8.86 * np.sin(n) + 0.68 * np.sin(2 * n) - 0.07 * np.sin(3 * n))
    if kind == "O1":
        return (1.0089 + 0.1871 * np.cos(n) - 0.0147 * np.cos(2 * n) + 0.0014 * np.cos(3 * n),
                10.80 * np.sin(n) - 1.34 * np.sin(2 * n) + 0.19 * np.sin(3 * n))
    if kind == "K2":
        return (1.0241 + 0.2863 * np.cos(n) + 0.0083 * np.cos(2 * n) - 0.0015 * np.cos(3 * n),
                -17.74 * np.sin(n) + 0.68 * np.sin(2 * n) - 0.04 * np.sin(3 * n))
    raise ValueError(kind)


def _arg(dood, phase, a):
    return sum(k * x for k, x in zip(dood, a)) + phase


def design(t):
    """Columns (cos, sin) per constituent at epoch seconds t: shape (len(t), 2*ncon)."""
    a = astro(t)
    n = a[4]
    cols = []
    for name, dood, ph, kind, partner in CONS:
        f, u = nodal(kind, n)
        x = np.radians(_arg(dood, ph, a) + u)
        c, s = f * np.cos(x), f * np.sin(x)
        if partner:
            pname, pdood, pph, ratio = partner
            fp, up = nodal("K2" if pname == "K2" else "1", n)
            # same Greenwich phase as the main constituent: shift its argument by the
            # difference in equilibrium arguments
            xp = np.radians(_arg(pdood, pph, a) + up)
            c = c + ratio * fp * np.cos(xp)
            s = s + ratio * fp * np.sin(xp)
        cols += [c, s]
    return np.stack(cols, axis=1)


def block_mean(coef, sea, k):
    """Average k x k blocks of sea cells; a block is sea if at least half its cells are."""
    ny, nx = sea.shape
    ny2, nx2 = ny // k, nx // k
    c = coef[:, :ny2 * k, :nx2 * k].reshape(coef.shape[0], ny2, k, nx2, k)
    m = sea[:ny2 * k, :nx2 * k].reshape(ny2, k, nx2, k)
    cnt = m.sum(axis=(1, 3))
    s = (c * m[None]).sum(axis=(2, 4))
    with np.errstate(invalid="ignore", divide="ignore"):
        out = s / cnt[None]
    return out, cnt >= (k * k) / 2.0


def write_bundle(path, lon, lat, coef_u, coef_v, sea, t0, t1):
    """coef_*: (2*ncon, ny, nx) on the native grid (lon, lat 1-D, ascending)."""
    ncon = len(CONS)
    out = [b"TSTR", struct.pack("<ii", 1, ncon)]
    out += [c[0].encode().ljust(8, b"\0") for c in CONS]
    out.append(struct.pack("<qqi", int(t0), int(t1), len(LEVELS)))
    dlon0, dlat0 = float(lon[1] - lon[0]), float(lat[1] - lat[0])
    scale = 0.001   # 1 mm/s
    for name, (x0, x1, y0, y1), k in LEVELS:
        ix = np.where((lon >= x0) & (lon <= x1))[0]
        iy = np.where((lat >= y0) & (lat <= y1))[0]
        if len(ix) < k or len(iy) < k:
            continue
        sl = (slice(None), slice(iy[0], iy[-1] + 1), slice(ix[0], ix[-1] + 1))
        cu, ok = block_mean(coef_u[sl], sea[sl[1:]], k)
        cv, _ = block_mean(coef_v[sl], sea[sl[1:]], k)
        ny, nx = ok.shape
        glon0 = float(lon[ix[0]]) + dlon0 * (k - 1) / 2
        glat0 = float(lat[iy[0]]) + dlat0 * (k - 1) / 2
        arr = np.empty((ny, nx, ncon, 4), dtype=np.int16)
        q = lambda a: np.clip(np.round(np.nan_to_num(a) / scale), -32767, 32767)
        for j in range(ncon):
            arr[:, :, j, 0] = q(cu[2 * j]); arr[:, :, j, 1] = q(cu[2 * j + 1])
            arr[:, :, j, 2] = q(cv[2 * j]); arr[:, :, j, 3] = q(cv[2 * j + 1])
        arr[~ok] = -32768
        out.append(struct.pack("<ddddiif", glon0, glat0, dlon0 * k, dlat0 * k, nx, ny, scale))
        out.append(arr.astype("<i2").tobytes())
        print(f"level {name}: {nx} x {ny}, {int(ok.sum())} sea cells")
    open(path, "wb").write(b"".join(out))
    print(f"wrote {path}, {os.path.getsize(path)} bytes")


def predict(coef, t):
    return design(np.atleast_1d(t)) @ coef


def fit_copernicus(out_path):
    import copernicusmarine
    end = (int(time.time()) // 86400 - 3) * 86400          # analysis, not forecast
    start = end - DAYS * 86400
    iso = lambda e: time.strftime("%Y-%m-%dT%H:%M:%S", time.gmtime(e))
    ds = copernicusmarine.open_dataset(
        dataset_id=DATASET, variables=["uo", "vo"],
        minimum_longitude=BOX[0], maximum_longitude=BOX[1],
        minimum_latitude=BOX[2], maximum_latitude=BOX[3],
        start_datetime=iso(start), end_datetime=iso(end))
    ds = ds.sortby("latitude").sortby("longitude")
    print(ds)
    for dim in ("depth", "elevation"):
        if dim in ds.dims:
            ds = ds.isel({dim: 0})
    lon = ds["longitude"].values.astype(float)
    lat = ds["latitude"].values.astype(float)
    times = ds["time"].values.astype("datetime64[s]").astype(np.int64)
    ny, nx = len(lat), len(lon)
    ncol = 2 * len(CONS) + 1
    ata = np.zeros((ncol, ncol))
    aty_u = np.zeros((ncol, ny * nx)); aty_v = np.zeros((ncol, ny * nx))
    sea = np.ones(ny * nx, dtype=bool)
    nt = 0
    blk = 24
    for i0 in range(0, len(times), blk):
        sub = ds.isel(time=slice(i0, i0 + blk))
        u = sub["uo"].values.reshape(-1, ny * nx)
        v = sub["vo"].values.reshape(-1, ny * nx)
        a = design(times[i0:i0 + blk])
        a = np.hstack([a, np.ones((len(a), 1))])      # mean flow, fitted and then dropped
        bad = ~np.isfinite(u) | ~np.isfinite(v)
        sea &= ~bad.any(axis=0)
        u = np.where(bad, 0.0, u); v = np.where(bad, 0.0, v)
        ata += a.T @ a
        aty_u += a.T @ u; aty_v += a.T @ v
        nt += len(a)
        print(f"{iso(int(times[min(i0 + blk, len(times)) - 1]))}  {nt} hours", flush=True)
    inv = np.linalg.inv(ata)
    cu = (inv @ aty_u)[:-1].reshape(ncol - 1, ny, nx)
    cv = (inv @ aty_v)[:-1].reshape(ncol - 1, ny, nx)
    sea = sea.reshape(ny, nx)
    write_bundle(out_path, lon, lat, cu, cv, sea, times[0], times[-1])
    # skill at the Poole Harbour entrance and in the Solent
    for nm, x, y in (("Poole entrance", -1.947, 50.677), ("Needles Channel", -1.60, 50.66),
                     ("Portland Race", -2.45, 50.50), ("Dover Strait", 1.45, 51.00)):
        j = int(np.argmin(abs(lat - y))); i = int(np.argmin(abs(lon - x)))
        if not sea[j, i]:
            print(f"{nm}: land in model"); continue
        obs = ds["uo"].isel(latitude=j, longitude=i).values, ds["vo"].isel(latitude=j, longitude=i).values
        pu = predict(cu[:, j, i], times); pv = predict(cv[:, j, i], times)
        ru = np.nanstd(obs[0] - pu); rv = np.nanstd(obs[1] - pv)
        print(f"{nm}: max {np.nanmax(np.hypot(*obs)):.2f} m/s, residual sd u {ru:.3f} v {rv:.3f} m/s, "
              f"explained {1 - (ru**2 + rv**2) / (np.nanvar(obs[0]) + np.nanvar(obs[1])):.1%}")


def selftest(d):
    """Synthetic check: a known field is recovered, and the bundle matches Python predictions."""
    os.makedirs(d, exist_ok=True)
    rng = np.random.default_rng(1)
    lon = np.arange(-2.6, -0.69, 0.03); lat = np.arange(50.45, 50.91, 0.0135)
    ny, nx = len(lat), len(lon)
    ncol = 2 * len(CONS)
    cu = rng.normal(0, 0.1, (ncol, ny, nx)); cu[0:2] *= 8
    cv = rng.normal(0, 0.1, (ncol, ny, nx)); cv[0:2] *= 8
    sea = rng.random((ny, nx)) > 0.2
    t = 1767225600 + np.arange(0, DAYS * 86400, 3600)
    a = design(t)
    y = a @ cu.reshape(ncol, -1) + rng.normal(0, 0.05, (len(t), ny * nx))
    fit = np.linalg.lstsq(a, y, rcond=None)[0]
    err = np.abs(fit - cu.reshape(ncol, -1)).max()
    print(f"selftest: worst coefficient error {err:.4f} m/s")
    assert err < 0.03, err
    global LEVELS
    LEVELS = [("poole", (-2.6, -0.7, 50.45, 50.9), 1)]
    write_bundle(os.path.join(d, "streams_test.bin"), lon, lat, cu, cv, sea, t[0], t[-1])
    with open(os.path.join(d, "streams_expected.csv"), "w") as f:
        f.write("t,lon,lat,u,v\n")
        for tt in (1767225600, 1781000000, 1900000000):
            for j, i in ((3, 5), (10, 40), (30, 60)):
                if not sea[j, i]:
                    continue
                q = lambda c: np.round(c[:, j, i] / 0.001) * 0.001
                f.write(f"{tt},{lon[i]:.6f},{lat[j]:.6f},{predict(q(cu), tt)[0]:.5f},{predict(q(cv), tt)[0]:.5f}\n")


if __name__ == "__main__":
    if sys.argv[1] == "--selftest":
        selftest(sys.argv[2])
    else:
        fit_copernicus(sys.argv[1])
