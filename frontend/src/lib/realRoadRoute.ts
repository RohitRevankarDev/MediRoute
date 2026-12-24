import type { Position, RouteResult, TurnInstruction } from "@/lib/types";
import { api } from "@/lib/api";

export interface RealRoadAlternative {
  etaMins: number;
  distanceKm: number;
  polyline: Position[];
  via: string;
}

export interface RealRoadRoute {
  route: RouteResult;
  alternate: RealRoadAlternative | null;
  via: string;
}

interface Coordinate {
  lat: number;
  lng: number;
}

interface OsrmStep {
  distance?: number;
  name?: string;
  maneuver?: {
    type?: string;
    modifier?: string;
  };
}

interface OsrmRoute {
  distance?: number;
  duration?: number;
  geometry?: { coordinates?: unknown };
  legs?: Array<{ steps?: OsrmStep[] }>;
}

const ROUTE_CACHE_TTL_MS = 120_000;
const routeCache = new Map<string, { route: RealRoadRoute; expiresAt: number }>();
const inFlightRoutes = new Map<string, Promise<RealRoadRoute | null>>();

function rounded(value: number): string {
  return value.toFixed(5);
}

function formatDistance(meters: number): string {
  return meters >= 1000 ? `${(meters / 1000).toFixed(1)} km` : `${Math.round(meters)} m`;
}

function instructionForStep(step: OsrmStep): string {
  const type = step.maneuver?.type ?? "";
  const modifier = step.maneuver?.modifier ?? "";
  const road = step.name?.trim();
  const distance = formatDistance(step.distance ?? 0);

  if (type === "arrive") return "Arrive at destination";
  if (type === "depart" && !modifier.includes("left") && !modifier.includes("right")) {
    return `Head straight on ${road || "the road"} · ${distance}`;
  }
  if (modifier.includes("left")) return `Turn left onto ${road || "the road"} · ${distance}`;
  if (modifier.includes("right")) return `Turn right onto ${road || "the road"} · ${distance}`;
  return `Head straight on ${road || "the road"} · ${distance}`;
}

function routeFromOsrm(route: OsrmRoute): RouteResult | null {
  const coordinates = route.geometry?.coordinates;
  if (
    typeof route.distance !== "number" ||
    typeof route.duration !== "number" ||
    !Array.isArray(coordinates) ||
    coordinates.length < 2
  ) return null;

  const polyline = coordinates.flatMap((coordinate): [number, number][] => {
    if (
      !Array.isArray(coordinate) ||
      typeof coordinate[0] !== "number" ||
      typeof coordinate[1] !== "number"
    ) return [];
    return [[coordinate[0], coordinate[1]]];
  });
  if (polyline.length < 2) return null;

  const steps = route.legs?.flatMap((leg) => leg.steps ?? []) ?? [];
  const turns: TurnInstruction[] = steps.map((step, index) => {
    const road = step.name?.trim() || "Road";
    return {
      maneuver: `${step.maneuver?.type ?? "continue"} ${step.maneuver?.modifier ?? "straight"}`,
      junctionId: index,
      junctionName: road,
      distanceMeters: step.distance ?? 0,
      instructionText: instructionForStep(step),
    };
  });

  return {
    reachable: true,
    engineMode: "DIJKSTRA",
    nodeIds: [],
    edgeIds: [],
    polyline,
    etaMins: route.duration / 60,
    distanceKm: route.distance / 1000,
    nodesExplored: 0,
    computeMs: 0,
    turns,
  };
}

async function fetchOsrmRoute(from: Coordinate, to: Coordinate): Promise<RealRoadRoute | null> {
  let traffic;
  try {
    traffic = await api.trafficRoute(from, to);
  } catch {
    return null;
  }
  const trafficPolyline: Position[] = traffic.routeCoords.map(([lat, lng]) => [lng, lat]);
  if (trafficPolyline.length < 2) return null;
  const trafficRoute: RouteResult = {
    reachable: true,
    engineMode: "DIJKSTRA",
    nodeIds: [],
    edgeIds: [],
    polyline: trafficPolyline,
    etaMins: traffic.liveDurationSeconds / 60,
    distanceKm: traffic.distanceMeters / 1000,
    nodesExplored: 0,
    computeMs: 0,
    turns: [],
    trafficSource: traffic.trafficSource,
    trafficDelaySeconds: traffic.trafficDelaySeconds,
    noTrafficDurationSeconds: traffic.noTrafficDurationSeconds,
    trafficLevel: traffic.trafficLevel,
    trafficSegments: traffic.trafficSegments,
  };
  const controller = new AbortController();
  const timeout = setTimeout(() => controller.abort(), 4000);
  const coordinates = `${from.lng},${from.lat};${to.lng},${to.lat}`;
  const url = `https://router.project-osrm.org/route/v1/driving/${coordinates}?overview=full&geometries=geojson&alternatives=true&steps=true`;

  try {
    const response = await fetch(url, {
      signal: controller.signal,
      headers: { Accept: "application/json" },
    });
    if (!response.ok) return { route: trafficRoute, alternate: null, via: "" };
    const result = await response.json() as { code?: string; routes?: OsrmRoute[] };
    if (result.code !== "Ok" || !Array.isArray(result.routes)) {
      return { route: trafficRoute, alternate: null, via: "" };
    }
    const primaryRoute = result.routes[0] ?? {};
    const osrmRoute = routeFromOsrm(primaryRoute);
    const route: RouteResult = {
      ...trafficRoute,
      ...(osrmRoute ? { turns: osrmRoute.turns } : {}),
    };
    const alternateRoute = result.routes[1];
    const via = [...new Set((primaryRoute.legs ?? [])
      .flatMap((leg) => leg.steps ?? [])
      .map((step) => step.name?.trim())
      .filter((name): name is string => Boolean(name)))].slice(0, 3).join(" → ");
    const alternate = alternateRoute ? routeFromOsrm(alternateRoute) : null;
    return {
      route,
      via,
      alternate: alternate && alternateRoute
        ? {
            etaMins: osrmRoute && osrmRoute.etaMins > 0
              ? route.etaMins * alternate.etaMins / osrmRoute.etaMins
              : alternate.etaMins,
          distanceKm: alternate.distanceKm,
          polyline: alternate.polyline,
          via: [...new Set((alternateRoute.legs ?? [])
            .flatMap((leg) => leg.steps ?? [])
            .map((step) => step.name?.trim())
            .filter((name): name is string => Boolean(name)))].slice(0, 3).join(" → "),
        }
        : null,
    };
  } catch {
    return { route: trafficRoute, alternate: null, via: "" };
  } finally {
    clearTimeout(timeout);
  }
}

export function getRealRoadRoute(from: Coordinate, to: Coordinate): Promise<RealRoadRoute | null> {
  if (
    !Number.isFinite(from.lat) || !Number.isFinite(from.lng) ||
    !Number.isFinite(to.lat) || !Number.isFinite(to.lng) ||
    Math.abs(from.lat) > 90 || Math.abs(to.lat) > 90 ||
    Math.abs(from.lng) > 180 || Math.abs(to.lng) > 180
  ) return Promise.resolve(null);

  const key = `${rounded(from.lng)},${rounded(from.lat)}:${rounded(to.lng)},${rounded(to.lat)}`;
  const cached = routeCache.get(key);
  if (cached && cached.expiresAt > Date.now()) return Promise.resolve(cached.route);
  if (cached) routeCache.delete(key);
  const inFlight = inFlightRoutes.get(key);
  if (inFlight) return inFlight;

  const request = fetchOsrmRoute(from, to).then((result) => {
    if (result) routeCache.set(key, { route: result, expiresAt: Date.now() + ROUTE_CACHE_TTL_MS });
    return result;
  }).finally(() => inFlightRoutes.delete(key));
  inFlightRoutes.set(key, request);
  return request;
}
