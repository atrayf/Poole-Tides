"""Coastline for the tidal flow map, from Natural Earth 10 m land and minor islands
(public domain, https://www.naturalearthdata.com), clipped to the UK shelf.

Output assets/coast.bin, little-endian:
  int32 polygon count; per polygon: int32 ring count; per ring: int32 n, then n x (float32 lon, float32 lat).
The first ring is the outline, any others are holes (draw with even-odd fill).

    python model/make_coast.py ne_10m_land.geojson ne_10m_minor_islands.geojson android/app/src/main/assets/coast.bin
"""
import json, struct, sys
from shapely.geometry import shape, box
from shapely.ops import unary_union

BOX = box(-13.0, 47.5, 6.0, 62.5)


def main(land, islands, out):
    geoms = []
    for fn in (land, islands):
        for f in json.load(open(fn))["features"]:
            g = shape(f["geometry"])
            if g.intersects(BOX):
                geoms.append(g.intersection(BOX))
    merged = unary_union(geoms)
    polys = list(merged.geoms) if hasattr(merged, "geoms") else [merged]
    polys = [p for p in polys if p.geom_type == "Polygon" and p.area > 1e-6]
    buf = [struct.pack("<i", len(polys))]
    pts = 0
    for p in polys:
        rings = [p.exterior] + list(p.interiors)
        buf.append(struct.pack("<i", len(rings)))
        for r in rings:
            c = list(r.coords)
            pts += len(c)
            buf.append(struct.pack("<i", len(c)))
            buf.append(b"".join(struct.pack("<ff", x, y) for x, y in c))
    open(out, "wb").write(b"".join(buf))
    print(f"{len(polys)} polygons, {pts} points")


if __name__ == "__main__":
    main(*sys.argv[1:4])
