"use client";

import {
  Map as MapLibreMap,
  Marker,
  setWorkerUrl,
  type GeoJSONSource,
  type FilterSpecification,
  type ErrorEvent,
  type MapLayerMouseEvent,
  type MapMouseEvent,
} from "maplibre-gl";
import { Compass, Layers, LocateFixed, Moon, Plus, Rotate3D, Sun, Waves, X } from "lucide-react";
import { useCallback, useEffect, useRef, useState } from "react";
import { api, getTrafficTileUrlTemplate } from "@/lib/api";
import { calmGuidanceForEta } from "@/lib/calmGuidance";
import { driverProfileForUnit } from "@/lib/driverProfiles";
import { formatDispatchStatus } from "@/lib/dispatchStatus";
import type { RealRoadAlternative } from "@/lib/realRoadRoute";
import {
  cumulativePolylineLengths,
  cityBoundsFromJunctions,
  pointAtProgress,
  polylinePrefix,
  smoothBearing,
  type AnimatedPoint,
} from "@/lib/geoAnimation";
import type {
  ActiveAssignment,
  CityState,
  DispatchRequest,
  Facility,
  FleetUnit,
  Position,
  PriorityTier,
  Road,
  RouteResult,
  RerouteAlert,
  TrackPayload,
  TrafficSegment,
  UnitStatus,
} from "@/lib/types";

type MapMode = "patient" | "control";

interface CityMapProps {
  mode: MapMode;
  snapshot: CityState | null;
  routePreview: RouteResult | null;
  routePreviewName?: string;
  routePreviewAlternate?: RealRoadAlternative | null;
  routePreviewVia?: string;
  routePreviewLeg2?: RouteResult | null;
  onClearRoute?: () => void;
  selectedRequestId: number | null;
  trackingDispatch?: TrackPayload | null;
  patientLocation: { lat: number; lng: number } | null;
  locationAccuracyMeters?: number | null;
  rerouteAlert: RerouteAlert | null;
  followUnitId?: number | null;
  onFollowChange?: (unitId: number | null) => void;
  onTrackingProgressChange?: (progress: number) => void;
  onMapLocationChange: (lat: number, lng: number) => void;
  onRoadUpdate: (roadId: number, body: { isBlocked?: boolean; trafficMultiplier?: number }) => void;
  onCapacityUpdate: (facilityId: number, body: { icuBeds?: number; markStale?: boolean }) => void;
  onUnitStatusUpdate: (unitId: number, status: UnitStatus) => void;
  onAssignmentSelect: (assignment: ActiveAssignment) => void;
}

type GeoFeature<P extends Record<string, string | number | boolean | null>> = {
  type: "Feature";
  geometry:
    | { type: "LineString"; coordinates: Position[] }
    | { type: "Point"; coordinates: Position };
  properties: P;
};

type GeoCollection<P extends Record<string, string | number | boolean | null>> = {
  type: "FeatureCollection";
  features: GeoFeature<P>[];
};

interface FleetAnimation {
  marker: Marker;
  button: HTMLButtonElement;
  route: RouteResult | null;
  routeSignature: string;
  routeStartSimMin: number;
  phaseKey: string;
  bearingDeg: number;
  transitionFrom: Position | null;
  transitionStartedAt: number;
  unitClass: FleetUnit["unitClass"];
  priorityTier: PriorityTier | null;
}

const DAY_STYLE = "https://tiles.openfreemap.org/styles/liberty";
const NIGHT_STYLE = "https://tiles.openfreemap.org/styles/dark";
const FALLBACK_RASTER_STYLE = {
  version: 8 as const,
  sources: {
    openstreetmap: {
      type: "raster" as const,
      tiles: ["https://tile.openstreetmap.org/{z}/{x}/{y}.png"],
      tileSize: 256,
      attribution: "© OpenStreetMap contributors",
    },
  },
  layers: [{ id: "openstreetmap-raster", type: "raster" as const, source: "openstreetmap" }],
};
let workerUrlConfigured = false;
const EMPTY_COLLECTION: GeoCollection<Record<string, string | number | boolean | null>> = {
  type: "FeatureCollection",
  features: [],
};

function lineCollection(
  features: GeoFeature<Record<string, string | number | boolean | null>>[],
): GeoCollection<Record<string, string | number | boolean | null>> {
  return { type: "FeatureCollection", features };
}

function sourceData(map: MapLibreMap, sourceId: string, data: GeoCollection<Record<string, string | number | boolean | null>>) {
  const source = map.getSource(sourceId) as GeoJSONSource | undefined;
  if (source) source.setData(data);
}

function roadFeature(road: Road): GeoFeature<Record<string, string | number | boolean | null>> | null {
  if (road.geometry.length < 2) return null;
  return {
    type: "Feature",
    geometry: { type: "LineString", coordinates: road.geometry },
    properties: {
      id: road.id,
      name: road.name,
      trafficMultiplier: road.trafficMultiplier,
      isBlocked: road.isBlocked,
      roadType: road.roadType,
    },
  };
}

function routeFeature(
  route: RouteResult | null,
  requestId: number,
  leg: number,
): GeoFeature<Record<string, string | number | boolean | null>> | null {
  if (!route?.reachable || route.polyline.length < 2) return null;
  return {
    type: "Feature",
    geometry: { type: "LineString", coordinates: route.polyline },
    properties: { requestId, leg },
  };
}

function markerElement(text: string, className: string, label: string): HTMLButtonElement {
  const element = document.createElement("button");
  element.type = "button";
  element.className = `map-marker ${className}`;
  element.textContent = text;
  element.setAttribute("aria-label", label);
  return element;
}

function fleetMarkerElement(unit: FleetUnit, request: DispatchRequest | undefined): HTMLButtonElement {
  const element = document.createElement("button");
  element.type = "button";
  const priorityClass = request?.priorityTier === "P1"
    ? " is-priority-p1"
    : request?.priorityTier === "P2"
      ? " is-priority-p2"
      : "";
  element.className = `fleet-marker fleet-${unit.unitClass.toLowerCase()}${unit.status === "OFFLINE" ? " is-offline" : ""}${unit.status === "IDLE" ? " is-idle" : " is-moving"}${priorityClass}`;
  element.dataset.unitId = String(unit.id);
  element.setAttribute("aria-label", `${unit.callSign}, ${unit.status}${request ? `, ${request.priorityTier}` : ""}`);
  const symbol = unit.unitClass === "MED_COURIER"
    ? `<svg viewBox="0 0 48 36" aria-hidden="true"><circle cx="10" cy="27" r="5" /><circle cx="38" cy="27" r="5" /><path d="M10 27l8-12h8l6 12H20l-4-8m10-4h5l4 7h3M21 11h7" /><rect class="courier-box" x="27" y="5" width="13" height="10" rx="2" /><path class="symbol-cross" d="M33.5 7v6m-3-3h6" /></svg>`
    : unit.unitClass === "ALS_AMB"
      ? `<svg viewBox="0 0 48 36" aria-hidden="true"><path d="M5 11h24l7 8h7v10H5z" /><path d="M29 12v8h9l-6-8z" /><circle cx="14" cy="29" r="4" /><circle cx="35" cy="29" r="4" /><rect class="symbol-lightbar" x="14" y="7" width="13" height="4" rx="2" /><path class="symbol-cross" d="M17 20v7m-3.5-3.5h7" /></svg>`
      : `<svg viewBox="0 0 48 36" aria-hidden="true"><path d="M5 12h24l7 8h7v10H5z" /><path d="M29 13v8h9l-6-8z" /><circle cx="14" cy="29" r="4" /><circle cx="35" cy="29" r="4" /><rect class="symbol-cargo" x="18" y="15" width="9" height="9" rx="1.5" /><path class="symbol-cross" d="M22.5 17v5m-2.5-2.5h5" /></svg>`;
  element.innerHTML = `<span class="unit-beacon" aria-hidden="true"></span><span class="unit-icon-rotator">${symbol}</span>`;
  element.title = `${unit.callSign} · ${unit.status}${request ? ` · ${request.priorityTier}` : ""}`;
  return element;
}

function overlayElement(className: string, label: string, button = false): HTMLElement {
  const element = document.createElement(button ? "button" : "div");
  if (button) (element as HTMLButtonElement).type = "button";
  element.className = className;
  element.setAttribute("aria-label", label);
  return element;
}

function facilityCoordinates(facility: Facility, snapshot: CityState): Position | null {
  const junction = snapshot.junctions.find((entry) => entry.id === facility.junctionId);
  return junction ? [junction.lng, junction.lat] : null;
}

function routeTraffic(route: RouteResult, roads: readonly Road[]): "free" | "moderate" | "heavy" {
  const routeRoads = new Set(route.edgeIds);
  const multipliers = roads.filter((road) => routeRoads.has(road.id));
  if (multipliers.some((road) => road.isBlocked || road.trafficMultiplier > 2.2)) return "heavy";
  if (multipliers.some((road) => road.trafficMultiplier > 1.3)) return "moderate";
  return "free";
}

function lineFeatureFromPolyline(
  polyline: Position[],
  properties: Record<string, string | number | boolean | null>,
): GeoFeature<Record<string, string | number | boolean | null>> | null {
  if (polyline.length < 2) return null;
  return { type: "Feature", geometry: { type: "LineString", coordinates: polyline }, properties };
}

function polylineSuffix(polyline: Position[], progress: number): Position[] {
  if (polyline.length < 2) return polyline;
  const lengths = cumulativePolylineLengths(polyline);
  const targetLength = lengths[lengths.length - 1] * Math.max(0, Math.min(1, progress));
  const splitIndex = lengths.findIndex((length) => length >= targetLength);
  const split = pointAtProgress(polyline, progress);
  if (!split) return [];
  return [
    [split.lng, split.lat],
    ...polyline.slice(Math.max(1, splitIndex)),
  ];
}

function trafficSegmentFeatures(
  polyline: Position[],
  segments: TrafficSegment[] | null | undefined,
  properties: Record<string, string | number | boolean | null> = {},
): GeoFeature<Record<string, string | number | boolean | null>>[] {
  if (polyline.length < 2 || !segments?.length) return [];
  return segments.flatMap((segment) => {
    const start = Math.max(0, Math.min(polyline.length - 1, segment.startIdx));
    const end = Math.max(start, Math.min(polyline.length - 1, segment.endIdx));
    const coordinates = polyline.slice(start, end + 1);
    if (coordinates.length < 2) return [];
    return [{
      type: "Feature" as const,
      geometry: { type: "LineString" as const, coordinates },
      properties: { ...properties, trafficCategory: segment.category },
    }];
  });
}

function remainingTrafficFeatures(
  polyline: Position[],
  progress: number,
  segments: TrafficSegment[] | null | undefined,
  requestId: number,
): GeoFeature<Record<string, string | number | boolean | null>>[] {
  if (polyline.length < 2 || !segments?.length) return [];
  const lengths = cumulativePolylineLengths(polyline);
  const totalLength = lengths[lengths.length - 1] ?? 0;
  const traveledLength = totalLength * Math.max(0, Math.min(1, progress));
  return segments.flatMap((segment) => {
    const start = Math.max(0, Math.min(polyline.length - 1, segment.startIdx));
    const end = Math.max(start, Math.min(polyline.length - 1, segment.endIdx));
    if (end <= start || (lengths[end] ?? 0) <= traveledLength) return [];
    const segmentPath = polyline.slice(start, end + 1);
    const segmentStartLength = lengths[start] ?? 0;
    const segmentEndLength = lengths[end] ?? segmentStartLength;
    const segmentProgress = segmentEndLength <= segmentStartLength
      ? 0
      : Math.max(0, Math.min(1, (traveledLength - segmentStartLength) / (segmentEndLength - segmentStartLength)));
    const remaining = traveledLength > segmentStartLength
      ? polylineSuffix(segmentPath, segmentProgress)
      : segmentPath;
    const feature = lineFeatureFromPolyline(remaining, {
      requestId,
      trafficCategory: segment.category,
    });
    return feature ? [feature] : [];
  });
}

function trackingMarkerElement(dispatch: TrackPayload): HTMLElement {
  const marker = document.createElement("div");
  marker.className = "tracking-ambulance-map-marker";
  const status = dispatch.workflowStatus ?? dispatch.status;
  marker.setAttribute("aria-label", `Live ambulance position · ${formatDispatchStatus(status)}`);
  if (["ARRIVED", "HOSPITAL_ARRIVED", "COMPLETED"].includes(status ?? "")) {
    const label = status === "ARRIVED" ? "At pickup · Crew with patient"
      : status === "COMPLETED" ? "Trip completed" : "At hospital ER";
    marker.classList.add(status === "HOSPITAL_ARRIVED" ? "is-hospital-arrived" : "is-pickup-arrived");
    marker.innerHTML = `<span class="tracking-map-vehicle" aria-hidden="true"><svg viewBox="0 0 24 24" fill="none"><path d="M3 7.5h11.5v10H3zM14.5 11h3.8l2.7 3v3.5h-6.5z" stroke="currentColor" stroke-width="1.8" stroke-linejoin="round"/><circle cx="7" cy="18" r="2" fill="currentColor"/><circle cx="18" cy="18" r="2" fill="currentColor"/></svg></span><span class="tracking-map-pill"><b>${label}</b></span>`;
    return marker;
  }
  const eta = dispatch.remainingEtaSeconds === null
    ? "ETA updating"
    : `${Math.ceil(dispatch.remainingEtaSeconds / 60)} min`;
  const distance = dispatch.remainingDistanceKm === null ? "— km" : `${dispatch.remainingDistanceKm.toFixed(1)} km`;
  const drivingEtaSeconds = (dispatch.initialEtaSeconds ?? 0) * Math.max(0.01, 1 - (dispatch.routeProgress ?? 0));
  const speed = dispatch.remainingDistanceKm !== null && drivingEtaSeconds > 0
    ? `${Math.round(dispatch.remainingDistanceKm / (drivingEtaSeconds / 3600))} km/h`
    : "— km/h";
  const traffic = dispatch.trafficLevel === "HEAVY" || dispatch.trafficLevel === "SEVERE"
    ? "Heavy traffic" : dispatch.trafficLevel === "MODERATE" ? "Moderate traffic" : "Clear traffic";
  marker.innerHTML = `<span class="tracking-map-vehicle" aria-hidden="true"><svg viewBox="0 0 24 24" fill="none"><path d="M3 7.5h11.5v10H3zM14.5 11h3.8l2.7 3v3.5h-6.5z" stroke="currentColor" stroke-width="1.8" stroke-linejoin="round"/><circle cx="7" cy="18" r="2" fill="currentColor"/><circle cx="18" cy="18" r="2" fill="currentColor"/><path d="M7.5 10.5h3.5M9.25 8.75v3.5" stroke="currentColor" stroke-width="1.4" stroke-linecap="round"/></svg></span><span class="tracking-map-pill"><b>${traffic}</b><span>${eta} · ${distance} · ${speed}</span></span>`;
  return marker;
}

function unitCoordinates(unit: FleetUnit, snapshot: CityState): Position | null {
  const junction = snapshot.junctions.find((entry) => entry.id === unit.currentJunctionId);
  return junction ? [junction.lng, junction.lat] : null;
}

function activeRouteFor(
  selectedRequestId: number | null,
  snapshot: CityState,
): ActiveAssignment | undefined {
  return snapshot.activeAssignments.find((assignment) => assignment.requestId === selectedRequestId);
}

function addLayers(map: MapLibreMap, trafficTilesVisible: boolean): void {
  if (!map.isStyleLoaded()) return;
  const addGeoSource = (id: string) => {
    if (!map.getSource(id)) {
      map.addSource(id, {
        type: "geojson",
        data: EMPTY_COLLECTION,
        ...(id === "medroute-unit-trails" ? { lineMetrics: true } : {}),
      });
    }
  };

  addGeoSource("medroute-roads");
  addGeoSource("medroute-routes");
  addGeoSource("medroute-ghost");
  addGeoSource("medroute-route-alternative");
  addGeoSource("medroute-unit-trails");
  addGeoSource("medroute-tracking-remaining");
  addGeoSource("medroute-tracking-traveled");
  const firstLabel = map.getStyle().layers?.find((layer) => layer.type === "symbol")?.id;
  try {
    if (!map.getSource("medroute-traffic-tiles")) {
      map.addSource("medroute-traffic-tiles", {
        type: "raster",
        tiles: [getTrafficTileUrlTemplate()],
        tileSize: 256,
        attribution: "Traffic © TomTom",
      });
    }
    if (!map.getLayer("live-traffic-tiles")) {
      map.addLayer({
        id: "live-traffic-tiles",
        type: "raster",
        source: "medroute-traffic-tiles",
        layout: { visibility: trafficTilesVisible ? "visible" : "none" },
        paint: { "raster-opacity": 0.55 },
      }, firstLabel);
    }
  } catch (error) {
    console.error("[MapLibre] optional traffic overlay could not be added", error);
  }

  const addLine = (
    id: string,
    color: string,
    width: number,
    filter?: FilterSpecification,
    dash?: number[],
    opacity = 0.94,
  ) => {
    if (map.getLayer(id)) return;
    const source = id === "reroute-ghost"
      ? "medroute-ghost"
      : id === "route-alternative"
        ? "medroute-route-alternative"
      : id.startsWith("dispatch-")
        ? "medroute-routes"
        : id === "tracking-route-remaining"
          ? "medroute-tracking-remaining"
          : id === "tracking-route-traveled"
            ? "medroute-tracking-traveled"
            : id === "traffic-aware-route"
              ? "medroute-routes"
              : id === "tracking-traffic-remaining"
                ? "medroute-tracking-remaining"
        : id === "unit-trails"
          ? "medroute-unit-trails"
          : "medroute-roads";
    map.addLayer({
      id,
      type: "line",
      source,
      ...(filter ? { filter } : {}),
      paint: {
        "line-color": color,
        "line-width": width,
        "line-opacity": opacity,
        ...(dash ? { "line-dasharray": dash } : {}),
      },
      layout: {
        "line-join": "round",
        "line-cap": "round",
      },
    }, firstLabel);
  };

  addLine("traffic-casing", "#101827", 7, undefined, undefined, 0.4);
  addLine("traffic-free", "#10b981", 4, ["all", ["==", ["get", "isBlocked"], false], ["<=", ["get", "trafficMultiplier"], 1.3]], undefined, 0.94);
  addLine("traffic-moderate", "#f59e0b", 5, ["all", ["==", ["get", "isBlocked"], false], [">", ["get", "trafficMultiplier"], 1.3], ["<=", ["get", "trafficMultiplier"], 2.2]], undefined, 0.95);
  addLine("traffic-heavy", "#ef4444", 6, ["all", ["==", ["get", "isBlocked"], false], [">", ["get", "trafficMultiplier"], 2.2]], undefined, 0.97);
  addLine("traffic-blocked", "#dc2626", 6, ["==", ["get", "isBlocked"], true], [1.5, 1.5], 0.98);
  addLine("reroute-ghost", "#94a3b8", 5, ["==", ["get", "ghost"], true], [2, 2], 0.48);
  addLine("route-alternative", "#a78bfa", 4, undefined, [2, 1.5], 0.78);
  addLine("dispatch-leg1", "#22d3ee", 6, ["==", ["get", "leg"], 1], [1.4, 1.1], 0.98);
  addLine("dispatch-leg2", "#10b981", 6, ["==", ["get", "leg"], 2], undefined, 0.98);
  addLine("tracking-route-remaining", "#78c8a9", 5, undefined, [1.6, 1.2], 0.78);
  addLine("tracking-route-traveled", "#07835f", 6, undefined, undefined, 0.98);
  addLine("traffic-aware-route", "#10b981", 6, ["has", "trafficCategory"], undefined, 0.98);
  if (!map.getLayer("tracking-traffic-remaining")) {
    map.addLayer({
      id: "tracking-traffic-remaining",
      type: "line",
      source: "medroute-tracking-remaining",
      filter: ["has", "trafficCategory"],
      paint: {
        "line-color": [
          "match", ["get", "trafficCategory"],
          "SEVERE", "#b91c1c",
          "HEAVY", "#ef4444",
          "MODERATE", "#f59e0b",
          "#10b981",
        ],
        "line-width": 6,
        "line-opacity": 0.98,
      },
      layout: { "line-join": "round", "line-cap": "round" },
    }, firstLabel);
  }
  if (!map.getLayer("unit-trails")) {
    map.addLayer({
      id: "unit-trails",
      type: "line",
      source: "medroute-unit-trails",
      paint: {
        "line-gradient": [
          "interpolate",
          ["linear"],
          ["line-progress"],
          0,
          "rgba(148,163,184,0.04)",
          1,
          ["match", ["get", "unitClass"], "ALS_AMB", "#fb7185", "BLS_AMB", "#fbbf24", "MED_COURIER", "#c084fc", "#94a3b8"],
        ],
        "line-width": 4,
        "line-opacity": 0.85,
      },
      layout: { "line-join": "round", "line-cap": "round" },
    }, firstLabel);
  }
  if (!map.getLayer("dispatch-leg1-hitbox")) {
    map.addLayer({
      id: "dispatch-leg1-hitbox",
      type: "line",
      source: "medroute-routes",
      paint: { "line-color": "#ffffff", "line-opacity": 0.01, "line-width": 20 },
    }, firstLabel);
  }
}

export default function CityMap({
  mode,
  snapshot,
  routePreview,
  routePreviewName = "Selected destination",
  routePreviewAlternate = null,
  routePreviewVia = "",
  routePreviewLeg2 = null,
  onClearRoute,
  selectedRequestId,
  trackingDispatch = null,
  patientLocation,
  locationAccuracyMeters = null,
  rerouteAlert,
  followUnitId = null,
  onFollowChange,
  onMapLocationChange,
  onRoadUpdate,
  onCapacityUpdate,
  onUnitStatusUpdate,
  onAssignmentSelect,
  onTrackingProgressChange,
}: CityMapProps) {
  const containerRef = useRef<HTMLDivElement | null>(null);
  const mapRef = useRef<MapLibreMap | null>(null);
  const styleInitializedRef = useRef(false);
  const fallbackAppliedRef = useRef(false);
  const markersRef = useRef(new Map<string, Marker>());
  const unitAnimationsRef = useRef(new Map<number, FleetAnimation>());
  const trackingMarkerRef = useRef<Marker | null>(null);
  const animationFrameRef = useRef<number | null>(null);
  const simulationClockRef = useRef({ simClockMin: 0, speed: 1, running: false, updatedAt: 0 });
  const phaseStartRef = useRef(new Map<number, { phaseKey: string; simClockMin: number }>());
  const lastTrackingProgressRef = useRef(0);
  const refreshSourcesRef = useRef<() => void>(() => undefined);
  const ensureBuildingsRef = useRef<(map: MapLibreMap, visible: boolean) => void>(() => undefined);
  const buildingsVisibleRef = useRef(false);
  const callbacksRef = useRef({
    onMapLocationChange,
    onRoadUpdate,
    onCapacityUpdate,
    onUnitStatusUpdate,
    onAssignmentSelect,
    onFollowChange,
    onTrackingProgressChange,
  });
  const [mapReady, setMapReady] = useState(false);
  const [styleMode, setStyleMode] = useState<"day" | "night">("day");
  const appliedStyleRef = useRef<"day" | "night">("day");
  const [tilted, setTilted] = useState(false);
  const [showDispatchGrid, setShowDispatchGrid] = useState(false);
  const [buildingsVisible, setBuildingsVisible] = useState(false);
  const [selectedRoad, setSelectedRoad] = useState<Road | null>(null);
  const [selectedFacility, setSelectedFacility] = useState<Facility | null>(null);
  const [selectedUnit, setSelectedUnit] = useState<FleetUnit | null>(null);
  const [mapError, setMapError] = useState<string | null>(null);
  const [now, setNow] = useState(() => Date.now());
  const [ghostVisible, setGhostVisible] = useState(false);
  const [contactToast, setContactToast] = useState("");
  const [trafficTilesVisible, setTrafficTilesVisible] = useState(false);
  const [trafficTilesEnabled, setTrafficTilesEnabled] = useState(false);
  const [trafficStatusError, setTrafficStatusError] = useState("");
  const [layersOpen, setLayersOpen] = useState(false);
  const [mapBearing, setMapBearing] = useState(0);
  const [trackingSheetHeight, setTrackingSheetHeight] = useState(0);
  const trafficTilesVisibleRef = useRef(trafficTilesVisible);
  trafficTilesVisibleRef.current = trafficTilesVisible;

  useEffect(() => {
    if (mode !== "patient" || !trackingDispatch) {
      setTrackingSheetHeight(0);
      return;
    }
    const panel = document.querySelector<HTMLElement>(".patient-panel-tracking");
    if (!panel) return;
    const updateLayout = () => {
      setTrackingSheetHeight(panel.getBoundingClientRect().height);
      mapRef.current?.resize();
    };
    updateLayout();
    const observer = new ResizeObserver(updateLayout);
    observer.observe(panel);
    window.addEventListener("resize", updateLayout);
    window.visualViewport?.addEventListener("resize", updateLayout);
    return () => {
      observer.disconnect();
      window.removeEventListener("resize", updateLayout);
      window.visualViewport?.removeEventListener("resize", updateLayout);
    };
  }, [mode, trackingDispatch?.requestId]);

  useEffect(() => {
    if (mode !== "patient" || !trackingDispatch) {
      setTrackingSheetHeight(0);
      return;
    }
    const panel = document.querySelector<HTMLElement>(".patient-panel-tracking");
    if (!panel) return;
    const updateLayout = () => {
      setTrackingSheetHeight(panel.getBoundingClientRect().height);
      mapRef.current?.resize();
    };
    updateLayout();
    const observer = new ResizeObserver(updateLayout);
    observer.observe(panel);
    window.addEventListener("resize", updateLayout);
    window.visualViewport?.addEventListener("resize", updateLayout);
    return () => {
      observer.disconnect();
      window.removeEventListener("resize", updateLayout);
      window.visualViewport?.removeEventListener("resize", updateLayout);
    };
  }, [mode, trackingDispatch?.requestId]);

  useEffect(() => {
    let active = true;
    void api.trafficStatus().then((status) => {
      if (active) setTrafficTilesEnabled(status.trafficTilesEnabled);
    }).catch((error: unknown) => {
      if (!active) return;
      setTrafficTilesEnabled(false);
      setTrafficStatusError(error instanceof Error ? error.message : "Live traffic tiles are unavailable.");
    });
    return () => { active = false; };
  }, []);

  useEffect(() => {
    const map = mapRef.current;
    if (map?.getLayer("live-traffic-tiles")) {
      map.setLayoutProperty("live-traffic-tiles", "visibility", trafficTilesVisible ? "visible" : "none");
    }
  }, [trafficTilesVisible, mapReady]);

  const showDemoContact = (label: string) => {
    setContactToast(`${label} is simulated. No external call was placed.`);
    window.setTimeout(() => setContactToast(""), 4000);
  };

  useEffect(() => {
    callbacksRef.current = {
      onMapLocationChange,
      onRoadUpdate,
      onCapacityUpdate,
      onUnitStatusUpdate,
      onAssignmentSelect,
      onFollowChange,
      onTrackingProgressChange,
    };
  }, [onMapLocationChange, onRoadUpdate, onCapacityUpdate, onUnitStatusUpdate, onAssignmentSelect, onFollowChange, onTrackingProgressChange]);

  useEffect(() => {
    if (!containerRef.current || mapRef.current) return;
    if (!workerUrlConfigured) {
      setWorkerUrl("/maplibre/maplibre-gl-worker.mjs");
      workerUrlConfigured = true;
    }
    styleInitializedRef.current = false;
    fallbackAppliedRef.current = false;
    const loadWatchdog = window.setTimeout(() => {
      const currentMap = mapRef.current;
      if (currentMap && !styleInitializedRef.current && !fallbackAppliedRef.current) {
        fallbackAppliedRef.current = true;
        setMapError("Primary map style timed out. Loading the OpenStreetMap fallback.");
        currentMap.setStyle(FALLBACK_RASTER_STYLE);
        return;
      }
      if (!mapReady) setMapError("Map tiles are taking longer than expected. Check your connection and retry.");
    }, 12_000);
    let map: MapLibreMap;
    try {
      map = new MapLibreMap({
        container: containerRef.current,
        style: DAY_STYLE,
        center: patientLocation ? [patientLocation.lng, patientLocation.lat] : [0, 0],
        zoom: 2,
        attributionControl: { compact: false },
        pitch: 0,
        maxPitch: 60,
      });
    } catch (error) {
      window.clearTimeout(loadWatchdog);
      setMapError(error instanceof Error ? error.message : "The map could not be initialized.");
      setMapReady(true);
      return;
    }
    mapRef.current = map;
    map.on("rotate", () => setMapBearing(map.getBearing()));
    const resizeMap = () => map.resize();
    const resizeObserver = new ResizeObserver(resizeMap);
    resizeObserver.observe(containerRef.current);
    const trackingSheet = document.querySelector<HTMLElement>(".side-panel");
    if (trackingSheet) resizeObserver.observe(trackingSheet);
    window.addEventListener("resize", resizeMap);
    window.visualViewport?.addEventListener("resize", resizeMap);

    const handleRoadClick = (event: MapLayerMouseEvent) => {
      event.preventDefault();
      const roadId = Number(event.features?.[0]?.properties?.id);
      const road = snapshotRef.current?.roads.find((entry) => entry.id === roadId);
      if (road) {
        setSelectedRoad(road);
        setSelectedFacility(null);
        setSelectedUnit(null);
      }
    };
    const handleRouteClick = (event: MapLayerMouseEvent) => {
      event.preventDefault();
      const requestId = Number(event.features?.[0]?.properties?.requestId);
      const assignment = snapshotRef.current?.activeAssignments.find((entry) => entry.requestId === requestId);
      if (assignment) callbacksRef.current.onAssignmentSelect(assignment);
    };
    const handleManualCameraMove = (event: { originalEvent?: Event }) => {
      if (event.originalEvent) callbacksRef.current.onFollowChange?.(null);
    };
    const bindLayers = () => {
      if (!map.isStyleLoaded()) {
        map.once("idle", bindLayers);
        return;
      }
      styleInitializedRef.current = true;
      addLayers(map, trafficTilesVisibleRef.current);
      for (const layer of ["traffic-free", "traffic-moderate", "traffic-heavy", "traffic-blocked"]) {
        map.off("click", layer, handleRoadClick);
        map.on("click", layer, handleRoadClick);
      }
      map.off("click", "dispatch-leg1-hitbox", handleRouteClick);
      map.on("click", "dispatch-leg1-hitbox", handleRouteClick);
      ensureBuildingsRef.current(map, buildingsVisibleRef.current);
      refreshSourcesRef.current();
      map.resize();
      window.clearTimeout(loadWatchdog);
      setMapReady(true);
      setMapError(null);
    };

    map.on("load", bindLayers);
    map.on("style.load", bindLayers);
    map.on("movestart", handleManualCameraMove);
    map.on("error", (event: ErrorEvent) => {
      const message = event.error?.message;
      console.error("[MapLibre] map or tile error", event.error ?? event);
      if (message) {
        const primaryStyleFailure = /openfreemap\.org/i.test(message);
        if ((!styleInitializedRef.current || primaryStyleFailure) && !fallbackAppliedRef.current) {
          fallbackAppliedRef.current = true;
          setMapError("Primary map style is unavailable. Loading the OpenStreetMap fallback.");
          map.setStyle(FALLBACK_RASTER_STYLE);
        } else {
          setMapError(message);
        }
      }
    });
    return () => {
      window.clearTimeout(loadWatchdog);
      resizeObserver.disconnect();
      window.removeEventListener("resize", resizeMap);
      window.visualViewport?.removeEventListener("resize", resizeMap);
      if (animationFrameRef.current !== null) {
        window.cancelAnimationFrame(animationFrameRef.current);
        animationFrameRef.current = null;
      }
      markersRef.current.forEach((marker) => marker.remove());
      markersRef.current.clear();
      trackingMarkerRef.current = null;
      unitAnimationsRef.current.clear();
      phaseStartRef.current.clear();
      map.off("click", "dispatch-leg1-hitbox", handleRouteClick);
      for (const layer of ["traffic-free", "traffic-moderate", "traffic-heavy", "traffic-blocked"]) {
        map.off("click", layer, handleRoadClick);
      }
      map.off("movestart", handleManualCameraMove);
      map.remove();
      mapRef.current = null;
    };
  }, []);

  const snapshotRef = useRef<CityState | null>(snapshot);
  useEffect(() => {
    snapshotRef.current = snapshot;
  }, [snapshot]);

  useEffect(() => {
    const timer = window.setInterval(() => setNow(Date.now()), 1000);
    return () => window.clearInterval(timer);
  }, []);

  useEffect(() => {
    if (!snapshot) return;
    simulationClockRef.current = {
      simClockMin: snapshot.simClockMin,
      speed: snapshot.speed,
      running: snapshot.running,
      updatedAt: performance.now(),
    };
  }, [snapshot?.simClockMin, snapshot?.speed, snapshot?.running]);

  useEffect(() => {
    if (!rerouteAlert) {
      setGhostVisible(false);
      return;
    }
    setGhostVisible(true);
    const timeout = window.setTimeout(() => setGhostVisible(false), 15_000);
    return () => window.clearTimeout(timeout);
  }, [rerouteAlert]);

  useEffect(() => {
    if (!snapshot) return;
    setSelectedRoad((current) => current ? snapshot.roads.find((road) => road.id === current.id) ?? null : null);
    setSelectedFacility((current) => current ? snapshot.facilities.find((facility) => facility.id === current.id) ?? null : null);
    setSelectedUnit((current) => current ? snapshot.fleetUnits.find((unit) => unit.id === current.id) ?? null : null);
  }, [snapshot]);

  const ensureBuildings = useCallback((map: MapLibreMap, visible: boolean) => {
    try {
      const layers = map.getStyle()?.layers ?? [];
      const builtIn = layers.find((layer) => layer.id === "building-3d");
      if (builtIn) {
        map.setLayoutProperty("building-3d", "visibility", visible ? "visible" : "none");
        return;
      }
      if (!map.getLayer("medroute-building-3d")) {
        const candidate = layers.find((layer) =>
          "source-layer" in layer &&
          layer["source-layer"] === "building" &&
          "source" in layer &&
          typeof layer.source === "string" &&
          Boolean(map.getSource(layer.source)),
        );
        if (!candidate || !("source" in candidate) || typeof candidate.source !== "string") return;
        map.addLayer(
          {
            id: "medroute-building-3d",
            source: candidate.source,
            "source-layer": "building",
            type: "fill-extrusion",
            minzoom: 14,
            paint: {
              "fill-extrusion-color": "#94a3b8",
              "fill-extrusion-height": ["to-number", ["coalesce", ["get", "render_height"], ["get", "height"], 8]],
              "fill-extrusion-base": ["to-number", ["coalesce", ["get", "render_min_height"], ["get", "min_height"], 0]],
              "fill-extrusion-opacity": 0.72,
            },
            layout: { visibility: visible ? "visible" : "none" },
          },
          candidate?.id,
        );
      } else {
        map.setLayoutProperty("medroute-building-3d", "visibility", visible ? "visible" : "none");
      }
    } catch {
      setBuildingsVisible(false);
    }
  }, []);
  useEffect(() => {
    ensureBuildingsRef.current = ensureBuildings;
    buildingsVisibleRef.current = buildingsVisible;
  }, [ensureBuildings, buildingsVisible]);

  const refreshSources = useCallback(() => {
    const map = mapRef.current;
    if (!map || !snapshot || !map.getSource("medroute-roads")) return;
    const roads = snapshot.roads.map(roadFeature).filter((feature): feature is NonNullable<typeof feature> => feature !== null);
    sourceData(map, "medroute-roads", lineCollection(roads));

    const assignments = mode !== "control"
      ? undefined
      : selectedRequestId === null
        ? snapshot.activeAssignments[0]
        : activeRouteFor(selectedRequestId, snapshot);
    const routes: GeoFeature<Record<string, string | number | boolean | null>>[] = [];
    if (routePreview) {
      const first = routeFeature(routePreview, selectedRequestId ?? -1, 1);
      const second = routeFeature(routePreviewLeg2, selectedRequestId ?? -1, 2);
      if (first) routes.push(first);
      if (second) routes.push(second);
      if (mode === "patient") {
        routes.push(...trafficSegmentFeatures(
          routePreview.polyline,
          routePreview.trafficSegments,
          { requestId: selectedRequestId ?? -1, leg: 1 },
        ));
        if (routePreviewLeg2) {
          routes.push(...trafficSegmentFeatures(
            routePreviewLeg2.polyline,
            routePreviewLeg2.trafficSegments,
            { requestId: selectedRequestId ?? -1, leg: 2 },
          ));
        }
      }
    } else if (assignments) {
      const first = routeFeature(assignments.leg1, assignments.requestId, 1);
      const second = routeFeature(assignments.leg2, assignments.requestId, 2);
      if (first) routes.push(first);
      if (second) routes.push(second);
    }
    const alternate = mode === "patient" && routePreviewAlternate?.polyline.length
      ? lineFeatureFromPolyline(routePreviewAlternate.polyline, { alternative: true })
      : null;
    sourceData(
      map,
      "medroute-route-alternative",
      alternate ? lineCollection([alternate]) : EMPTY_COLLECTION,
    );
    if (mode === "control" && ghostVisible && rerouteAlert && rerouteAlert.oldPolyline.length > 1) {
      sourceData(map, "medroute-ghost", lineCollection([{
        type: "Feature",
        geometry: { type: "LineString", coordinates: rerouteAlert.oldPolyline },
        properties: { ghost: true },
      }]));
    } else {
      sourceData(map, "medroute-ghost", EMPTY_COLLECTION);
    }
    if (!routePreview && mode === "control" && ghostVisible && rerouteAlert) {
      const newRoute = lineFeatureFromPolyline(rerouteAlert.newPolyline, {
        requestId: rerouteAlert.requestId,
        leg: 1,
      });
      if (newRoute) routes.push(newRoute);
    }
    sourceData(map, "medroute-routes", lineCollection(routes));
    const trackingStatus = trackingDispatch?.workflowStatus ?? trackingDispatch?.status;
    const trackingRoute = trackingDispatch?.routeCoords ?? [];
    const trackingProgress = Math.max(0, Math.min(1, trackingDispatch?.routeProgress ?? 0));
    const isTrackable = mode === "patient" &&
      ["ACCEPTED", "DISPATCHED", "ARRIVING", "ARRIVED", "EN_ROUTE_TO_HOSPITAL", "HOSPITAL_ARRIVED", "COMPLETED"].includes(trackingStatus ?? "");
    const traveled = isTrackable ? polylinePrefix(trackingRoute, trackingProgress) : [];
    const remaining = isTrackable ? polylineSuffix(trackingRoute, trackingProgress) : [];
    const traveledFeature = lineFeatureFromPolyline(traveled, { requestId: trackingDispatch?.requestId ?? -1 });
    const remainingFeature = lineFeatureFromPolyline(remaining, { requestId: trackingDispatch?.requestId ?? -1 });
    const trafficRemainingFeatures = isTrackable && trackingDispatch
      ? remainingTrafficFeatures(
        trackingRoute,
        trackingProgress,
        trackingDispatch.trafficSegments,
        trackingDispatch.requestId,
      )
      : [];
    sourceData(
      map,
      "medroute-tracking-traveled",
      traveledFeature ? lineCollection([traveledFeature]) : EMPTY_COLLECTION,
    );
    sourceData(
      map,
      "medroute-tracking-remaining",
      remainingFeature || trafficRemainingFeatures.length > 0
        ? lineCollection([...(remainingFeature ? [remainingFeature] : []), ...trafficRemainingFeatures])
        : EMPTY_COLLECTION,
    );

    const clock = simulationClockRef.current;
    const simNow = clock.simClockMin + (clock.running
      ? Math.max(0, performance.now() - clock.updatedAt) / 1000 * clock.speed
      : 0);
    const trails = Array.from(unitAnimationsRef.current.values()).flatMap((animation) => {
      if (!animation.route || animation.route.etaMins <= 0) return [];
      const progress = (simNow - animation.routeStartSimMin) / animation.route.etaMins;
      const prefix = polylinePrefix(animation.route.polyline, progress);
      const feature = lineFeatureFromPolyline(prefix, { unitClass: animation.unitClass });
      return feature ? [feature] : [];
    });
    sourceData(map, "medroute-unit-trails", lineCollection(trails));
  }, [mode, snapshot, selectedRequestId, routePreview, routePreviewLeg2, routePreviewAlternate, rerouteAlert, ghostVisible, trackingDispatch]);
  useEffect(() => {
    refreshSourcesRef.current = refreshSources;
  }, [refreshSources]);

  useEffect(() => {
    setStyleMode(mode === "patient" ? "day" : "night");
  }, [mode]);

  useEffect(() => {
    const map = mapRef.current;
    if (!map || !mapReady) return;
    const visibility = mode === "control" || showDispatchGrid ? "visible" : "none";
    for (const layer of ["traffic-casing", "traffic-free", "traffic-moderate", "traffic-heavy", "traffic-blocked"]) {
      if (map.getLayer(layer)) map.setLayoutProperty(layer, "visibility", visibility);
    }
  }, [mapReady, mode, showDispatchGrid]);

  useEffect(() => {
    const map = mapRef.current;
    if (!map || appliedStyleRef.current === styleMode) return;
    const styleUrl = styleMode === "day" ? DAY_STYLE : NIGHT_STYLE;
    markersRef.current.forEach((marker) => marker.remove());
    markersRef.current.clear();
    unitAnimationsRef.current.clear();
    styleInitializedRef.current = false;
    fallbackAppliedRef.current = false;
    map.setStyle(styleUrl);
    appliedStyleRef.current = styleMode;
    setMapReady(false);
  }, [styleMode]);

  useEffect(() => {
    const map = mapRef.current;
    if (!map || !map.getSource("medroute-roads")) return;
    refreshSources();
  }, [refreshSources, mapReady]);

  useEffect(() => {
    const map = mapRef.current;
    if (!map || !snapshot || !map.getSource("medroute-roads")) return;
    const desired = new Map<string, {
      position: Position;
      offset?: [number, number];
      element: HTMLElement;
      onClick: () => void;
      unitAnimation?: {
        unitId: number;
        route: RouteResult | null;
        routeSignature: string;
        phaseKey: string;
        routeStartSimMin: number;
        unitClass: FleetUnit["unitClass"];
        priorityTier: PriorityTier | null;
      };
    }>();
    const trackedAssignment = mode === "patient" && selectedRequestId !== null
      ? snapshot.activeAssignments.find((assignment) => assignment.requestId === selectedRequestId)
      : undefined;
    const trackingStatus = trackingDispatch?.workflowStatus ?? trackingDispatch?.status;
    const trackingRoute = trackingDispatch?.routeCoords ?? [];
    const trackedUnitId = mode === "patient" &&
      ["ACCEPTED", "DISPATCHED", "ARRIVING", "ARRIVED", "EN_ROUTE_TO_HOSPITAL", "HOSPITAL_ARRIVED", "COMPLETED"].includes(trackingStatus ?? "")
      ? trackingDispatch?.ambulanceId
      : null;
    const hasDynamicHospital = mode === "patient" && trackingDispatch !== null &&
      trackingDispatch.hospitalLat !== null && trackingDispatch.hospitalLng !== null;
    for (const facility of snapshot.facilities) {
      if (hasDynamicHospital && selectedRequestId !== null) continue;
      if (selectedRequestId !== null && mode === "patient" && facility.id !== trackedAssignment?.targetFacilityId) continue;
      const position = facilityCoordinates(facility, snapshot);
      if (!position) continue;
      const text = facility.facilityType === "HOSPITAL" ? "+" : facility.facilityType === "CLINIC" ? "C" : facility.facilityType === "BLOOD_BANK" ? "B" : "P";
      const element = markerElement(
        text,
        `facility-pin facility-${facility.facilityType.toLowerCase()}${facility.isStale ? " is-stale" : ""}`,
        `${facility.name}${facility.icuBeds === null ? "" : `, ${facility.icuBeds} ICU beds`}`,
      );
      desired.set(`facility-${facility.id}`, {
        position,
        element,
        onClick: () => {
          setSelectedFacility(facility);
          setSelectedUnit(null);
          setSelectedRoad(null);
          map.flyTo({ center: position, zoom: Math.max(map.getZoom(), 14), duration: 700 });
        },
      });
    }
    if (hasDynamicHospital && trackingDispatch &&
        typeof trackingDispatch.hospitalLat === "number" &&
        typeof trackingDispatch.hospitalLng === "number") {
      const position: Position = [trackingDispatch.hospitalLng, trackingDispatch.hospitalLat];
      desired.set("tracking-hospital", {
        position,
        element: markerElement(
          "+",
          "facility-pin facility-hospital tracking-hospital-pin",
          `${trackingDispatch.hospitalName ?? "Selected hospital"} · ambulance start point`,
        ),
        onClick: () => undefined,
      });
    }
    for (const unit of snapshot.fleetUnits) {
      if (trackedUnitId !== null && unit.id === trackedUnitId) continue;
      if (selectedRequestId !== null && mode === "patient" && unit.id !== trackedAssignment?.unitId) continue;
      const position = unitCoordinates(unit, snapshot);
      if (!position) continue;
      const activeAssignment = snapshot.activeAssignments.find((assignment) => assignment.unitId === unit.id);
      const request = activeAssignment
        ? snapshot.requests.find((item) => item.requestId === activeAssignment.requestId)
        : undefined;
      const route = request?.status === "EN_ROUTE_PICKUP"
        ? activeAssignment?.leg1 ?? null
        : request?.status === "EN_ROUTE_DEST"
          ? activeAssignment?.leg2 ?? null
          : null;
      const phaseKey = activeAssignment && request
        ? `${activeAssignment.assignmentId}:${request.status}`
        : "idle";
      const routeSignature = route
        ? `${route.edgeIds.join(",")}:${route.etaMins}`
        : "stationary";
      const previousPhase = phaseStartRef.current.get(unit.id);
      let routeStartSimMin = previousPhase?.phaseKey === phaseKey
        ? previousPhase.simClockMin
        : snapshot.simClockMin;
      if (previousPhase?.phaseKey !== phaseKey) {
        phaseStartRef.current.set(unit.id, { phaseKey, simClockMin: snapshot.simClockMin });
      }
      const previousAnimation = unitAnimationsRef.current.get(unit.id);
      if (
        previousAnimation?.phaseKey === phaseKey &&
        previousAnimation.routeSignature !== routeSignature &&
        previousAnimation.route &&
        route &&
        previousAnimation.route.etaMins > 0
      ) {
        const clock = simulationClockRef.current;
        const simNow = clock.simClockMin + (clock.running
          ? Math.max(0, performance.now() - clock.updatedAt) / 1000 * clock.speed
          : 0);
        const previousProgress = Math.max(0, Math.min(
          1,
          (simNow - previousAnimation.routeStartSimMin) / previousAnimation.route.etaMins,
        ));
        routeStartSimMin = simNow - previousProgress * route.etaMins;
        phaseStartRef.current.set(unit.id, { phaseKey, simClockMin: routeStartSimMin });
      }
      desired.set(`unit-${unit.id}`, {
        position,
        offset: !route &&
          snapshot.fleetUnits.filter((entry) => entry.currentJunctionId === unit.currentJunctionId).length +
            snapshot.facilities.filter((entry) => entry.junctionId === unit.currentJunctionId).length > 1
          ? [
            Math.cos(unit.id * 2.39996) * 29,
            Math.sin(unit.id * 2.39996) * 29,
          ]
          : [0, 0],
        element: fleetMarkerElement(unit, request),
        onClick: () => {
          setSelectedUnit(unit);
          setSelectedFacility(null);
          setSelectedRoad(null);
          const current = unitAnimationsRef.current.get(unit.id)?.marker.getLngLat();
          map.flyTo({
            center: current ? [current.lng, current.lat] : position,
            zoom: Math.max(map.getZoom(), 14),
            duration: 700,
          });
        },
        unitAnimation: {
          unitId: unit.id,
          route,
          routeSignature,
          phaseKey,
          routeStartSimMin,
          unitClass: unit.unitClass,
          priorityTier: request?.priorityTier ?? null,
        },
      });
    }
    if (patientLocation) {
      const locationMarker = document.createElement("div");
      locationMarker.className = "gps-location-marker";
      locationMarker.setAttribute("aria-label", "Patient location and accuracy");
      const map = mapRef.current;
      const trackingStatus = trackingDispatch?.workflowStatus ?? trackingDispatch?.status;
      const trackedPatientLocation = mode === "patient" && trackingDispatch &&
        ["ACCEPTED", "DISPATCHED", "ARRIVING", "ARRIVED", "EN_ROUTE_TO_HOSPITAL", "HOSPITAL_ARRIVED", "COMPLETED"].includes(trackingStatus ?? "") &&
        trackingDispatch.patientLat !== null && trackingDispatch.patientLng !== null
        ? { lat: trackingDispatch.patientLat, lng: trackingDispatch.patientLng }
        : patientLocation;
      const metersPerPixel = map
        ? 156543.03392 * Math.max(Math.cos(trackedPatientLocation.lat * Math.PI / 180), 0.01) / 2 ** map.getZoom()
        : 10;
      const diameter = Math.max(34, Math.min(280, 2 * (locationAccuracyMeters ?? 35) / metersPerPixel));
      locationMarker.style.width = `${diameter}px`;
      locationMarker.style.height = `${diameter}px`;
      locationMarker.innerHTML = "<span class=\"gps-accuracy-ring\"></span><span class=\"gps-location-dot\"></span>";
      desired.set("patient", {
        position: [trackedPatientLocation.lng, trackedPatientLocation.lat],
        element: locationMarker,
        onClick: () => undefined,
      });
    }
    if (trackedUnitId !== null && trackingRoute.length > 1 && trackingDispatch) {
      const progress = Math.max(0, Math.min(1, trackingDispatch.routeProgress ?? 0));
      const routePosition = pointAtProgress(trackingRoute, progress);
      const position: Position | null = trackingDispatch.ambulanceLng !== null &&
        trackingDispatch.ambulanceLat !== null
        ? [trackingDispatch.ambulanceLng, trackingDispatch.ambulanceLat]
        : routePosition ? [routePosition.lng, routePosition.lat] : null;
      if (position) {
        desired.set("tracked-ambulance", {
          position,
          element: trackingMarkerElement(trackingDispatch),
          onClick: () => undefined,
        });
      }
    }
    const corridorRequest = snapshot.requests.find((request) =>
      request.priorityTier === "P1" &&
      snapshot.activeAssignments.some((assignment) => assignment.requestId === request.requestId),
    );
    const corridorAssignment = corridorRequest
      ? snapshot.activeAssignments.find((assignment) => assignment.requestId === corridorRequest.requestId)
      : undefined;
    const corridorRoute = corridorRequest?.status === "EN_ROUTE_DEST"
      ? corridorAssignment?.leg2
      : corridorAssignment?.leg1;
    corridorRoute?.nodeIds.slice(1, 3).forEach((junctionId, index) => {
      const junction = snapshot.junctions.find((entry) => entry.id === junctionId);
      if (!junction) return;
      desired.set(`corridor-${index}`, {
        position: [junction.lng, junction.lat],
        element: markerElement("", "corridor-ring", `Green corridor junction ${junction.name}`),
        onClick: () => undefined,
      });
    });

    if (mode === "control") {
      for (const road of snapshot.roads) {
        if (!road.isBlocked) continue;
        const point = pointAtProgress(road.geometry, 0.5);
        if (!point) continue;
        const element = overlayElement("blocked-road-hazard", `Unblock ${road.name}`, true);
        element.innerHTML = "<span>!</span>";
        desired.set(`blocked-road-${road.id}`, {
          position: [point.lng, point.lat],
          element,
          onClick: () => callbacksRef.current.onRoadUpdate(road.id, { isBlocked: false }),
        });
      }
    }

    const addEtaPill = (key: string, route: RouteResult | null, label: string, tone: string) => {
      if (!route?.reachable) return;
      const point = pointAtProgress(route.polyline, 0.5);
      if (!point) return;
      const element = overlayElement(`route-eta-pill route-eta-${tone}`, label);
      element.textContent = label;
      desired.set(key, {
        position: [point.lng, point.lat],
        element,
        onClick: () => undefined,
      });
    };

    if (routePreview && mode === "patient") {
      addEtaPill(
        "route-eta-preview",
        routePreview,
        `${routePreview.etaMins.toFixed(1)} min · ${routePreview.distanceKm.toFixed(1)} km`,
        routeTraffic(routePreview, snapshot.roads),
      );
      if (routePreviewAlternate?.polyline.length) {
        const point = pointAtProgress(routePreviewAlternate.polyline, 0.5);
        if (point) {
          const label = `ALT · ${routePreviewAlternate.etaMins.toFixed(1)} min`;
          const element = overlayElement("route-eta-pill route-eta-alternative", label);
          element.textContent = label;
          desired.set("route-eta-alternative", {
            position: [point.lng, point.lat],
            element,
            onClick: () => undefined,
          });
        }
      }
    }
    const selectedAssignment = mode === "control"
      ? selectedRequestId === null
        ? snapshot.activeAssignments[0]
        : activeRouteFor(selectedRequestId, snapshot)
      : undefined;
    if (selectedAssignment && mode === "control") {
      const unit = snapshot.fleetUnits.find((entry) => entry.id === selectedAssignment.unitId);
      addEtaPill(
        "route-eta-leg1",
        selectedAssignment.leg1,
        `${unit?.callSign ?? "Unit"} · ${selectedAssignment.leg1?.etaMins.toFixed(1) ?? "—"} min`,
        "pickup",
      );
      addEtaPill(
        "route-eta-leg2",
        selectedAssignment.leg2,
        `${unit?.callSign ?? "Unit"} · ${selectedAssignment.leg2?.etaMins.toFixed(1) ?? "—"} min`,
        "drop",
      );
    }
    if (ghostVisible && rerouteAlert && mode === "control") {
      const oldPoint = pointAtProgress(rerouteAlert.oldPolyline, 0.5);
      const newPoint = pointAtProgress(rerouteAlert.newPolyline, 0.5);
      if (oldPoint) {
        const label = `Old: ${rerouteAlert.oldEtaMins.toFixed(1)} min`;
        const element = overlayElement("route-eta-pill route-eta-ghost", label);
        element.textContent = label;
        desired.set("route-eta-ghost", { position: [oldPoint.lng, oldPoint.lat], element, onClick: () => undefined });
      }
      if (newPoint) {
        const delta = rerouteAlert.newEtaMins - rerouteAlert.oldEtaMins;
        const deltaText = `${delta >= 0 ? "+" : ""}${delta.toFixed(1)}`;
        const label = `New: ${rerouteAlert.newEtaMins.toFixed(1)} min (${deltaText} min)`;
        const element = overlayElement("route-eta-pill route-eta-drop", label);
        element.textContent = label;
        desired.set("route-eta-new", { position: [newPoint.lng, newPoint.lat], element, onClick: () => undefined });
      }
    }
    for (const [key, value] of desired) {
      let marker = markersRef.current.get(key);
      if (!marker) {
        marker = new Marker({ element: value.element, anchor: "center", offset: value.offset ?? [0, 0] })
          .setLngLat(value.position)
          .addTo(map);
        markersRef.current.set(key, marker);
      } else {
        marker.setOffset(value.offset ?? [0, 0]);
        const previousAnimation = value.unitAnimation
          ? unitAnimationsRef.current.get(value.unitAnimation.unitId)
          : undefined;
        if (!value.unitAnimation || previousAnimation?.phaseKey !== value.unitAnimation.phaseKey) {
          const routeStart = value.unitAnimation?.route
            ? pointAtProgress(value.unitAnimation.route.polyline, 0)
            : null;
          marker.setLngLat(routeStart
            ? [routeStart.lng, routeStart.lat]
            : value.position);
        }
        const oldElement = marker.getElement();
        const mapLibreClasses = new Set(Array.from(oldElement.classList).filter((className) => className.startsWith("maplibregl-")));
        mapLibreClasses.add("maplibregl-marker");
        mapLibreClasses.add("maplibregl-marker-anchor-center");
        oldElement.className = [value.element.className, ...mapLibreClasses].join(" ");
        oldElement.setAttribute("aria-label", value.element.getAttribute("aria-label") ?? "");
        oldElement.dataset.unitId = value.element.dataset.unitId ?? "";
        if (value.element.classList.contains("fleet-marker")) {
          oldElement.title = value.element.title;
          if (!oldElement.querySelector(".unit-icon-rotator")) oldElement.innerHTML = value.element.innerHTML;
        } else if (value.element.classList.contains("gps-location-marker")) {
          oldElement.innerHTML = value.element.innerHTML;
          oldElement.style.width = value.element.style.width;
          oldElement.style.height = value.element.style.height;
        } else if (value.element.classList.contains("tracking-ambulance-map-marker")) {
          oldElement.innerHTML = value.element.innerHTML;
          oldElement.setAttribute("aria-label", value.element.getAttribute("aria-label") ?? "");
        } else {
          oldElement.textContent = value.element.textContent;
        }
      }
      const currentMarker = markersRef.current.get(key);
      if (!currentMarker) continue;
      const element = currentMarker.getElement();
      element.onclick = (event) => {
        event.stopPropagation();
        value.onClick();
      };
      if (value.unitAnimation) {
        const previousAnimation = unitAnimationsRef.current.get(value.unitAnimation.unitId);
        const button = element as HTMLButtonElement;
        unitAnimationsRef.current.set(value.unitAnimation.unitId, {
          marker: currentMarker,
          button,
          route: value.unitAnimation.route,
          routeSignature: value.unitAnimation.routeSignature,
          routeStartSimMin: value.unitAnimation.routeStartSimMin,
          phaseKey: value.unitAnimation.phaseKey,
          bearingDeg: previousAnimation?.phaseKey === value.unitAnimation.phaseKey ? previousAnimation.bearingDeg : 0,
          transitionFrom: previousAnimation &&
            previousAnimation.phaseKey === value.unitAnimation.phaseKey &&
            previousAnimation.routeSignature !== value.unitAnimation.routeSignature
            ? (() => {
              const position = currentMarker.getLngLat();
              return [position.lng, position.lat] as Position;
            })()
            : previousAnimation?.transitionFrom ?? null,
          transitionStartedAt: previousAnimation &&
            previousAnimation.phaseKey === value.unitAnimation.phaseKey &&
            previousAnimation.routeSignature !== value.unitAnimation.routeSignature
            ? performance.now()
            : previousAnimation?.transitionStartedAt ?? 0,
          unitClass: value.unitAnimation.unitClass,
          priorityTier: value.unitAnimation.priorityTier,
        });
      }
    }
    for (const [key, marker] of markersRef.current) {
      if (!desired.has(key)) {
        marker.remove();
        markersRef.current.delete(key);
        if (key === "tracked-ambulance") trackingMarkerRef.current = null;
        if (key.startsWith("unit-")) {
          const unitId = Number(key.slice("unit-".length));
          unitAnimationsRef.current.delete(unitId);
          phaseStartRef.current.delete(unitId);
        }
      }
    }
    trackingMarkerRef.current = markersRef.current.get("tracked-ambulance") ?? null;
  }, [snapshot, patientLocation, locationAccuracyMeters, mapReady, mode, routePreview, routePreviewLeg2, routePreviewAlternate, selectedRequestId, ghostVisible, rerouteAlert, trackingDispatch]);

  useEffect(() => {
    if (!mapReady) return;
    let frameCount = 0;
    const animate = () => {
      const map = mapRef.current;
      if (!map) return;
      const clock = simulationClockRef.current;
      const simNow = clock.simClockMin + (clock.running
        ? Math.max(0, performance.now() - clock.updatedAt) / 1000 * clock.speed
        : 0);
      const trails: GeoFeature<Record<string, string | number | boolean | null>>[] = [];
      const trackedAssignment = mode === "patient" && selectedRequestId !== null
        ? snapshot?.activeAssignments.find((assignment) => assignment.requestId === selectedRequestId)
        : undefined;
      const trackedRequest = trackedAssignment
        ? snapshot?.requests.find((request) => request.requestId === trackedAssignment.requestId)
        : undefined;

      for (const animation of unitAnimationsRef.current.values()) {
        if (!animation.route || animation.route.etaMins <= 0) continue;
        const progress = Math.max(0, Math.min(1, (simNow - animation.routeStartSimMin) / animation.route.etaMins));
        const point: AnimatedPoint | null = pointAtProgress(animation.route.polyline, progress);
        if (!point) continue;
        let lng = point.lng;
        let lat = point.lat;
        if (animation.transitionFrom) {
          const transitionProgress = Math.min(1, (performance.now() - animation.transitionStartedAt) / 450);
          if (transitionProgress >= 1) {
            animation.transitionFrom = null;
          } else {
            lng = animation.transitionFrom[0] +
              (point.lng - animation.transitionFrom[0]) * transitionProgress;
            lat = animation.transitionFrom[1] +
              (point.lat - animation.transitionFrom[1]) * transitionProgress;
          }
        }
        animation.marker.setLngLat([lng, lat]);
        animation.bearingDeg = smoothBearing(animation.bearingDeg, point.bearingDeg);
        const rotator = animation.button.querySelector<HTMLElement>(".unit-icon-rotator");
        if (rotator) rotator.style.transform = `rotate(${animation.bearingDeg - 90}deg)`;
        if (
          animation.button.dataset.unitId === String(trackedAssignment?.unitId) &&
          trackedRequest &&
          performance.now() - lastTrackingProgressRef.current >= 250
        ) {
          const overallProgress = trackedRequest.status === "EN_ROUTE_PICKUP"
            ? 15 + progress * 35
            : trackedRequest.status === "EN_ROUTE_DEST"
              ? 55 + progress * 40
              : 8;
          lastTrackingProgressRef.current = performance.now();
          callbacksRef.current.onTrackingProgressChange?.(Math.round(overallProgress));
        }
        if (progress > 0.015) {
          const feature = lineFeatureFromPolyline(
            polylinePrefix(animation.route.polyline, progress),
            { unitClass: animation.unitClass },
          );
          if (feature) trails.push(feature);
        }
      }

      const trackingStatus = trackingDispatch?.workflowStatus ?? trackingDispatch?.status;
      const trackingRoute = trackingDispatch?.routeCoords ?? [];
      if (trackingMarkerRef.current && trackingRoute.length > 1 && trackingDispatch) {
        let progress = Math.max(0, Math.min(1, trackingDispatch.routeProgress ?? 0));
        if (trackingStatus === "ARRIVED" || trackingStatus === "HOSPITAL_ARRIVED" || trackingStatus === "COMPLETED") {
          progress = 1;
        } else if (trackingStatus === "DISPATCHED" || trackingStatus === "ARRIVING") {
          const startedAt = trackingDispatch.dispatchedAt ?? trackingDispatch.acceptedAt;
          const startTime = startedAt ? Date.parse(startedAt) : NaN;
          const durationMs = Math.max(30, trackingDispatch.initialEtaSeconds ?? 0) * 1000;
          if (Number.isFinite(startTime) && durationMs > 0) {
            progress = Math.max(progress, Math.min(1, (Date.now() - startTime) / durationMs));
          }
        }
        const point = pointAtProgress(trackingRoute, progress);
        if (point) {
          trackingMarkerRef.current.setLngLat([point.lng, point.lat]);
          const vehicle = trackingMarkerRef.current.getElement().querySelector<HTMLElement>(".tracking-map-vehicle");
          if (vehicle) vehicle.style.transform = `rotate(${point.bearingDeg - 90}deg)`;
        }
      }

      frameCount += 1;
      if (frameCount % 6 === 0 && map.getSource("medroute-unit-trails")) {
        sourceData(map, "medroute-unit-trails", lineCollection(trails));
      }
      animationFrameRef.current = window.requestAnimationFrame(animate);
    };

    animationFrameRef.current = window.requestAnimationFrame(animate);
    return () => {
      if (animationFrameRef.current !== null) {
        window.cancelAnimationFrame(animationFrameRef.current);
        animationFrameRef.current = null;
      }
    };
  }, [mapReady, snapshot, selectedRequestId, mode, trackingDispatch]);

  const fittedGraphRef = useRef("");
  useEffect(() => {
    const map = mapRef.current;
    if (!map || !snapshot || !mapReady) return;
    const bounds = cityBoundsFromJunctions(snapshot.junctions);
    if (!bounds) return;
    const key = `${bounds.minLng}:${bounds.minLat}:${bounds.maxLng}:${bounds.maxLat}`;
    if (fittedGraphRef.current === key) return;
    fittedGraphRef.current = key;
    map.fitBounds(
      [[bounds.minLng, bounds.minLat], [bounds.maxLng, bounds.maxLat]],
      { padding: { top: 72, right: 70, bottom: 86, left: 70 }, duration: 700, maxZoom: 13 },
    );
  }, [snapshot?.junctions, mapReady]);

  const selectedLocationRef = useRef("");
  useEffect(() => {
    const map = mapRef.current;
    if (!map || !mapReady || mode !== "patient" || !patientLocation || trackingDispatch) return;
    const key = `${mode}:${patientLocation.lat}:${patientLocation.lng}`;
    if (selectedLocationRef.current === key) return;
    selectedLocationRef.current = key;
    map.flyTo({
      center: [patientLocation.lng, patientLocation.lat],
      zoom: Math.max(map.getZoom(), 13.5),
      duration: 800,
      essential: true,
    });
  }, [patientLocation?.lat, patientLocation?.lng, mapReady, mode, Boolean(trackingDispatch)]);

  useEffect(() => {
    const map = mapRef.current;
    if (!map || !followUnitId || !snapshot || !mapReady) return;
    const animation = unitAnimationsRef.current.get(followUnitId);
    const current = animation?.marker.getLngLat();
    const unit = snapshot.fleetUnits.find((entry) => entry.id === followUnitId);
    const fallback = unit ? unitCoordinates(unit, snapshot) : null;
    const center = current ? [current.lng, current.lat] as Position : fallback;
    if (center) map.easeTo({ center, duration: 750, essential: true });
  }, [followUnitId, snapshot, mapReady]);

  const fittedRouteRef = useRef("");
  useEffect(() => {
    const map = mapRef.current;
    if (!map || !mapReady) return;
    const activeAssignment = snapshot && selectedRequestId !== null
      ? activeRouteFor(selectedRequestId, snapshot)
      : undefined;
    const routes = routePreview
      ? [routePreview, routePreviewLeg2].filter((route): route is RouteResult => route !== null)
      : activeAssignment
        ? [activeAssignment.leg1, activeAssignment.leg2].filter((route): route is RouteResult => route !== null)
        : [];
    const coordinates = [
      ...routes.flatMap((route) => route.reachable ? route.polyline : []),
      ...(routePreviewAlternate?.polyline ?? []),
    ];
    if (coordinates.length === 0) {
      fittedRouteRef.current = "";
      return;
    }
    const first = coordinates[0];
    const last = coordinates[coordinates.length - 1];
    const fitKey = selectedRequestId !== null
      ? `request-${selectedRequestId}`
      : `route-${first[0]}-${first[1]}-${last[0]}-${last[1]}`;
    if (fittedRouteRef.current === fitKey) return;
    fittedRouteRef.current = fitKey;
    const lngs = coordinates.map(([lng]) => lng);
    const lats = coordinates.map(([, lat]) => lat);
    map.fitBounds(
      [[Math.min(...lngs), Math.min(...lats)], [Math.max(...lngs), Math.max(...lats)]],
      { padding: 70, duration: 750, maxZoom: 15 },
    );
  }, [mapReady, routePreview, routePreviewLeg2, routePreviewAlternate, selectedRequestId, snapshot]);

  const fittedTrackingRequestRef = useRef("");
  useEffect(() => {
    const map = mapRef.current;
    const status = trackingDispatch?.workflowStatus ?? trackingDispatch?.status;
    const route = trackingDispatch?.routeCoords ?? [];
    if (!map || !mapReady || mode !== "patient" || !trackingDispatch || !status ||
        (window.innerWidth < 1024 && trackingSheetHeight === 0)) return;
    const fitKey = `${trackingDispatch.requestId}:${status}`;
    if (fittedTrackingRequestRef.current === fitKey) return;
    fittedTrackingRequestRef.current = fitKey;
    const coordinates = route.length > 1
      ? route
      : patientLocation ? [[patientLocation.lng, patientLocation.lat] as Position] : [];
    if (coordinates.length === 0) return;
    const lngs = coordinates.map(([lng]) => lng);
    const lats = coordinates.map(([, lat]) => lat);
    const desktop = window.innerWidth >= 1024;
    map.fitBounds(
      [[Math.min(...lngs), Math.min(...lats)], [Math.max(...lngs), Math.max(...lats)]],
      { padding: { top: 54, right: 48, bottom: Math.max(52, trackingSheetHeight + 20), left: desktop ? 390 : 48 }, duration: 850, maxZoom: coordinates.length > 1 ? 15 : 14 },
    );
  }, [mapReady, mode, trackingDispatch, patientLocation?.lat, patientLocation?.lng, trackingSheetHeight]);

  useEffect(() => {
    const map = mapRef.current;
    if (!map) return;
    map.setPitch(tilted ? 48 : 0);
    map.easeTo({ pitch: tilted ? 48 : 0, duration: 650 });
  }, [tilted]);

  useEffect(() => {
    const map = mapRef.current;
    if (!map || mode !== "patient") return;
    const handleClick = (event: MapMouseEvent) => {
      callbacksRef.current.onMapLocationChange(event.lngLat.lat, event.lngLat.lng);
      setSelectedFacility(null);
      setSelectedUnit(null);
      setSelectedRoad(null);
    };
    map.on("click", handleClick);
    return () => {
      map.off("click", handleClick);
    };
  }, [mode]);

  const recenter = () => {
    const map = mapRef.current;
    const followed = followUnitId ? unitAnimationsRef.current.get(followUnitId)?.marker.getLngLat() : null;
    const graphBounds = snapshot ? cityBoundsFromJunctions(snapshot.junctions) : null;
    const coordinate = patientLocation
      ? [patientLocation.lng, patientLocation.lat] as Position
      : followed
        ? [followed.lng, followed.lat] as Position
        : graphBounds
          ? [graphBounds.centerLng, graphBounds.centerLat] as Position
          : null;
    if (map && coordinate) map.flyTo({ center: coordinate, zoom: 13.5, duration: 700 });
  };

  const trackingPadding = () => ({
    top: 54,
    right: 48,
    bottom: Math.max(52, trackingSheetHeight + 20),
    left: window.innerWidth >= 1024 ? 390 : 48,
  });
  const recenterRoute = () => {
    const map = mapRef.current;
    const route = trackingDispatch?.routeCoords ?? [];
    if (!map || route.length < 2) {
      recenter();
      return;
    }
    const lngs = route.map(([lng]) => lng);
    const lats = route.map(([, lat]) => lat);
    map.fitBounds(
      [[Math.min(...lngs), Math.min(...lats)], [Math.max(...lngs), Math.max(...lats)]],
      { padding: trackingPadding(), duration: 750, maxZoom: 15 },
    );
  };

  const switchStyle = () => setStyleMode((value) => value === "day" ? "night" : "day");
  const resetBearing = () => mapRef.current?.easeTo({ bearing: 0, duration: 350 });
  const toggleBuildings = () => {
    const next = !buildingsVisible;
    setBuildingsVisible(next);
    if (mapRef.current?.isStyleLoaded()) ensureBuildings(mapRef.current, next);
  };
  const assignment = snapshot
    ? selectedRequestId === null
      ? snapshot.activeAssignments[0]
      : activeRouteFor(selectedRequestId, snapshot)
    : undefined;
  const activeP1 = snapshot?.activeAssignments.some((assignment) =>
    snapshot.requests.some((request) => request.requestId === assignment.requestId && request.priorityTier === "P1"),
  ) ?? false;
  const selectedUnitAssignment = selectedUnit && snapshot
    ? snapshot.activeAssignments.find((item) => item.unitId === selectedUnit.id)
    : undefined;
  const selectedUnitRequest = selectedUnitAssignment && snapshot
    ? snapshot.requests.find((item) => item.requestId === selectedUnitAssignment.requestId)
    : undefined;
  const selectedUnitRoute = selectedUnitRequest?.status === "EN_ROUTE_PICKUP"
    ? selectedUnitAssignment?.leg1 ?? null
    : selectedUnitRequest?.status === "EN_ROUTE_DEST"
      ? selectedUnitAssignment?.leg2 ?? null
      : null;
  const clock = simulationClockRef.current;
  const estimatedSimNow = clock.simClockMin + (clock.running
    ? Math.max(0, performance.now() - clock.updatedAt) / 1000 * clock.speed
    : 0);
  const selectedUnitAnimation = selectedUnit ? unitAnimationsRef.current.get(selectedUnit.id) : undefined;
  const selectedUnitProgress = selectedUnitRoute && selectedUnitAnimation
    ? Math.max(0, Math.min(1, (estimatedSimNow - selectedUnitAnimation.routeStartSimMin) / Math.max(selectedUnitRoute.etaMins, 0.1)))
    : 0;
  const selectedUnitEta = selectedUnitRoute
    ? Math.max(0, selectedUnitRoute.etaMins * (1 - selectedUnitProgress))
    : null;
  const selectedUnitDriver = selectedUnit ? driverProfileForUnit(selectedUnit) : null;
  const selectedUnitDestination = selectedUnitAssignment?.targetFacilityId === null ||
    selectedUnitAssignment?.targetFacilityId === undefined
    ? undefined
    : snapshot?.facilities.find((facility) => facility.id === selectedUnitAssignment.targetFacilityId);
  const selectedUnitGuidance = selectedUnitEta === null || !selectedUnitDriver
    ? null
    : calmGuidanceForEta(selectedUnitEta, selectedUnitDriver.name, Math.floor(now / 15_000));
  const routeArrival = routePreview
    ? new Date(now + routePreview.etaMins * 60_000).toLocaleTimeString([], { hour: "2-digit", minute: "2-digit" })
    : "";
  const trafficDelayMins = routePreview && snapshot
    ? routePreview.trafficDelaySeconds !== undefined
      ? Math.max(0, routePreview.trafficDelaySeconds) / 60
      : routePreview.edgeIds.reduce((total, roadId) => {
      const road = snapshot.roads.find((item) => item.id === roadId);
      return total + (road ? road.baseMins * Math.max(0, road.trafficMultiplier - 1) : 0);
      }, 0)
    : null;
  const trafficSourceLabel = routePreview?.trafficSource === "TOMTOM_LIVE"
    ? "TOMTOM LIVE"
    : routePreview?.trafficSource === "ESTIMATED_IST_PROFILE"
      ? "IST TRAFFIC PROFILE"
      : "TRAFFIC-AWARE";
  const nextTurn = routePreview?.turns[0]?.instructionText ?? "Follow the highlighted road to the destination.";

  return (
    <section className={`city-map-shell ${mode === "control" ? "city-map-dark" : ""}`} aria-label="Interactive city map" style={{ ["--tracking-sheet-height" as string]: `${trackingSheetHeight}px` }}>
      <div ref={containerRef} className="city-map-canvas" />
      {!mapReady && <div className="map-loading map-loading-overlay" role="status"><span className="map-loading-pulse" />Connecting to OpenFreeMap…</div>}
      {mapError && (
        <div className="map-map-error" role="alert">
          <span>{mapError} Dispatch data remains live.</span>
          <button type="button" onClick={() => window.location.reload()}>Retry</button>
        </div>
      )}

      <div className="map-control-stack">
        <button type="button" className="map-control-button map-layer-trigger" aria-expanded={layersOpen} title="Layers and map controls" onClick={() => setLayersOpen((open) => !open)}><Layers size={18} /></button>
        {layersOpen && <div className="map-layer-popover">
          {mode === "patient" && <button type="button" aria-pressed={trafficTilesVisible} disabled={!trafficTilesEnabled} onClick={() => setTrafficTilesVisible((visible) => !visible)}><Waves size={15} /> Traffic overlay <span>{trafficTilesVisible ? "On" : "Off"}</span></button>}
          <button type="button" aria-pressed={tilted} onClick={() => setTilted((value) => !value)}><Rotate3D size={15} /> 3D tilt <span>{tilted ? "On" : "Off"}</span></button>
          <button type="button" aria-pressed={buildingsVisible} onClick={toggleBuildings}><Plus size={15} /> 3D buildings <span>{buildingsVisible ? "On" : "Off"}</span></button>
        {mode === "patient" && (
            <button type="button" aria-pressed={showDispatchGrid} onClick={() => setShowDispatchGrid((visible) => !visible)}><span className="grid-mini-icon">▦</span> Grid <span>{showDispatchGrid ? "On" : "Off"}</span></button>
          )}
          <button type="button" onClick={switchStyle}>{styleMode === "day" ? <Moon size={15} /> : <Sun size={15} />} Map theme <span>{styleMode === "day" ? "Light" : "Dark"}</span></button>
        </div>}
        {Math.abs(mapBearing) > 0.5 && !(mode === "patient" && trackingDispatch) && <button type="button" className="map-control-button compass-reset" onClick={resetBearing} title="Reset compass"><Compass size={16} /> N</button>}
      </div>
      <div className={`map-bottom-controls ${mode === "patient" && trackingDispatch ? "map-tracking-controls" : ""}`} style={mode === "patient" && trackingDispatch ? { bottom: `${trackingSheetHeight + 12}px` } : undefined}>
        <button type="button" className="map-control-button" title="Locate me" onClick={recenter}><LocateFixed size={17} /></button>
        {mode === "patient" && trackingDispatch?.routeCoords && trackingDispatch.routeCoords.length > 1 && <button type="button" className="map-control-button" title="Fit route" onClick={recenterRoute}><span className="fit-route-icon">↗</span></button>}
        {mode === "patient" && trackingDispatch && Math.abs(mapBearing) > 0.5 && <button type="button" className="map-control-button" title="Reset compass" onClick={resetBearing}><Compass size={17} /></button>}
        <div className="map-zoom-joined"><button type="button" className="map-control-button map-zoom-button" title="Zoom in" onClick={() => mapRef.current?.zoomIn({ duration: 250 })}>+</button><button type="button" className="map-control-button map-zoom-button" title="Zoom out" onClick={() => mapRef.current?.zoomOut({ duration: 250 })}>−</button></div>
      </div>

      {(mode === "control" || showDispatchGrid) && (
        <div className="map-traffic-legend">
          <strong>Simulated Dispatch Traffic</strong>
          <span><i className="traffic-key traffic-free-key" /> Free</span>
          <span><i className="traffic-key traffic-moderate-key" /> Moderate</span>
          <span><i className="traffic-key traffic-heavy-key" /> Heavy</span>
          <span><i className="traffic-key traffic-blocked-key" /> Blocked</span>
        </div>
      )}
      {mode === "patient" && trafficTilesVisible && (
        <div className="map-traffic-tile-credit" role="status">Live traffic · TomTom</div>
      )}

      {selectedRoad && mode === "control" && (
        <div className="map-action-card">
          <button type="button" className="map-action-close" aria-label="Close road panel" onClick={() => setSelectedRoad(null)}><X size={15} /></button>
          <span className="eyebrow">ROAD CONTROL</span>
          <strong>{selectedRoad.name}</strong>
          <small>{selectedRoad.roadType} · {selectedRoad.trafficMultiplier.toFixed(1)}× traffic</small>
          <div className="map-action-buttons">
            <button type="button" className="button button-danger button-small" onClick={() => onRoadUpdate(selectedRoad.id, { isBlocked: !selectedRoad.isBlocked })}>{selectedRoad.isBlocked ? "Clear road" : "Block road"}</button>
            <button type="button" className="button button-muted button-small" onClick={() => onRoadUpdate(selectedRoad.id, { trafficMultiplier: Math.min(4, Number((selectedRoad.trafficMultiplier + 0.3).toFixed(1))) })}>Traffic +</button>
          </div>
        </div>
      )}

      {activeP1 && mode === "control" && <div className="green-corridor-chip"><i /> GREEN CORRIDOR ACTIVE</div>}

      {mode === "patient" && routePreview?.reachable && (
        <div className="map-route-summary">
          <div className="map-route-summary-heading">
            <span className="map-route-kicker">
              FASTEST · {trafficSourceLabel}{trafficDelayMins === null ? "" : ` · +${trafficDelayMins.toFixed(1)} MIN TRAFFIC`}
            </span>
            <strong>{routePreviewName}</strong>
          {routePreviewVia && <small className="map-route-via">via {routePreviewVia}</small>}
          </div>
          <span><b>{routePreview.etaMins.toFixed(1)} min</b><small>ETA</small></span>
          <span><b>{routePreview.distanceKm.toFixed(2)} km</b><small>Road distance</small></span>
          <span><b>{routeArrival}</b><small>Arrival</small></span>
          {routePreviewAlternate && (
            <span className="map-route-alternative-stats">
              <b>ALT {routePreviewAlternate.etaMins.toFixed(1)} min</b>
              <small>{routePreviewAlternate.distanceKm.toFixed(2)} km{routePreviewAlternate.via ? ` · via ${routePreviewAlternate.via}` : ""}</small>
            </span>
          )}
          <p>{nextTurn}</p>
          {onClearRoute && (
            <button type="button" aria-label="Clear selected route" onClick={onClearRoute}>Clear route</button>
          )}
        </div>
      )}

      {selectedFacility && mode === "control" && (
        <div className="map-action-card">
          <button type="button" className="map-action-close" aria-label="Close facility panel" onClick={() => setSelectedFacility(null)}><X size={15} /></button>
          <span className="eyebrow">FACILITY · {selectedFacility.facilityType}</span>
          <strong>{selectedFacility.name}</strong>
          <small>ICU {selectedFacility.icuBeds ?? "—"} · Trauma {selectedFacility.traumaLevel ?? "—"}{selectedFacility.isStale ? " · stale data" : ""}</small>
          {selectedFacility.facilityType === "HOSPITAL" && (
            <div className="map-action-buttons">
              <button type="button" className="button button-danger button-small" onClick={() => onCapacityUpdate(selectedFacility.id, { icuBeds: 0 })}>Drop ICU to 0</button>
              <button type="button" className="button button-muted button-small" onClick={() => onCapacityUpdate(selectedFacility.id, { icuBeds: (selectedFacility.icuBeds ?? 0) + 1 })}>+1 ICU</button>
              <button type="button" className="button button-muted button-small" onClick={() => onCapacityUpdate(selectedFacility.id, { markStale: !selectedFacility.isStale })}>{selectedFacility.isStale ? "Refresh data" : "Mark stale"}</button>
            </div>
          )}
        </div>
      )}

      {selectedUnit && (
        <div className="map-action-card map-unit-card">
          <button type="button" className="map-action-close" aria-label="Close unit panel" onClick={() => setSelectedUnit(null)}><X size={15} /></button>
          <div className="driver-card-heading"><span className="eyebrow">DRIVER DETAILS · {selectedUnit.callSign}</span><span className="demo-profile-pill">Demo profile</span></div>
          <strong>{selectedUnitDriver?.name ?? selectedUnit.callSign}</strong>
          <small>{selectedUnitDriver?.badge} · {selectedUnitDriver?.unitType} · {selectedUnit.status}</small>
          <div className="map-unit-facts">
            {selectedUnitDriver && <span>Vehicle {selectedUnitDriver.vehicleNumber}</span>}
            <span className={`priority-badge priority-${(selectedUnitRequest?.priorityTier ?? "P4").toLowerCase()}`}>
              {selectedUnitRequest?.priorityTier ?? "IDLE"}
            </span>
            <span>{selectedUnitDriver?.languages} · {selectedUnitDriver?.experienceYears} yrs</span>
            <span>{snapshot?.speed ?? 1}× sim · {snapshot?.rushHour ? "Rush hour" : "Normal traffic"}</span>
            {selectedUnitEta !== null && <span>{selectedUnitEta < 1 ? "Arriving now" : `Arriving in ${selectedUnitEta.toFixed(1)} min`}</span>}
            {selectedUnitRoute && <span>{routeTraffic(selectedUnitRoute, snapshot?.roads ?? [])} route</span>}
            {selectedUnitDestination && <span>Destination · {selectedUnitDestination.name}</span>}
          </div>
          {selectedUnitDriver && <button type="button" className="driver-call-button" onClick={() => showDemoContact("Driver contact")}>
            <span>Call driver · Demo</span><small>{selectedUnitDriver.phone}</small>
          </button>}
          {contactToast && <small className="tracking-copy-message" role="status">{contactToast}</small>}
          {mode === "patient" && selectedUnitAssignment && selectedUnitGuidance && (
            <div className="calm-guidance-card" role="status">
              <strong>{selectedUnitEta !== null && selectedUnitEta < 1 ? "Arriving" : `Arriving in ${selectedUnitEta?.toFixed(1)} min`}</strong>
              <p>{selectedUnitGuidance.reassurance}</p>
              <p>{selectedUnitGuidance.preparation}</p>
              <button type="button" onClick={() => showDemoContact("Call 108")}>Call 108 · Demo</button>
            </div>
          )}
          {selectedUnitAssignment && (
            <button
              type="button"
              className="button button-primary button-small"
              onClick={() => callbacksRef.current.onFollowChange?.(followUnitId === selectedUnit.id ? null : selectedUnit.id)}
            >
              {followUnitId === selectedUnit.id ? `Following ${selectedUnit.callSign}` : `Follow: ${selectedUnit.callSign}`}
            </button>
          )}
          {mode === "control" && (
            <button
              type="button"
              className={`button button-small ${selectedUnit.status === "OFFLINE" ? "button-primary" : "button-danger"}`}
              onClick={() => onUnitStatusUpdate(selectedUnit.id, selectedUnit.status === "OFFLINE" ? "IDLE" : "OFFLINE")}
            >
              {selectedUnit.status === "OFFLINE" ? "Return to service" : "Mark offline"}
            </button>
          )}
        </div>
      )}

      {assignment && mode === "control" && (
        <div className="map-route-chip">
          <span className="status-dot status-live" />
          Request #{assignment.requestId} · {assignment.engineMode} · {assignment.plannedEtaMins.toFixed(1)} min
          {(() => {
            const unit = snapshot?.fleetUnits.find((entry) => entry.id === assignment.unitId);
            return unit ? (
              <button
                type="button"
                onClick={() => callbacksRef.current.onFollowChange?.(followUnitId === unit.id ? null : unit.id)}
              >
                {followUnitId === unit.id ? "Following" : `Follow: ${unit.callSign}`}
              </button>
            ) : null;
          })()}
        </div>
      )}
    </section>
  );
}
