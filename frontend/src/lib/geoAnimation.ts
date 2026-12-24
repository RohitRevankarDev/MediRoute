import type { Junction, Position } from "@/lib/types";

const EARTH_RADIUS_METERS = 6_371_008.8;

export interface CityBounds {
  minLng: number;
  minLat: number;
  maxLng: number;
  maxLat: number;
  centerLng: number;
  centerLat: number;
}

export interface AnimatedPoint {
  lng: number;
  lat: number;
  bearingDeg: number;
}

function radians(degrees: number): number {
  return degrees * Math.PI / 180;
}

function segmentLengthMeters(start: Position, end: Position): number {
  const [startLng, startLat] = start;
  const [endLng, endLat] = end;
  const deltaLat = radians(endLat - startLat);
  const deltaLng = radians(endLng - startLng);
  const startLatitude = radians(startLat);
  const endLatitude = radians(endLat);
  const haversine =
    Math.sin(deltaLat / 2) ** 2 +
    Math.cos(startLatitude) * Math.cos(endLatitude) * Math.sin(deltaLng / 2) ** 2;
  const clampedHaversine = Math.max(0, Math.min(1, haversine));
  return 2 * EARTH_RADIUS_METERS * Math.atan2(
    Math.sqrt(clampedHaversine),
    Math.sqrt(1 - clampedHaversine),
  );
}

function bearingBetween(start: Position, end: Position): number {
  const [startLng, startLat] = start.map(radians) as Position;
  const [endLng, endLat] = end.map(radians) as Position;
  const deltaLng = endLng - startLng;
  const y = Math.sin(deltaLng) * Math.cos(endLat);
  const x = Math.cos(startLat) * Math.sin(endLat) -
    Math.sin(startLat) * Math.cos(endLat) * Math.cos(deltaLng);
  return (Math.atan2(y, x) * 180 / Math.PI + 360) % 360;
}

export function cumulativePolylineLengths(polyline: readonly Position[]): number[] {
  if (polyline.length === 0) return [];
  const lengths = [0];
  for (let index = 1; index < polyline.length; index += 1) {
    lengths.push(lengths[index - 1] + segmentLengthMeters(polyline[index - 1], polyline[index]));
  }
  return lengths;
}

export function pointAtProgress(polyline: readonly Position[], progress: number): AnimatedPoint | null {
  if (polyline.length === 0) return null;
  if (polyline.length === 1) {
    return { lng: polyline[0][0], lat: polyline[0][1], bearingDeg: 0 };
  }

  const lengths = cumulativePolylineLengths(polyline);
  const totalLength = lengths[lengths.length - 1];
  const targetLength = totalLength * Math.max(0, Math.min(1, progress));
  let segmentIndex = 0;
  while (segmentIndex < lengths.length - 2 && lengths[segmentIndex + 1] < targetLength) {
    segmentIndex += 1;
  }

  const segmentLength = lengths[segmentIndex + 1] - lengths[segmentIndex];
  const segmentProgress = segmentLength === 0
    ? 0
    : (targetLength - lengths[segmentIndex]) / segmentLength;
  const start = polyline[segmentIndex];
  const end = polyline[segmentIndex + 1];
  return {
    lng: start[0] + (end[0] - start[0]) * segmentProgress,
    lat: start[1] + (end[1] - start[1]) * segmentProgress,
    bearingDeg: bearingBetween(start, end),
  };
}

export function polylinePrefix(polyline: readonly Position[], progress: number): Position[] {
  if (polyline.length === 0) return [];
  if (polyline.length === 1) return [[polyline[0][0], polyline[0][1]]];

  const lengths = cumulativePolylineLengths(polyline);
  const totalLength = lengths[lengths.length - 1];
  const targetLength = totalLength * Math.max(0, Math.min(1, progress));
  if (targetLength <= 0) return [[polyline[0][0], polyline[0][1]]];

  const result = polyline
    .filter((_, index) => lengths[index] < targetLength)
    .map(([lng, lat]) => [lng, lat] as Position);
  const end = pointAtProgress(polyline, progress);
  if (end) result.push([end.lng, end.lat]);
  return result.length > 1 ? result : [[polyline[0][0], polyline[0][1]], [end?.lng ?? polyline[0][0], end?.lat ?? polyline[0][1]]];
}

export function smoothBearing(current: number, target: number, amount = 0.22): number {
  const delta = ((target - current + 540) % 360) - 180;
  return (current + delta * Math.max(0, Math.min(1, amount)) + 360) % 360;
}

export function cityBoundsFromJunctions(junctions: readonly Junction[]): CityBounds | null {
  if (junctions.length === 0) return null;
  const bounds = junctions.reduce(
    (result, junction) => ({
      minLng: Math.min(result.minLng, junction.lng),
      minLat: Math.min(result.minLat, junction.lat),
      maxLng: Math.max(result.maxLng, junction.lng),
      maxLat: Math.max(result.maxLat, junction.lat),
    }),
    {
      minLng: junctions[0].lng,
      minLat: junctions[0].lat,
      maxLng: junctions[0].lng,
      maxLat: junctions[0].lat,
    },
  );
  return {
    ...bounds,
    centerLng: (bounds.minLng + bounds.maxLng) / 2,
    centerLat: (bounds.minLat + bounds.maxLat) / 2,
  };
}

export function cityBoundsAround(lat: number, lng: number, radiusKm = 28): CityBounds {
  const latDelta = radiusKm / 111.32;
  const lngDelta = radiusKm / (111.32 * Math.max(Math.cos(radians(lat)), 0.01));
  return {
    minLng: lng - lngDelta,
    minLat: lat - latDelta,
    maxLng: lng + lngDelta,
    maxLat: lat + latDelta,
    centerLng: lng,
    centerLat: lat,
  };
}
