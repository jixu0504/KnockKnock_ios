"""Conservative geometry cleanup and quality audit for the world map."""
from __future__ import annotations

import json
import math
import re
from collections import defaultdict
from pathlib import Path


def _parse_polygon(data, path):
    """Parse straight numeric M...Z rings, returning None for unsupported SVG."""
    from shapely.geometry import Polygon

    if not isinstance(path, str) or not path or re.search(r'[A-LN-Ya-ln-y]', path):
        return None
    chunks = re.findall(r'[Mm]([^MmZz]*)[Zz]', path)
    if not chunks:
        return None
    if re.sub(r'[MmZz\s,0-9.+-]', '', path):
        return None
    rings = []
    for chunk in chunks:
        nums = re.findall(r'[-+]?(?:\d+(?:\.\d*)?|\.\d+)(?:[eE][-+]?\d+)?', chunk)
        # Coordinates are serialized as x,y pairs. Commas or whitespace may separate pairs.
        if len(nums) < 6 or len(nums) % 2:
            continue
        pts = [(float(nums[i]), float(nums[i + 1])) for i in range(0, len(nums), 2)]
        if len(set(pts)) < 3:
            continue
        rings.append(pts)
    if not rings:
        return None
    try:
        # symmetric_difference gives even-odd semantics for multiple M...Z rings.
        geom = None
        for pts in rings:
            ring = Polygon(pts).buffer(0)
            if ring.is_empty:
                continue
            geom = ring if geom is None else geom.symmetric_difference(ring)
        if geom is None or geom.is_empty:
            return None
        return geom
    except Exception:
        return None


def _serialize_polygon(geom):
    def ring(coords):
        return 'M' + ' '.join(f'{x:.3f},{y:.3f}' for x, y in coords) + 'Z'

    parts = []
    geoms = [geom] if geom.geom_type == 'Polygon' else list(geom.geoms)
    for poly in geoms:
        if poly.geom_type != 'Polygon' or poly.is_empty:
            continue
        parts.append(ring(poly.exterior.coords))
        parts.extend(ring(interior.coords) for interior in poly.interiors)
    return ''.join(parts)


def _largest_components(geom, min_area):
    if geom.geom_type == 'Polygon':
        parts = [geom]
    elif geom.geom_type == 'MultiPolygon':
        parts = list(geom.geoms)
    else:
        return geom
    keep = [p for p in parts if p.area >= min_area]
    if not keep:
        keep = [max(parts, key=lambda p: p.area)] if parts else []
    if not keep:
        return geom
    from shapely.ops import unary_union
    return unary_union(keep)


def clean(D, feature, water):
    """Clean tiny polygon fragments, preserve map structure, and write an audit report.

    The callback arguments match the world-building helpers. This function operates
    on D in place and returns D. Coordinates use the map's reference-pixel space.
    """
    from shapely.geometry import LineString, Point
    from shapely.ops import nearest_points, unary_union

    paths = D.get('paths', [])
    parsed = {}
    changed = 0
    removed_fragments = 0
    # A tiny absolute threshold removes slivers while retaining small game features.
    min_fragment_area = 1.0
    for idx, row in enumerate(paths):
        if not isinstance(row, list) or len(row) < 7:
            continue
        geom = _parse_polygon(D, row[0])
        if geom is None:
            continue
        parsed[idx] = geom
        if geom.geom_type in ('Polygon', 'MultiPolygon'):
            parts = list(geom.geoms) if geom.geom_type == 'MultiPolygon' else [geom]
            cleaned = _largest_components(geom, min_fragment_area)
            removed_fragments += max(0, len(parts) - (len(cleaned.geoms) if cleaned.geom_type == 'MultiPolygon' else 1))
            if not cleaned.equals(geom):
                row[0] = _serialize_polygon(cleaned)
                changed += 1
                geom = cleaned
                parsed[idx] = cleaned
            row[6] = [round(v, 3) for v in geom.bounds]

    # Carve the visible street envelope and previous same-floor buildings from each footprint.
    road_masks = defaultdict(list)
    for row in paths:
        if len(row)<7 or row[5] not in ('street','lane','path','approach','urban-road') or not row[2]:
            continue
        if re.search(r'[CQASTcqast]',row[0]):continue
        pairs=re.findall(r'(-?[\d.]+),(-?[\d.]+)',row[0])
        if len(pairs)>1:
            road_masks[row[4]].append(LineString([(float(a),float(b)) for a,b in pairs]).buffer(float(row[2])/2+.6,join_style=1))
    masks={floor:unary_union(items) for floor,items in road_masks.items()}
    accepted=defaultdict(list)
    corrected_buildings=0
    for idx,row in enumerate(paths):
        if row[5]!='building' or idx not in parsed:continue
        original=parsed[idx];geom=original
        road=masks.get(row[4])
        if road is not None:geom=geom.difference(road)
        if accepted[row[4]]:
            from shapely.strtree import STRtree
            tree=STRtree(accepted[row[4]])
            nearby=[accepted[row[4]][int(j)] for j in tree.query(geom)]
            if nearby:geom=geom.difference(unary_union(nearby).buffer(.12))
        if not geom.is_empty:
            parts=[geom] if geom.geom_type=='Polygon' else [g for g in getattr(geom,'geoms',[]) if g.geom_type=='Polygon']
            parts=[g for g in parts if g.area>max(1,original.area*.04)]
            geom=unary_union(parts) if parts else original.difference(original)
        if geom.is_empty:
            row[0]='M0,0 0,0 0,0Z';row[6]=[0,0,0,0];parsed.pop(idx,None);corrected_buildings+=1;continue
        if not original.equals(geom):corrected_buildings+=1
        row[0]=_serialize_polygon(geom);row[6]=list(geom.bounds);parsed[idx]=geom
        accepted[row[4]].append(geom)

    buildings = [(idx, row, parsed[idx]) for idx, row in enumerate(paths)
                 if idx in parsed and len(row) > 5 and row[5] == 'building']
    floor_groups = defaultdict(list)
    for idx, row, geom in buildings:
        floor = row[4] if len(row) > 4 else 0
        floor_groups[floor].append((idx, geom))

    overlaps = []
    for floor, items in floor_groups.items():
        for pos, (i, a) in enumerate(items):
            for j, b in items[pos + 1:]:
                if not a.bounds or not b.bounds:
                    continue
                if a.bounds[2] < b.bounds[0] or b.bounds[2] < a.bounds[0] or a.bounds[3] < b.bounds[1] or b.bounds[3] < a.bounds[1]:
                    continue
                area = a.intersection(b).area
                if area > 0.05:
                    overlaps.append({'pathA': i, 'pathB': j, 'floor': floor, 'overlapArea': round(area, 3)})

    road_strokes = []
    for row in paths:
        if not row[2]:continue
        if len(row) < 6 or row[5] not in ('street', 'lane', 'path', 'approach'):
            continue
        # Include visible stroke envelopes only. Curved SVG forms are skipped.
        if not isinstance(row[0], str) or re.search(r'[CQASTcqast]', row[0]):
            continue
        nums = re.findall(r'[-+]?(?:\d+(?:\.\d*)?|\.\d+)(?:[eE][-+]?\d+)?', row[0])
        if len(nums) < 4 or len(nums) % 2:
            continue
        pts = [(float(nums[k]), float(nums[k + 1])) for k in range(0, len(nums), 2)]
        if len(pts) < 2:
            continue
        try:
            road_strokes.append((row, LineString(pts).buffer(max(0.5, float(row[2] or 0) / 2), cap_style='round', join_style='round')))
        except Exception:
            continue
    roads = unary_union([g for _, g in road_strokes]) if road_strokes else None
    road_conflicts = []
    if roads is not None:
        for idx, row, geom in buildings:
            area = geom.intersection(roads).area
            if area > 0.05:
                road_conflicts.append({'buildingPath': idx, 'roadArea': round(area, 3)})

    moved_pois = []
    for poi in D.get('pois', []):
        if poi.get('category') not in ('商店', '餐饮', '医疗'):
            continue
        try:
            point = Point(float(poi['x']), float(poi['y']))
        except (KeyError, TypeError, ValueError):
            continue
        nearest = None
        nearest_distance = float('inf')
        for idx, row, geom in buildings:
            if row[4] != poi.get('floor', 0):
                continue
            distance = point.distance(geom.boundary)
            if distance < nearest_distance:
                nearest, nearest_distance = geom, distance
        # Relocate only markers visibly displaced from their nearest facade.
        if nearest is not None and nearest_distance > 8:
            facade = nearest_points(nearest.boundary, point)[0]
            if nearest_distance <= 80:
                poi['x'], poi['y'] = round(facade.x, 3), round(facade.y, 3)
                poi['entrance'] = {'x': poi['x'], 'y': poi['y'], 'basis': 'inferred', 'uncertain': True}
                moved_pois.append(poi.get('id', poi.get('name', 'unknown')))

    report = {
        'schemaVersion': 2,
        'buildingFootprintsCorrected':corrected_buildings,
        'pathsScanned': len(paths),
        'polygonPathsParsed': len(parsed),
        'pathsChanged': changed,
        'tinyFragmentsRemoved': removed_fragments,
        'buildingCount': len(buildings),
        'buildingOverlapCount': len(overlaps),
        'buildingOverlaps': overlaps,
        'buildingRoadConflictCount': len(road_conflicts),
        'buildingRoadConflicts': road_conflicts,
        'commercialPoisMoved': moved_pois,
        'thresholds': {'fragmentAreaMapUnitsSquared': min_fragment_area, 'overlapAreaMapUnitsSquared': 0.05, 'poiFacadeDistanceMapUnits': 8, 'poiMaximumMoveMapUnits': 80},
        'limitations': [
            'Only straight numeric SVG M...Z polygon rings are edited. Curved or unsupported paths are skipped.',
            'Building floor uses tuple index 4. Index 3 is visual zoom level.',
            'Road conflict checks use visible stroke width and only street, lane, path, and approach kinds.',
            'POI facade placement uses the nearest same-floor building and does not infer entrances or source accuracy.',
            'The report is written when clean is called. This module does not invoke a rebuild or create a navigation graph.'
        ]
    }
    report_path = Path(__file__).resolve().parent / 'geometry-quality.json'
    report_path.write_text(json.dumps(report, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
    return D
