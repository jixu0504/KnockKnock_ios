"""Small, repeatable cartographic refinements for the isolated Wildfire town.

Call ``refine(D, feature, water, holes, corridors, R)`` after the world layers
have been built. The function edits only zone 4 and never changes navigation data.
"""

def refine(D, feature, water, holes, corridors, R):
    """Tidy building overlaps and add restrained town detail in zone 4.

    ``feature`` follows the world builder convention: feature(geometry, color,
    width=0, level=0, kind='land'). ``R`` is accepted for caller compatibility;
    all choices here are deterministic so repeated calls do not accumulate detail.
    """
    import math
    import re
    from shapely.geometry import Polygon, MultiPolygon, LineString, Point, box
    from shapely.ops import nearest_points, unary_union

    if not isinstance(D, dict) or len(D.get('zones', [])) <= 4:
        return D
    paths = D.setdefault('paths', [])
    pois = D.setdefault('pois', [])
    try:
        x, y, scale, width, height = D['zones'][4]
        town = box(x, y, x + scale * width, y + scale * height)
    except (TypeError, ValueError, IndexError):
        return D

    coord_re = re.compile(r'(-?(?:\d+(?:\.\d*)?|\.\d+)),(-?(?:\d+(?:\.\d*)?|\.\d+))')

    def parse_polygon(row):
        if not isinstance(row, (list, tuple)) or len(row) < 7 or row[5] != 'building':
            return None
        coords = [(float(a), float(b)) for a, b in coord_re.findall(str(row[0]))]
        if len(coords) < 4:
            return None
        try:
            geom = Polygon(coords).buffer(0)
            if geom.is_empty or not geom.is_valid or geom.area <= 0:
                return None
            return geom
        except (TypeError, ValueError):
            return None

    def svg_polygon(geom):
        """Serialize polygon parts, retaining interior rings and the old row shape."""
        parts = list(geom.geoms) if geom.geom_type == 'MultiPolygon' else [geom]
        commands = []
        for part in parts:
            if part.is_empty or part.area <= 1e-5:
                continue
            for ring in (part.exterior, *part.interiors):
                coords = list(ring.coords)
                if len(coords) < 4:
                    continue
                commands.append('M' + ' '.join(f'{a:.3f},{b:.3f}' for a, b in coords) + 'Z')
        return ''.join(commands)

    # Record only buildings substantially inside zone 4. Unrelated geometry is
    # left byte-for-byte untouched, including neighboring districts.
    candidates = []
    for index, row in enumerate(paths):
        geom = parse_polygon(row)
        if geom is None or not geom.intersects(town):
            continue
        clipped = geom.intersection(town)
        if clipped.is_empty or clipped.area < 3:
            continue
        candidates.append((index, row, geom, clipped))

    # Trim the smaller footprint at each material collision. Tiny shared edges
    # are retained, and a building is left alone if trimming would erase it.
    # Stable ordering makes results repeatable and idempotent.
    changed = {}
    for a in range(len(candidates)):
        ia, rowa, ga, ca = candidates[a]
        current_a = changed.get(ia, ga)
        for b in range(a + 1, len(candidates)):
            ib, rowb, gb, cb = candidates[b]
            current_b = changed.get(ib, gb)
            if not current_a.intersects(current_b):
                continue
            overlap = current_a.intersection(current_b)
            if overlap.area <= max(0.8, min(current_a.area, current_b.area) * 0.012):
                continue
            # When a tiny footprint sits inside a much larger one, carve the
            # small footprint out of the large shape and retain both details.
            # For similar footprints, preserve the larger/earlier shape and
            # trim the smaller one at the shared boundary.
            if current_a.area > current_b.area * 3.0:
                keeper_i, keeper, trim_i, trim = ib, current_b, ia, current_a
                carve_from_large = True
            elif current_b.area > current_a.area * 3.0:
                keeper_i, keeper, trim_i, trim = ia, current_a, ib, current_b
                carve_from_large = True
            elif (current_a.area, -ia) >= (current_b.area, -ib):
                keeper_i, keeper, trim_i, trim = ia, current_a, ib, current_b
                carve_from_large = False
            else:
                keeper_i, keeper, trim_i, trim = ib, current_b, ia, current_a
                carve_from_large = False
            try:
                clearance = 0.10 if carve_from_large else 0.18
                repaired = trim.difference(keeper.buffer(clearance)).buffer(0)
                if repaired.is_empty or repaired.area < max(4.0, trim.area * 0.08):
                    repaired = trim.difference(keeper).buffer(0)
                if repaired.is_empty or repaired.area < 4.0:
                    # Keep a valid remnant even when the shapes are nearly
                    # coincident. This avoids silently losing a source building.
                    continue
                changed[trim_i] = repaired
                if trim_i == ia:
                    current_a = repaired
            except Exception:
                continue

    for index, geom in changed.items():
        row = paths[index]
        encoded = svg_polygon(geom)
        if not encoded:
            continue
        row[0] = encoded
        row[6] = [round(v, 3) for v in geom.bounds]

    # Re-read town buildings after trimming for facade placement and open-yard tests.
    buildings = []
    for index, row in enumerate(paths):
        geom = parse_polygon(row)
        if geom is not None and geom.intersects(town) and geom.area >= 3:
            buildings.append((index, geom))
    building_union = unary_union([g for _, g in buildings]) if buildings else Polygon()

    # Snap commercial points near a town building to its closest facade. Keep
    # point metadata intact and update an existing entrance marker when present.
    commercial = {'商店', '餐饮', '医疗'}
    for poi in pois:
        if poi.get('category') not in commercial or poi.get('area') != '野火镇':
            continue
        try:
            point = Point(float(poi['x']), float(poi['y']))
        except (KeyError, TypeError, ValueError):
            continue
        if not town.buffer(24).covers(point) or not buildings:
            continue
        nearby = [(geom.distance(point), idx, geom) for idx, geom in buildings if geom.distance(point) <= 18]
        if not nearby:
            continue
        _, _, geom = min(nearby, key=lambda item: (item[0], item[1]))
        facade = nearest_points(geom.boundary, point)[0]
        poi['x'], poi['y'] = round(facade.x, 3), round(facade.y, 3)
        entrance = poi.get('entrance')
        if isinstance(entrance, dict):
            entrance['x'], entrance['y'] = poi['x'], poi['y']

    # A few small service-yard marks in genuinely open interior pockets. They
    # are ordinary paths, not buildings, and are tagged for repeat-call safety.
    marker = 'town-refine-yard-'
    if not any(isinstance(row, (list, tuple)) and len(row) > 5 and row[5] == marker + 'pad' for row in paths):
        # Deliberately limited to two clear, interior gaps around the existing
        # workshop blocks. Skip any candidate near a street, water or hollow.
        street_geoms = []
        for row in paths:
            if len(row) < 7 or row[5] not in {'street', 'lane', 'approach'}:
                continue
            pts = [(float(a), float(b)) for a, b in coord_re.findall(str(row[0]))]
            if len(pts) >= 2:
                try:
                    line = LineString(pts)
                    if line.intersects(town):
                        street_geoms.append(line)
                except Exception:
                    pass
        street_union = unary_union(street_geoms) if street_geoms else LineString()
        protected = water.buffer(3) if water is not None and not getattr(water, 'is_empty', True) else Polygon()
        for hx, hy, radius in holes or []:
            protected = unary_union([protected, Point(hx, hy).buffer(float(radius) + 5)])
        for cx, cy in ((3190.0, 1455.0), (3172.0, 1420.0)):
            pad = box(cx - 1.35, cy - 0.8, cx + 1.35, cy + 0.8)
            if not town.contains(pad) or pad.distance(building_union) < 3.0:
                continue
            if pad.distance(street_union) < 4.0 or pad.intersects(protected):
                continue
            feature(pad, '#c9bda4', 0, 0, marker + 'pad')
            # Fine parallel hatch conveys a modest repair/storage yard surface.
            for offset in (-0.35, 0.35):
                feature(LineString([(cx - 0.85, cy + offset), (cx + 0.85, cy + offset)]),
                        '#a89b83', 0.45, 1, marker + 'detail')

    # Connect only pairs of already-visible street endpoints close enough to
    # read as a missing internal segment. No regional corridor is considered.
    street_rows = []
    for index, row in enumerate(paths):
        if len(row) < 7 or row[5] not in {'street', 'lane'} or float(row[2] or 0) <= 0:
            continue
        pts = [(float(a), float(b)) for a, b in coord_re.findall(str(row[0]))]
        if len(pts) < 2:
            continue
        line = LineString(pts)
        if line.intersects(town) and town.buffer(0.5).covers(line):
            street_rows.append((index, line))
    endpoint_records = []
    for index, line in street_rows:
        endpoint_records.extend([(index, Point(line.coords[0])), (index, Point(line.coords[-1]))])
    existing_links = []
    for row in paths:
        if len(row) >= 6 and row[5] == 'town-refine-link':
            pts = [(float(a), float(b)) for a, b in coord_re.findall(str(row[0]))]
            if len(pts) >= 2:
                existing_links.append(LineString(pts))
    chosen = []
    for i, (row_i, p) in enumerate(endpoint_records):
        nearest = None
        for j in range(i + 1, len(endpoint_records)):
            row_j, q = endpoint_records[j]
            if row_i == row_j:
                continue
            distance = p.distance(q)
            if 1.5 <= distance <= 11.0 and (nearest is None or distance < nearest[0]):
                nearest = (distance, q)
        if nearest is None:
            continue
        distance, q = nearest
        segment = LineString([p, q])
        if not town.buffer(0.25).covers(segment) or segment.intersects(building_union.buffer(0.6)):
            continue
        if segment.distance(street_union if 'street_union' in locals() else unary_union([l for _, l in street_rows])) > 1.1:
            continue
        if any(segment.distance(old) < 1.0 for old in existing_links + chosen):
            continue
        if protected_geometry(water, holes, segment):
            continue
        chosen.append(segment)
        if len(chosen) >= 3:
            break
    for segment in chosen:
        feature(segment, '#c4ccd3', 2.8, 0, 'town-refine-link')
        feature(segment, '#ffffff', 1.8, 0, 'town-refine-link')

    return D


def protected_geometry(water, holes, geometry):
    """Return whether a proposed detail intersects a water or hollow buffer."""
    from shapely.geometry import Point
    try:
        if water is not None and not water.is_empty and geometry.intersects(water.buffer(1.5)):
            return True
    except Exception:
        pass
    for hole in holes or []:
        try:
            hx, hy, radius = hole
            if geometry.intersects(Point(hx, hy).buffer(float(radius) + 3)):
                return True
        except (TypeError, ValueError):
            continue
    return False
