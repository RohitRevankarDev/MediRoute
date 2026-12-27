"use client";

import {
  Activity,
  AlertTriangle,
  Ambulance,
  Building2,
  ChevronDown,
  Download,
  Menu,
  Moon,
  Play,
  RotateCcw,
  LogOut,
  Sun,
  UserRound,
  Wifi,
  WifiOff,
} from "lucide-react";
import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import MapClientWrapper from "@/components/MapClientWrapper";
import PatientPanel from "@/components/PatientPanel";
import ControlRoomPanel from "@/components/ControlRoomPanel";
import { api, getAuthToken, getGuestSessionId, getLiveWebSocketUrl, getStoredUser } from "@/lib/api";
import { APP_NAME, TAGLINE } from "@/lib/brand";
import { cityBoundsAround, cityBoundsFromJunctions } from "@/lib/geoAnimation";
import { getNearbyRealPlaces, readCachedRealPlaces } from "@/lib/realPlaces";
import { getRealRoadRoute, type RealRoadAlternative } from "@/lib/realRoadRoute";
import type {
  ActiveAssignment,
  CityState,
  CreateRequestInput,
  DispatchOutcome,
  EngineMode,
  NearbyFacilityItem,
  RerouteAlert,
  RouteResult,
  UnitStatus,
  WebSocketEnvelope,
  FacilityType,
  TrackPayload,
  UserProfile,
} from "@/lib/types";

type AppMode = "patient" | "control";
type ConnectionState = "connecting" | "online" | "offline" | "degraded";

const DEFAULT_PATIENT_LOCATION = { lat: 15.3647, lng: 75.1240 };
const MAX_NEARBY_FALLBACK_KM = 50;
const MAX_REAL_PLACES_SEARCH_KM = 75;

function coordinateDistanceKm(lat1: number, lng1: number, lat2: number, lng2: number): number {
  const toRadians = (degrees: number) => degrees * Math.PI / 180;
  const deltaLat = toRadians(lat2 - lat1);
  const deltaLng = toRadians(lng2 - lng1);
  const a = Math.sin(deltaLat / 2) ** 2 +
    Math.cos(toRadians(lat1)) * Math.cos(toRadians(lat2)) * Math.sin(deltaLng / 2) ** 2;
  return 6371 * 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
}

function straightLineRoute(
  from: { lat: number; lng: number },
  to: { lat: number; lng: number },
  distanceKm: number,
  engineMode: EngineMode,
): RouteResult {
  return {
    reachable: true,
    engineMode,
    nodeIds: [],
    edgeIds: [],
    polyline: [[from.lng, from.lat], [to.lng, to.lat]],
    etaMins: distanceKm / 30 * 60,
    distanceKm,
    nodesExplored: 0,
    computeMs: 0,
    turns: [],
  };
}

function nearestJunctionId(snapshot: CityState, lat: number, lng: number): number {
  const toRadians = (degrees: number) => degrees * Math.PI / 180;
  let nearestId = snapshot.junctions[0]?.id ?? 0;
  let nearestDistance = Number.POSITIVE_INFINITY;
  for (const junction of snapshot.junctions) {
    const lat1 = toRadians(lat);
    const lat2 = toRadians(junction.lat);
    const deltaLat = lat2 - lat1;
    const deltaLng = toRadians(junction.lng - lng);
    const a = Math.sin(deltaLat / 2) ** 2 + Math.cos(lat1) * Math.cos(lat2) * Math.sin(deltaLng / 2) ** 2;
    const distance = 6371 * 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
    if (distance < nearestDistance) {
      nearestDistance = distance;
      nearestId = junction.id;
    }
  }
  return nearestId;
}

export default function DispatchWorkspace({ initialMode = "patient" }: { initialMode?: AppMode }) {
  const mode = initialMode;
  const [snapshot, setSnapshot] = useState<CityState | null>(null);
  const [connection, setConnection] = useState<ConnectionState>("connecting");
  const [connectionMessage, setConnectionMessage] = useState("");
  const [mobilePanelOpen, setMobilePanelOpen] = useState(true);
  const [trackingSheetExpanded, setTrackingSheetExpanded] = useState(false);
  const [patientLocation, setPatientLocation] = useState<{ lat: number; lng: number }>(DEFAULT_PATIENT_LOCATION);
  const [initialLocationReady, setInitialLocationReady] = useState(false);
  const [locationAccuracyMeters, setLocationAccuracyMeters] = useState<number | null>(null);
  const [liveGpsEnabled, setLiveGpsEnabled] = useState(false);
  const [nearbyResults, setNearbyResults] = useState<NearbyFacilityItem[]>([]);
  const [nearbyLoading, setNearbyLoading] = useState(false);
  const [nearbyError, setNearbyError] = useState("");
  const [routePreview, setRoutePreview] = useState<RouteResult | null>(null);
  const [routePreviewName, setRoutePreviewName] = useState("");
  const [routePreviewAlternate, setRoutePreviewAlternate] = useState<RealRoadAlternative | null>(null);
  const [routePreviewVia, setRoutePreviewVia] = useState("");
  const [selectedRequestId, setSelectedRequestId] = useState<number | null>(null);
  const [selectedAssignment, setSelectedAssignment] = useState<ActiveAssignment | null>(null);
  const [rerouteAlert, setRerouteAlert] = useState<RerouteAlert | null>(null);
  const [uiError, setUiError] = useState("");
  const [isExporting, setIsExporting] = useState(false);
  const [followUnitId, setFollowUnitId] = useState<number | null>(null);
  const [demoRunning, setDemoRunning] = useState(false);
  const [demoMessage, setDemoMessage] = useState("");
  const [patientSessionId, setPatientSessionId] = useState("");
  const [patientDispatch, setPatientDispatch] = useState<TrackPayload | null>(null);
  const patientSessionRef = useRef("");
  const [authUser, setAuthUser] = useState<UserProfile | null>(null);
  const [profileMenuOpen, setProfileMenuOpen] = useState(false);
  const nearbyController = useRef<AbortController | null>(null);
  const demoTimersRef = useRef<number[]>([]);
  const demoRunIdRef = useRef(0);
  const patientLocationChosenRef = useRef(false);
  const cityBounds = useMemo(
    () => cityBoundsFromJunctions(snapshot?.junctions ?? []),
    [snapshot?.junctions],
  );
  const searchBounds = useMemo(
    () => patientLocation
      ? cityBoundsAround(patientLocation.lat, patientLocation.lng)
      : cityBounds,
    [patientLocation, cityBounds],
  );

  const setPatientLocationFromUser = useCallback((lat: number, lng: number, accuracyMeters?: number) => {
    patientLocationChosenRef.current = true;
    setLiveGpsEnabled(false);
    setLocationAccuracyMeters(accuracyMeters ?? null);
    setPatientLocation({ lat, lng });
  }, []);

  const refreshState = useCallback(async () => {
    try {
      const state = mode === "control" ? await api.state() : await api.publicCity();
      setSnapshot(state);
      setSelectedAssignment((current) =>
        current ? state.activeAssignments.find((assignment) => assignment.requestId === current.requestId) ?? null : null,
      );
      setConnectionMessage("");
      return state;
    } catch (error) {
      setConnectionMessage(error instanceof Error ? error.message : "The dispatch service is unavailable.");
      return null;
    }
  }, [mode]);

  const refreshHealth = useCallback(async () => {
    try {
      const health = await api.health();
      setConnection(health.dbConnected ? "online" : "degraded");
      setConnectionMessage(health.dbConnected ? "" : "Backend is reachable, but its database is unavailable.");
    } catch {
      setConnection("offline");
      setConnectionMessage("The dispatch service is unreachable. Start the Spring Boot backend, then retry.");
    }
  }, []);

  useEffect(() => {
    void refreshState();
    void refreshHealth();
  }, [refreshState, refreshHealth]);

  useEffect(() => {
    const storedUser = getStoredUser();
    setAuthUser(storedUser);
    if (!getAuthToken()) return;
    void api.auth.me().then(setAuthUser).catch(() => setAuthUser(null));
  }, []);

  useEffect(() => {
    let sessionId = getGuestSessionId() ?? window.localStorage.getItem("medroute.patient.session");
    if (!sessionId) {
      sessionId = typeof crypto !== "undefined" && "randomUUID" in crypto
        ? crypto.randomUUID()
        : `patient-${Date.now()}-${Math.random().toString(36).slice(2)}`;
      window.localStorage.setItem("medroute.patient.session", sessionId);
    }
    patientSessionRef.current = sessionId;
    setPatientSessionId(sessionId);
    window.localStorage.setItem("medroute.guest.session", sessionId);
  }, []);

  const refreshPatientDispatch = useCallback(async () => {
    if (!patientSessionId) return;
    try {
      const current = await api.activeDispatch(patientSessionId);
      if (patientSessionId !== patientSessionRef.current) return;
      if (typeof current.requestId === "number") {
        setPatientDispatch(current as TrackPayload);
        setSelectedRequestId(current.requestId);
      } else {
        setPatientDispatch(null);
      }
    } catch (error) {
      setUiError(error instanceof Error ? error.message : "The active emergency could not be refreshed.");
    }
  }, [patientSessionId]);

  useEffect(() => {
    if (!patientSessionId) return;
    void refreshPatientDispatch();
    const timer = window.setInterval(() => void refreshPatientDispatch(), 2500);
    return () => window.clearInterval(timer);
  }, [patientSessionId, refreshPatientDispatch]);

  useEffect(() => {
    if (!navigator.geolocation) {
      setInitialLocationReady(true);
      return;
    }
    const fallbackTimer = window.setTimeout(() => setInitialLocationReady(true), 1800);
    navigator.geolocation.getCurrentPosition(
      (position) => {
        window.clearTimeout(fallbackTimer);
        setInitialLocationReady(true);
        setLocationAccuracyMeters(position.coords.accuracy);
        setPatientLocation((current) => {
          if (patientLocationChosenRef.current) return current;
          return { lat: position.coords.latitude, lng: position.coords.longitude };
        });
      },
      () => {
        window.clearTimeout(fallbackTimer);
        setInitialLocationReady(true);
      },
      { enableHighAccuracy: true, maximumAge: 5000, timeout: 1800 },
    );
    return () => window.clearTimeout(fallbackTimer);
  }, []);

  useEffect(() => {
    if (!liveGpsEnabled || !navigator.geolocation) return;
    const watchId = navigator.geolocation.watchPosition(
      (position) => {
        setLocationAccuracyMeters(position.coords.accuracy);
        setPatientLocation({ lat: position.coords.latitude, lng: position.coords.longitude });
      },
      () => setLiveGpsEnabled(false),
      { enableHighAccuracy: true, maximumAge: 5000 },
    );
    return () => navigator.geolocation.clearWatch(watchId);
  }, [liveGpsEnabled]);

  useEffect(() => {
    if (!patientSessionId) return;

    let active = true;
    let socket: WebSocket | null = null;
    let retryTimer: number | undefined;
    let retryDelay = 1000;

    const scheduleReconnect = () => {
      if (!active || retryTimer !== undefined) return;
      retryTimer = window.setTimeout(() => {
        retryTimer = undefined;
        connect();
      }, retryDelay);
      retryDelay = Math.min(retryDelay * 2, 15000);
    };

    const connect = () => {
      if (!active) return;
      try {
        socket = new WebSocket(getLiveWebSocketUrl());
      } catch {
        setConnection((current) => current === "online" ? "offline" : current);
        scheduleReconnect();
        return;
      }
      const currentSocket = socket;
      currentSocket.onopen = () => {
        if (!active || socket !== currentSocket) return;
        retryDelay = 1000;
        void refreshHealth();
        void refreshState();
      };
      currentSocket.onmessage = (event) => {
        if (!active || socket !== currentSocket) return;
        try {
          const message = JSON.parse(String(event.data)) as WebSocketEnvelope<unknown>;
          if (message.type === "state_snapshot") {
            const state = message.data as CityState;
            setSnapshot(state);
            setSelectedAssignment((current) =>
              current ? state.activeAssignments.find((assignment) => assignment.requestId === current.requestId) ?? null : null,
            );
            return;
          }
          if (message.type === "dispatch_update") {
            const dispatch = message.data as TrackPayload;
            setPatientDispatch(dispatch);
            setSelectedRequestId(dispatch.requestId);
            return;
          }
          if (message.type === "reroute_alert") {
            const alert = message.data as RerouteAlert;
            setRerouteAlert(alert);
            setSelectedRequestId(alert.requestId);
            return;
          }
          if (message.type === "sim_event") void refreshState();
        } catch {
          setUiError("A live update could not be decoded.");
        }
      };
      currentSocket.onerror = () => {
        // Browsers follow an error with close; reconnect from that single event.
      };
      currentSocket.onclose = () => {
        if (!active || socket !== currentSocket) return;
        setConnection((current) => current === "online" ? "offline" : current);
        scheduleReconnect();
      };
    };

    connect();
    const pollTimer = window.setInterval(() => {
      if (mode === "patient" || !socket || socket.readyState !== WebSocket.OPEN) {
        void refreshState();
        if (!socket || socket.readyState !== WebSocket.OPEN) void refreshHealth();
      }
    }, 4000);
    return () => {
      active = false;
      window.clearInterval(pollTimer);
      if (retryTimer !== undefined) window.clearTimeout(retryTimer);
      socket?.close();
    };
  }, [patientSessionId, mode, refreshHealth, refreshState]);

  const fetchNearby = useCallback(async (params: {
    lat: number;
    lng: number;
    mode: "emergency" | "non_emergency";
    bedType?: string;
    bloodGroup?: string;
  }) => {
    nearbyController.current?.abort();
    const controller = new AbortController();
    nearbyController.current = controller;
    setNearbyLoading(true);
    setNearbyError("");
    setUiError("");
    try {
      const expectedTypes: FacilityType[] = params.mode === "emergency"
        ? ["HOSPITAL"]
        : ["HOSPITAL", "CLINIC", "PHARMACY", "BLOOD_BANK"];
      const [backendResponse, placesResponse] = await Promise.allSettled([
        api.nearby({ ...params, signal: controller.signal }),
        getNearbyRealPlaces(params.lat, params.lng, params.mode, controller.signal),
      ]);
      if (controller.signal.aborted) return;
      const backendResults = backendResponse.status === "fulfilled"
        ? backendResponse.value.filter((facility) =>
          coordinateDistanceKm(params.lat, params.lng, facility.lat, facility.lng) <= MAX_NEARBY_FALLBACK_KM)
        : [];
      const livePlaces = placesResponse.status === "fulfilled" ? placesResponse.value : [];
      const eligibleLivePlaces = livePlaces.filter((place) =>
        expectedTypes.includes(place.facilityType) &&
        coordinateDistanceKm(params.lat, params.lng, place.lat, place.lng) <= MAX_REAL_PLACES_SEARCH_KM);
      const eligibleCachedPlaces = eligibleLivePlaces.length > 0
        ? []
        : readCachedRealPlaces().filter((place) =>
          expectedTypes.includes(place.facilityType) &&
          coordinateDistanceKm(params.lat, params.lng, place.lat, place.lng) <= MAX_REAL_PLACES_SEARCH_KM);
      const places = (eligibleLivePlaces.length > 0 ? eligibleLivePlaces : eligibleCachedPlaces).slice(0, 8);
      const templates = (snapshot?.facilities ?? [])
        .filter((facility) => expectedTypes.includes(facility.facilityType));
      const junctions = new Map((snapshot?.junctions ?? []).map((junction) => [junction.id, junction]));
      const selectedSource = eligibleLivePlaces.length > 0
        ? eligibleLivePlaces[0].source
        : "CACHE" as const;
      const routableHospitals = places
        .filter((place) => place.facilityType === "HOSPITAL")
        .sort((a, b) =>
          coordinateDistanceKm(params.lat, params.lng, a.lat, a.lng) -
          coordinateDistanceKm(params.lat, params.lng, b.lat, b.lng))
        .slice(0, 3);
      const realRoadRoutes = await Promise.all(routableHospitals.map(async (place) => [
        place.id,
        await getRealRoadRoute(
          { lat: params.lat, lng: params.lng },
          { lat: place.lat, lng: place.lng },
        ),
      ] as const));
      if (controller.signal.aborted) return;
      const routeByPlaceId = new Map(realRoadRoutes.map(([placeId, road]) => [placeId, road]));
      const realResults = places.flatMap((place): NearbyFacilityItem[] => {
        const nearestTemplate = templates
          .map((facility) => {
            const junction = junctions.get(facility.junctionId);
            return junction
              ? { facility, distanceKm: coordinateDistanceKm(place.lat, place.lng, junction.lat, junction.lng) }
              : null;
          })
          .filter((candidate): candidate is NonNullable<typeof candidate> => candidate !== null)
          .sort((a, b) => a.distanceKm - b.distanceKm)[0]?.facility;
        if (!nearestTemplate) return [];
        const road = routeByPlaceId.get(place.id) ?? null;
        const routeDistance = road?.route.distanceKm ??
          coordinateDistanceKm(params.lat, params.lng, place.lat, place.lng);
        const route = road?.route ?? straightLineRoute(
          { lat: params.lat, lng: params.lng },
          { lat: place.lat, lng: place.lng },
          routeDistance,
          snapshot?.activeEngineMode ?? "DIJKSTRA",
        );
        return [{
          facilityId: nearestTemplate.id,
          placeId: place.id,
          address: place.address,
          name: place.name,
          facilityType: place.facilityType,
          zone: place.address || "Nearby",
          junctionId: nearestTemplate.junctionId,
          lat: place.lat,
          lng: place.lng,
          phone: place.phone,
          is24x7: false,
          traumaLevel: null,
          icuBeds: null,
          generalBeds: null,
          bloodAvailable: false,
          isStale: selectedSource === "CACHE",
          source: selectedSource === "CITY_GRAPH" ? "CITY_GRAPH" : selectedSource,
          routeSource: road ? "TRAFFIC_ENGINE" : "STRAIGHT_LINE",
          expandedSearchRadiusKm: place.expandedSearchRadiusKm,
          capabilityTier: place.capabilityTier,
          capacityKnown: false,
          route,
        }];
      });
      if (realResults.length > 0) {
        setNearbyResults(realResults.sort((a, b) => a.route.etaMins - b.route.etaMins));
        setNearbyError(selectedSource === "DEMO_FALLBACK"
          ? "Showing Hubballi–Dharwad demo fallback locations. Hospital availability and capacity are not live."
          : realResults.some((item) => item.routeSource === "STRAIGHT_LINE")
            ? "Road routing is unavailable for some hospitals. Showing straight-line ETA estimates."
          : selectedSource === "CACHE" ? "Showing saved nearby hospital locations; refresh to check for updates." : "");
      } else {
        const fallback = backendResults.length > 0
          ? backendResults.map((facility) => ({
            ...facility,
            source: "CITY_GRAPH" as const,
            routeSource: "CITY_GRAPH" as const,
            capacityKnown: true,
          }))
          : [];
        setNearbyResults(fallback);
        setNearbyError(fallback.length > 0
          ? "Live nearby hospital lookup is unavailable. Showing saved facilities within 50 km."
          : backendResponse.status === "rejected" && placesResponse.status === "rejected"
            ? backendResponse.reason instanceof Error
              ? backendResponse.reason.message
              : "Nearby hospitals could not be loaded."
            : "No nearby hospitals were found around this location. Retry or move the map pin.");
      }
    } catch (error) {
      if (!(error instanceof DOMException && error.name === "AbortError")) {
        setNearbyResults([]);
        setNearbyError(error instanceof Error ? error.message : "Nearby facilities could not be loaded.");
      }
    } finally {
      if (!controller.signal.aborted) setNearbyLoading(false);
    }
  }, [snapshot]);

  useEffect(() => () => nearbyController.current?.abort(), []);

  const retryConnection = useCallback(() => {
    setConnection("connecting");
    setConnectionMessage("");
    setUiError("");
    void refreshHealth();
    void refreshState();
  }, [refreshHealth, refreshState]);

  const handleControl = useCallback(async (body: {
    action: string;
    speed?: number;
    rushHour?: boolean;
    engineMode?: EngineMode;
  }) => {
    try {
      const state = await api.control(body);
      setSnapshot(state);
      setUiError("");
    } catch (error) {
      setUiError(error instanceof Error ? error.message : "Simulation control failed.");
    }
  }, []);

  const createRequest = useCallback(async (body: CreateRequestInput): Promise<DispatchOutcome> => {
    const outcome = await api.createRequest(body);
    void refreshState();
    return outcome;
  }, [refreshState]);

  const createPatientRequest = useCallback(async (
    facility: NearbyFacilityItem,
    options: { bedType?: "ICU_BED" | "GENERAL_BED"; bloodGroup?: string; idempotencyKey?: string },
  ): Promise<number | null> => {
    if (authUser?.role !== "PATIENT" || !authUser.phoneVerified) {
      throw new Error("Verify your mobile number before booking an ambulance.");
    }
    if (!snapshot || !patientLocation) throw new Error("Wait for the city data and select a location before requesting an ambulance.");
    const outcome = await api.createRequest({
      requestType: "EMERGENCY",
      priorityTier: "P1",
      originJunctionId: nearestJunctionId(snapshot, patientLocation.lat, patientLocation.lng),
      destFacilityId: facility.facilityId,
      ...(options.bedType ? { reqBedType: options.bedType } : {}),
      ...(options.bloodGroup ? { reqItemCode: `BLOOD_${options.bloodGroup}` } : {}),
      engineMode: snapshot.activeEngineMode,
      clientSessionId: patientSessionId,
    });
    void refreshState();
    if (outcome.requestId === null) throw new Error(outcome.message ?? "The backend did not return a request id.");
    return outcome.requestId;
  }, [snapshot, patientLocation, patientSessionId, authUser, refreshState]);

  const createHospitalSos = useCallback(async (
    facility: NearbyFacilityItem,
    idempotencyKey: string,
  ): Promise<TrackPayload> => {
    if (authUser?.role !== "PATIENT" || !authUser.phoneVerified) {
      throw new Error("Verify your mobile number before sending SOS.");
    }
    if (!snapshot || !patientLocation || !patientSessionId) {
      throw new Error("Wait for city data, patient location, and session setup before sending SOS.");
    }
    const outcome = await api.createRequest({
      requestType: "EMERGENCY",
      priorityTier: "P1",
      originJunctionId: nearestJunctionId(snapshot, patientLocation.lat, patientLocation.lng),
      destFacilityId: facility.facilityId,
      engineMode: snapshot.activeEngineMode,
      hospitalDeskFlow: true,
      clientSessionId: patientSessionId,
      patientLat: patientLocation.lat,
      patientLng: patientLocation.lng,
      accuracyMeters: locationAccuracyMeters ?? undefined,
      hospital: {
        placeId: facility.placeId,
        source: facility.source ?? "CITY_GRAPH",
        name: facility.name,
        phone: facility.phone,
        lat: facility.lat,
        lng: facility.lng,
        distanceKm: facility.route.distanceKm,
        etaSeconds: Math.max(0, Math.ceil(facility.route.etaMins * 60)),
        routeCoords: [...facility.route.polyline].reverse(),
      },
    }, idempotencyKey);
    if (outcome.requestId === null) {
      throw new Error(outcome.message ?? "The backend did not return a request id.");
    }
    const dispatch = await api.track(outcome.requestId);
    setPatientDispatch(dispatch);
    setSelectedRequestId(dispatch.requestId);
    void refreshState();
    return dispatch;
  }, [snapshot, patientLocation, patientSessionId, authUser, locationAccuracyMeters, refreshState]);

  const updatePatientPayment = useCallback(async (
    status: "PAID_UPI_DEMO" | "PAID_CASH" | "COVERED_FREE",
  ) => {
    if (!patientDispatch) throw new Error("The completed dispatch could not be loaded.");
    const updated = await api.updateHospitalPayment(patientDispatch.requestId, status);
    setPatientDispatch(updated);
  }, [patientDispatch]);

  const updatePatientDetails = useCallback(async (details: {
    patientDisplayName?: string;
    patientContactPhone?: string;
    patientGateNote?: string;
  }) => {
    if (!patientDispatch) throw new Error("The active request is not available.");
    const updated = await api.updatePatientDetails(patientDispatch.requestId, details);
    setPatientDispatch(updated);
  }, [patientDispatch]);

  const cancelPatientDispatch = useCallback(async (requestId: number, reason: string) => {
    const cancelled = await api.cancelHospitalRequest(requestId, reason);
    setPatientDispatch(cancelled);
    await refreshPatientDispatch();
    void refreshState();
  }, [refreshPatientDispatch, refreshState]);

  const advancePatientDispatch = useCallback(async (status: "EN_ROUTE_TO_HOSPITAL" | "COMPLETED") => {
    if (!patientDispatch) throw new Error("The active dispatch could not be loaded.");
    const updated = await api.advanceHospitalRequest(patientDispatch.requestId, status);
    setPatientDispatch(updated);
    void refreshState();
  }, [patientDispatch, refreshState]);

  const startNewPatientSession = useCallback(() => {
    const url = new URL(window.location.href);
    url.searchParams.delete("activeRequestId");
    url.searchParams.delete("requestId");
    window.history.replaceState(window.history.state, "", `${url.pathname}${url.search}${url.hash}`);
    for (const key of ["activeRequestId", "requestId", "medroute.activeRequestId", "medroute.patient.activeRequestId"]) {
      window.localStorage.removeItem(key);
      window.sessionStorage.removeItem(key);
    }
    const sessionId = typeof crypto !== "undefined" && "randomUUID" in crypto
      ? crypto.randomUUID()
      : `patient-${Date.now()}-${Math.random().toString(36).slice(2)}`;
    patientSessionRef.current = sessionId;
    window.localStorage.setItem("medroute.patient.session", sessionId);
    window.localStorage.setItem("medroute.guest.session", sessionId);
    setPatientSessionId(sessionId);
    setPatientDispatch(null);
    setSelectedRequestId(null);
    setRoutePreview(null);
    setRoutePreviewName("");
    setRoutePreviewAlternate(null);
    setRoutePreviewVia("");
  }, []);

  const createMedicineRequest = useCallback(async (
    facility: NearbyFacilityItem,
    itemCode: string,
  ): Promise<number> => {
    if (!snapshot || !patientLocation) {
      throw new Error("Wait for city data and select a delivery location before ordering.");
    }
    const outcome = await api.createRequest({
      requestType: "MED_ROUTINE",
      priorityTier: "P4",
      originJunctionId: nearestJunctionId(snapshot, patientLocation.lat, patientLocation.lng),
      destFacilityId: facility.facilityId,
      reqItemCode: itemCode,
      coldChainRequired: itemCode === "INSULIN",
      engineMode: snapshot.activeEngineMode,
      clientSessionId: patientSessionId,
      ...(authUser?.role === "PATIENT" ? {} : { guestSessionId: patientSessionId }),
    });
    void refreshState();
    if (outcome.requestId === null) throw new Error(outcome.message ?? "The medicine order could not be submitted.");
    return outcome.requestId;
  }, [snapshot, patientLocation, patientSessionId, authUser, refreshState]);

  const updateRoad = useCallback(async (roadId: number, body: { isBlocked?: boolean; trafficMultiplier?: number }) => {
    try {
      const response = await api.toggleRoad(roadId, body);
      const lastAlert = response.rerouteAlerts.at(-1);
      if (lastAlert && typeof lastAlert === "object") {
        const alert = lastAlert as RerouteAlert;
        setRerouteAlert(alert);
        setSelectedRequestId(alert.requestId);
      }
      await refreshState();
    } catch (error) {
      setUiError(error instanceof Error ? error.message : "Road update failed.");
    }
  }, [refreshState]);

  const cancelDemo = useCallback(() => {
    demoRunIdRef.current += 1;
    demoTimersRef.current.forEach((timer) => window.clearTimeout(timer));
    demoTimersRef.current = [];
    setDemoRunning(false);
    setDemoMessage("Demo cancelled. Manual controls remain available.");
    setFollowUnitId(null);
  }, []);

  const runDemoScenario = useCallback(async () => {
    if (demoRunning) {
      cancelDemo();
      return;
    }
    if (!snapshot || snapshot.junctions.length < 2) {
      setDemoMessage("Load the city graph before running the demo.");
      return;
    }
    const bloodItem = snapshot.facilities
      .flatMap((facility) => facility.inventory)
      .find((item) => item.itemCategory === "BLOOD" && item.qtyAvailable > 0);
    const hospitals = snapshot.facilities.filter(
      (facility) => facility.facilityType === "HOSPITAL" && (facility.icuBeds ?? 0) > 0,
    );
    if (!bloodItem || hospitals.length === 0) {
      setDemoMessage("The demo needs an ICU-capable hospital and stocked blood inventory.");
      return;
    }
    const target = hospitals.find((hospital) =>
      !hospital.inventory.some((item) => item.itemCode === bloodItem.itemCode && item.qtyAvailable > 0),
    ) ?? hospitals[0];
    const runId = demoRunIdRef.current + 1;
    demoRunIdRef.current = runId;
    setDemoRunning(true);
    setDemoMessage("Launching critical and low-priority calls…");

    const schedule = (delay: number, callback: () => void) => {
      const timer = window.setTimeout(() => {
        demoTimersRef.current = demoTimersRef.current.filter((entry) => entry !== timer);
        if (demoRunIdRef.current === runId) callback();
      }, delay);
      demoTimersRef.current.push(timer);
    };

    try {
      const primary = await api.createRequest({
        requestType: "EMERGENCY",
        priorityTier: "P1",
        originJunctionId: snapshot.junctions[Math.floor(snapshot.junctions.length / 2)].id,
        destFacilityId: target.id,
        reqBedType: "ICU_BED",
        reqItemCode: `BLOOD_${bloodItem.itemCode.replace(/^BLOOD_/, "")}`,
        engineMode: snapshot.activeEngineMode,
      });
      if (demoRunIdRef.current !== runId) return;
      const lowPriority = await api.createRequest({
        requestType: "EMERGENCY",
        priorityTier: "P4",
        originJunctionId: snapshot.junctions[snapshot.junctions.length - 1].id,
        engineMode: snapshot.activeEngineMode,
      });
      if (demoRunIdRef.current !== runId) return;

      const current = await api.state();
      if (demoRunIdRef.current !== runId) return;
      setSnapshot(current);
      setSelectedRequestId(primary.requestId);
      const assignment = current.activeAssignments.find((item) => item.requestId === primary.requestId);
      if (assignment) {
        setSelectedAssignment(assignment);
        setFollowUnitId(assignment.unitId);
      }
      setDemoMessage(
        `P1 #${primary.requestId ?? "—"}${primary.linkedBloodRequestId ? ` · linked blood #${primary.linkedBloodRequestId}` : ""} and P4 #${lowPriority.requestId ?? "—"} launched.`,
      );

      schedule(5_000, () => {
        void (async () => {
          try {
            const latest = await api.state();
            if (demoRunIdRef.current !== runId) return;
            setSnapshot(latest);
            const active = latest.activeAssignments.find((item) => item.requestId === primary.requestId);
            const request = latest.requests.find((item) => item.requestId === primary.requestId);
            const route = request?.status === "EN_ROUTE_DEST" ? active?.leg2 : active?.leg1;
            const roadId = route?.edgeIds.find((id) =>
              latest.roads.some((road) => road.id === id && !road.isBlocked),
            );
            if (roadId === undefined) {
              setDemoMessage("No active P1 route is available to block; calls remain live.");
              return;
            }
            const result = await api.toggleRoad(roadId, { isBlocked: true });
            if (demoRunIdRef.current !== runId) return;
            const alert = result.rerouteAlerts.at(-1);
            if (alert) setRerouteAlert(alert);
            const refreshed = await api.state();
            if (demoRunIdRef.current !== runId) return;
            setSnapshot(refreshed);
            setDemoMessage("Roadblock applied. Watch the reroute and cabin caution.");
          } catch (error) {
            if (demoRunIdRef.current === runId) {
              setDemoMessage(error instanceof Error ? error.message : "The roadblock step failed.");
            }
          }
        })();
      });
      schedule(12_000, () => {
        setDemoRunning(false);
        setDemoMessage("Demo sequence complete. Follow Cam remains user-controlled.");
      });
    } catch (error) {
      if (demoRunIdRef.current === runId) {
        setDemoRunning(false);
        setDemoMessage(error instanceof Error ? error.message : "The demo could not be started.");
      }
    }
  }, [demoRunning, cancelDemo, snapshot]);

  useEffect(() => () => {
    demoRunIdRef.current += 1;
    demoTimersRef.current.forEach((timer) => window.clearTimeout(timer));
    demoTimersRef.current = [];
  }, []);

  const updateCapacity = useCallback(async (facilityId: number, body: { icuBeds?: number; markStale?: boolean }) => {
    try {
      const response = await api.updateCapacity(facilityId, body);
      const lastAlert = response.rerouteAlerts.at(-1);
      if (lastAlert && typeof lastAlert === "object") {
        const alert = lastAlert as RerouteAlert;
        setRerouteAlert(alert);
        setSelectedRequestId(alert.requestId);
      }
      await refreshState();
    } catch (error) {
      setUiError(error instanceof Error ? error.message : "Hospital capacity update failed.");
    }
  }, [refreshState]);

  const updateUnitStatus = useCallback(async (unitId: number, status: UnitStatus) => {
    try {
      await api.updateUnitStatus(unitId, status);
      await refreshState();
    } catch (error) {
      setUiError(error instanceof Error ? error.message : "Fleet status update failed.");
    }
  }, [refreshState]);

  const selectAssignment = useCallback((assignment: ActiveAssignment) => {
    setSelectedAssignment(assignment);
    setSelectedRequestId(assignment.requestId);
    setRoutePreview(null);
    setRoutePreviewName("");
    setRoutePreviewAlternate(null);
    setRoutePreviewVia("");
  }, []);

  const showRoute = useCallback((
    route: RouteResult,
    facilityName: string,
    alternate: RealRoadAlternative | null = null,
    via = "",
  ) => {
    setRoutePreview(route);
    setRoutePreviewName(facilityName);
    setRoutePreviewAlternate(alternate);
    setRoutePreviewVia(via);
    setSelectedRequestId(null);
    setSelectedAssignment(null);
  }, []);

  const exportRun = async (format: "json" | "csv") => {
    if (!snapshot?.simRunId) return;
    setIsExporting(true);
    try {
      await api.exportRun(snapshot.simRunId, format);
    } catch (error) {
      setUiError(error instanceof Error ? error.message : "The simulation export failed.");
    } finally {
      setIsExporting(false);
    }
  };

  const resetCity = async () => {
    if (!window.confirm("Reset the city simulation and restore its seeded data?")) return;
    if (demoRunning) cancelDemo();
    setFollowUnitId(null);
    await handleControl({ action: "reset" });
    setRerouteAlert(null);
    setSelectedAssignment(null);
    setSelectedRequestId(null);
    setRoutePreview(null);
    setRoutePreviewAlternate(null);
    setRoutePreviewVia("");
  };

  const connectionLabel = {
    connecting: "CONNECTING",
    online: "LIVE",
    offline: "RECONNECTING",
    degraded: "DB OFFLINE",
  }[connection];

  return (
    <main className={`workspace ${mode === "control" ? "workspace-control" : "workspace-patient"}`}>
      <header className="topbar">
        <a className="brand-lockup" href="/" aria-label={`${APP_NAME} home`}>
          <span className="brand-mark"><Ambulance size={20} /></span>
          <span><strong>{APP_NAME}</strong><small>{TAGLINE}</small></span>
        </a>
        <details className="mode-switch mode-switch-menu">
          <summary><span>{mode === "patient" ? "Patient" : "Control Room"}</span><ChevronDown size={13} /></summary>
          <div className="mode-switch-popover">
            <a href="/emergency"><Sun size={15} /> Patient</a>
            <a href="/hospital"><Building2 size={15} /> Hospital Desk</a>
            <a href="/control-room"><Moon size={15} /> Control Room</a>
          </div>
        </details>
        {authUser ? (
          <div className="profile-menu">
            <button type="button" className="profile-menu-trigger" onClick={() => setProfileMenuOpen((open) => !open)}
              aria-expanded={profileMenuOpen} aria-label={`Account menu for ${authUser.fullName}`}>
              <span className="profile-initials">{authUser.fullName.split(/\s+/).map((part) => part[0]).slice(0, 2).join("").toUpperCase()}</span>
              <span className="profile-menu-name">{authUser.fullName}</span>
              <ChevronDown size={14} />
            </button>
            {profileMenuOpen && (
              <div className="profile-menu-popover">
                {authUser.role === "PATIENT" && <a href="/profile"><UserRound size={14} /> Medical Profile & History</a>}
                <button type="button" onClick={() => {
                  api.auth.signOut();
                  setAuthUser(null);
                  setProfileMenuOpen(false);
                }}><LogOut size={14} /> Sign Out</button>
              </div>
            )}
          </div>
        ) : <a className="hospital-desk-link" href="/login">Patient Portal</a>}
        <div className={`connection-indicator connection-${connection}`}>
          {connection === "online" ? <Wifi size={14} /> : connection === "offline" ? <WifiOff size={14} /> : <Activity size={14} />}
          <span className="connection-dot" />{connectionLabel}
        </div>
        <details className="workspace-menu"><summary aria-label="Open menu"><Menu size={19} /></summary><div className="workspace-menu-popover">
          <span className={`menu-connection connection-${connection}`}><i /> {connectionLabel}</span>
          <a href="/hospital"><Building2 size={15} /> Hospital Desk</a>
          {authUser?.role === "PATIENT" && <a href="/profile"><UserRound size={15} /> Profile</a>}
          <button type="button" onClick={() => setMobilePanelOpen((open) => !open)}><Menu size={15} /> {mobilePanelOpen ? "Close panel" : "Open panel"}</button>
        </div></details>
      </header>

      {mode === "control" && (
        <div className="simulation-toolbar">
          <div className="toolbar-run-state"><span className={`status-dot ${snapshot?.running ? "status-live" : ""}`} /> SIM <strong>{snapshot ? `${Math.floor(snapshot.simClockMin / 60).toString().padStart(2, "0")}:${Math.floor(snapshot.simClockMin % 60).toString().padStart(2, "0")}` : "—"}</strong></div>
          <button type="button" className="toolbar-button toolbar-play" disabled={!snapshot} onClick={() => void handleControl({ action: snapshot?.running ? "pause" : "start" })}>
            {snapshot?.running ? <RotateCcw size={14} /> : <Play size={14} />}{snapshot?.running ? "Pause" : "Start"}
          </button>
          <label className="toolbar-select"><span>Speed</span><select value={snapshot?.speed ?? 1} disabled={!snapshot} onChange={(event) => void handleControl({ action: "speed", speed: Number(event.target.value) })}><option value={1}>1×</option><option value={5}>5×</option><option value={10}>10×</option></select></label>
          <button type="button" className={`toolbar-button ${snapshot?.rushHour ? "toolbar-selected" : ""}`} disabled={!snapshot} onClick={() => void handleControl({ action: "rushHour", rushHour: !snapshot?.rushHour })}>Rush hour</button>
          <label className="toolbar-select"><span>Engine</span><select value={snapshot?.activeEngineMode ?? "DIJKSTRA"} disabled={!snapshot} onChange={(event) => void handleControl({ action: "engineMode", engineMode: event.target.value as EngineMode })}><option value="NAIVE">Naive</option><option value="DIJKSTRA">Dijkstra</option><option value="ASTAR">A*</option></select></label>
          <span className="toolbar-spacer" />
          <button type="button" className="toolbar-button toolbar-chaos" disabled={!snapshot} onClick={() => void handleControl({ action: "chaosMode" })}><AlertTriangle size={14} /> Chaos</button>
          <button type="button" className={`toolbar-button ${demoRunning ? "toolbar-demo-running" : ""}`} disabled={!snapshot} onClick={() => void runDemoScenario()}>{demoRunning ? "Cancel Demo" : "Demo Scenario"}</button>
          <button type="button" className="toolbar-button" disabled={!snapshot} onClick={() => void resetCity()}><RotateCcw size={14} /> Reset City</button>
          {demoMessage && <span className="demo-status" role="status">{demoMessage}</span>}
          <label className="toolbar-export"><Download size={14} /><select aria-label="Export simulation" value="" disabled={!snapshot || isExporting} onChange={(event) => {
            const value = event.target.value;
            if (value === "json" || value === "csv") void exportRun(value);
            event.target.value = "";
          }}><option value="">{isExporting ? "Exporting…" : "Export"}</option><option value="json">JSON</option><option value="csv">CSV</option></select><ChevronDown size={12} /></label>
        </div>
      )}

      {(connection !== "online" || uiError) && (
        <div className={`workspace-banner ${uiError ? "workspace-banner-error" : ""}`} role={uiError ? "alert" : "status"}>
          <AlertTriangle size={15} />
          <span>{uiError || connectionMessage || (connection === "connecting" ? "Checking the dispatch service…" : "Live dispatch is offline. The map and panels will reconnect automatically.")}</span>
          {connection !== "online" && <button type="button" onClick={retryConnection}>Retry</button>}
          {uiError && <button type="button" onClick={() => setUiError("")}>Dismiss</button>}
        </div>
      )}

      <div className={`workspace-body ${mode === "patient" && patientDispatch ? "workspace-body-tracking" : ""}`}>
        {mode === "patient" && patientDispatch && trackingSheetExpanded && <button type="button" className="tracking-sheet-backdrop" aria-label="Hide emergency details" onClick={() => setTrackingSheetExpanded(false)} />}
        <div className="map-column">
          <MapClientWrapper
            mode={mode}
            snapshot={snapshot}
            routePreview={routePreview}
            routePreviewName={routePreviewName}
            routePreviewAlternate={routePreviewAlternate}
            routePreviewVia={routePreviewVia}
            onClearRoute={() => {
              setRoutePreview(null);
              setRoutePreviewName("");
              setRoutePreviewAlternate(null);
              setRoutePreviewVia("");
            }}
            selectedRequestId={selectedRequestId}
            trackingDispatch={mode === "patient" ? patientDispatch : null}
            patientLocation={patientLocation}
            locationAccuracyMeters={locationAccuracyMeters}
            rerouteAlert={rerouteAlert}
            followUnitId={followUnitId}
            onFollowChange={setFollowUnitId}
            onMapLocationChange={setPatientLocationFromUser}
            onRoadUpdate={updateRoad}
            onCapacityUpdate={updateCapacity}
            onUnitStatusUpdate={updateUnitStatus}
            onAssignmentSelect={selectAssignment}
          />
        </div>
        <div className={`side-panel ${mobilePanelOpen ? "side-panel-open" : ""}`}>
          {mode === "patient" ? (
            <PatientPanel
              location={patientLocation}
              nearbyEnabled={initialLocationReady}
              locationAccuracyMeters={locationAccuracyMeters}
              liveGpsEnabled={liveGpsEnabled}
              onLiveGpsEnabledChange={setLiveGpsEnabled}
              cityBounds={searchBounds}
              originJunctionId={patientLocation && snapshot
                ? nearestJunctionId(snapshot, patientLocation.lat, patientLocation.lng)
                : null}
              engineMode={snapshot?.activeEngineMode ?? "DIJKSTRA"}
              results={nearbyResults}
              loading={nearbyLoading}
              nearbyError={nearbyError}
              snapshotReady={snapshot !== null}
              onLocationChange={setPatientLocationFromUser}
              onNearby={fetchNearby}
              onRoute={showRoute}
              onClearRoute={() => {
                setRoutePreview(null);
                setRoutePreviewName("");
                setRoutePreviewAlternate(null);
                setRoutePreviewVia("");
              }}
              onRequest={createPatientRequest}
              dispatch={patientDispatch}
              onCreateSos={createHospitalSos}
              onCancelDispatch={cancelPatientDispatch}
              onStartNewRequest={startNewPatientSession}
              onPayment={updatePatientPayment}
              onOrderMedicine={createMedicineRequest}
              signedInUser={authUser}
              onAuthUser={setAuthUser}
              onAdvanceDispatch={advancePatientDispatch}
              onUpdatePatientDetails={updatePatientDetails}
              onTrackingExpandedChange={setTrackingSheetExpanded}
            />
          ) : (
            <ControlRoomPanel
              snapshot={snapshot}
              selectedAssignment={selectedAssignment}
              alert={rerouteAlert}
              onAssignmentSelect={selectAssignment}
              onControl={handleControl}
              onCreateRequest={createRequest}
              onDismissAlert={() => setRerouteAlert(null)}
            />
          )}
        </div>
      </div>
    </main>
  );
}
