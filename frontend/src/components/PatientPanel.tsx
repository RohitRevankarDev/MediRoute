"use client";

import { AlertTriangle, ArrowUpRight, Check, ChevronDown, ChevronUp, Clock3, Copy, LocateFixed, MapPin, Navigation, Phone, Pill, Search, ShieldCheck, Siren, Truck } from "lucide-react";
import { useEffect, useRef, useState, type FormEvent } from "react";
import { api, searchAddress } from "@/lib/api";
import { APP_NAME } from "@/lib/brand";
import type { CityBounds } from "@/lib/geoAnimation";
import { getRealRoadRoute, type RealRoadAlternative } from "@/lib/realRoadRoute";
import type { EngineMode, GeocodingResult, NearbyFacilityItem, RouteResult, TrackPayload } from "@/lib/types";
import type { UserProfile } from "@/lib/types";

interface PatientPanelProps {
  location: { lat: number; lng: number } | null;
  nearbyEnabled: boolean;
  locationAccuracyMeters: number | null;
  liveGpsEnabled: boolean;
  onLiveGpsEnabledChange: (enabled: boolean) => void;
  cityBounds: CityBounds | null;
  originJunctionId: number | null;
  engineMode: EngineMode;
  results: NearbyFacilityItem[];
  loading: boolean;
  nearbyError: string;
  snapshotReady: boolean;
  onLocationChange: (lat: number, lng: number, accuracyMeters?: number) => void;
  onNearby: (params: {
    lat: number;
    lng: number;
    mode: "emergency" | "non_emergency";
    bedType?: string;
    bloodGroup?: string;
  }) => void;
  onRoute: (
    route: RouteResult,
    facilityName: string,
    alternate?: RealRoadAlternative | null,
    via?: string,
  ) => void;
  onClearRoute?: () => void;
  onRequest: (facility: NearbyFacilityItem, options: {
    bedType?: "ICU_BED" | "GENERAL_BED";
    bloodGroup?: string;
    idempotencyKey?: string;
  }) => Promise<number | null>;
  dispatch: TrackPayload | null;
  onCreateSos: (facility: NearbyFacilityItem, idempotencyKey: string) => Promise<TrackPayload>;
  onCancelDispatch: (requestId: number, reason: string) => Promise<void>;
  onStartNewRequest: () => void;
  onPayment: (status: "PAID_UPI_DEMO" | "PAID_CASH" | "COVERED_FREE") => Promise<void>;
  onOrderMedicine: (facility: NearbyFacilityItem, itemCode: string) => Promise<number>;
  signedInUser: UserProfile | null;
  onAuthUser: (user: UserProfile) => void;
  onAdvanceDispatch: (status: "EN_ROUTE_TO_HOSPITAL" | "COMPLETED") => Promise<void>;
  onUpdatePatientDetails: (details: {
    patientDisplayName?: string;
    patientContactPhone?: string;
    patientGateNote?: string;
  }) => Promise<void>;
  onTrackingExpandedChange?: (expanded: boolean) => void;
}

const BLOOD_GROUPS = ["O_NEG", "O_POS", "A_NEG", "A_POS", "B_NEG", "B_POS", "AB_NEG", "AB_POS"];
const ESCALATION_TIMEOUT_SECONDS = 90;

function formatDuration(minutes: number): string {
  return minutes < 1 ? "<1 min" : `${Math.round(minutes)} min`;
}

function formatDistance(distanceKm: number): string {
  return distanceKm < 1 ? `${Math.round(distanceKm * 1000)} m` : `${distanceKm.toFixed(1)} km`;
}

function formatLocalTime(value: string | null): string {
  return value
    ? new Date(value).toLocaleTimeString("en-IN", { hour: "numeric", minute: "2-digit", second: "2-digit", hour12: true })
    : "—";
}

function formatElapsed(seconds: number): string {
  const mins = Math.floor(seconds / 60);
  const secs = seconds % 60;
  return `${mins}:${String(secs).padStart(2, "0")}`;
}

function formatInr(amount: number): string {
  return new Intl.NumberFormat("en-IN", {
    style: "currency",
    currency: "INR",
    maximumFractionDigits: 0,
  }).format(amount);
}

export default function PatientPanel({
  location,
  nearbyEnabled,
  locationAccuracyMeters,
  liveGpsEnabled,
  onLiveGpsEnabledChange,
  cityBounds,
  originJunctionId,
  engineMode,
  results,
  loading,
  nearbyError,
  snapshotReady,
  onLocationChange,
  onNearby,
  onRoute,
  onClearRoute,
  onRequest,
  dispatch,
  onCreateSos,
  onCancelDispatch,
  onStartNewRequest,
  onPayment,
  onOrderMedicine,
  signedInUser,
  onAuthUser,
  onAdvanceDispatch,
  onUpdatePatientDetails,
  onTrackingExpandedChange,
}: PatientPanelProps) {
  const [activeTab, setActiveTab] = useState<"emergency" | "non_emergency">("emergency");
  const [bedType, setBedType] = useState<"" | "ICU_BED" | "GENERAL_BED">("");
  const [bloodGroup, setBloodGroup] = useState("");
  const [address, setAddress] = useState("");
  const [suggestions, setSuggestions] = useState<GeocodingResult[]>([]);
  const [searching, setSearching] = useState(false);
  const [locationMessage, setLocationMessage] = useState("");
  const [requestingFacility, setRequestingFacility] = useState<string | null>(null);
  const [requestLinks, setRequestLinks] = useState<Record<string, number>>({});
  const [requestErrors, setRequestErrors] = useState<Record<string, string>>({});
  const [showTurns, setShowTurns] = useState<number | null>(null);
  const [showDetails, setShowDetails] = useState(false);
  const [medicineItemCode, setMedicineItemCode] = useState("FIRST_AID");
  const [medicineRequestId, setMedicineRequestId] = useState<number | null>(null);
  const [medicineError, setMedicineError] = useState("");
  const [sosError, setSosError] = useState("");
  const [creatingSos, setCreatingSos] = useState(false);
  const [cancellingSos, setCancellingSos] = useState(false);
  const [cancelError, setCancelError] = useState("");
  const [copyMessage, setCopyMessage] = useState("");
  const [now, setNow] = useState(() => Date.now());
  const [paymentBusy, setPaymentBusy] = useState(false);
  const [paymentError, setPaymentError] = useState("");
  const [arrivalToast, setArrivalToast] = useState(false);
  const [demoActionMessage, setDemoActionMessage] = useState("");
  const [patientDisplayName, setPatientDisplayName] = useState("");
  const [patientContactPhone, setPatientContactPhone] = useState("");
  const [patientGateNote, setPatientGateNote] = useState("");
  const [savingPatientDetails, setSavingPatientDetails] = useState(false);
  const [trackingSheetExpanded, setTrackingSheetExpanded] = useState(false);
  const sheetPointerStart = useRef<number | null>(null);
  const suppressHandleClick = useRef(false);
  const updateTrackingSheetExpanded = (expanded: boolean) => {
    setTrackingSheetExpanded(expanded);
    onTrackingExpandedChange?.(expanded);
  };
  const [phoneAuthOpen, setPhoneAuthOpen] = useState(false);
  const [phoneAuthName, setPhoneAuthName] = useState("");
  const [phoneAuthDigits, setPhoneAuthDigits] = useState("");
  const [phoneAuthBusy, setPhoneAuthBusy] = useState(false);
  const [phoneAuthError, setPhoneAuthError] = useState("");
  const [cancelConfirmOpen, setCancelConfirmOpen] = useState(false);
  const [cancelReason, setCancelReason] = useState("No longer needed");
  const [advanceBusy, setAdvanceBusy] = useState(false);
  const [patientDetailsMessage, setPatientDetailsMessage] = useState("");
  const [patientDetailsError, setPatientDetailsError] = useState("");
  const [holdProgress, setHoldProgress] = useState(0);
  const [directions, setDirections] = useState<{
    facilityId: number;
    route: RouteResult;
    alternate: RealRoadAlternative | null;
    source: "dispatch" | "real";
  } | null>(null);
  const [routingFacility, setRoutingFacility] = useState<number | null>(null);
  const lockedRequests = useRef(new Set<string>());
  const routeRequestRef = useRef(0);
  const holdTimerRef = useRef<number | null>(null);
  const holdProgressTimerRef = useRef<number | null>(null);
  const lastWorkflowStatusRef = useRef<{ requestId: number; status: string } | null>(null);
  const workflowStatus = dispatch?.workflowStatus ?? dispatch?.status ?? "";
  const dispatchId = dispatch?.requestId ?? null;
  const isTrackingFocus = Boolean(dispatch && [
    "REQUESTED", "ESCALATED", "DECLINED", "ACCEPTED", "DISPATCHED", "ARRIVING",
    "ARRIVED", "EN_ROUTE_TO_HOSPITAL", "HOSPITAL_ARRIVED", "COMPLETED", "CANCELLED", "PAYMENT_PENDING",
  ].includes(workflowStatus));
  const isCompleted = workflowStatus === "COMPLETED";
  const isCancelled = workflowStatus === "CANCELLED";
  const isOnHospitalLeg = workflowStatus === "EN_ROUTE_TO_HOSPITAL";
  const isHospitalArrived = workflowStatus === "HOSPITAL_ARRIVED";

  useEffect(() => {
    setPatientDisplayName(dispatch?.patientDisplayName ?? "");
    setPatientContactPhone(dispatch?.patientContactPhone ?? "");
    setPatientGateNote(dispatch?.patientGateNote ?? "");
    setPatientDetailsMessage("");
    setPatientDetailsError("");
    setTrackingSheetExpanded(false);
    onTrackingExpandedChange?.(false);
  }, [dispatch?.requestId]);

  useEffect(() => {
    routeRequestRef.current += 1;
    setDirections(null);
    setShowTurns(null);
  }, [location]);

  useEffect(() => {
    if (!location || !nearbyEnabled || isTrackingFocus) return;
    const timer = window.setTimeout(() => onNearby({
        lat: location.lat,
        lng: location.lng,
        mode: activeTab,
        ...(activeTab === "emergency" && bedType ? { bedType } : {}),
        ...(activeTab === "emergency" && bloodGroup ? { bloodGroup } : {}),
      }), 500);
    return () => window.clearTimeout(timer);
  }, [location, nearbyEnabled, activeTab, bedType, bloodGroup, onNearby, isTrackingFocus]);

  useEffect(() => {
    const timer = window.setInterval(() => setNow(Date.now()), 1000);
    return () => window.clearInterval(timer);
  }, []);

  useEffect(() => {
    if (dispatchId === null) {
      lastWorkflowStatusRef.current = null;
      setArrivalToast(false);
      return;
    }
    const previous = lastWorkflowStatusRef.current;
    if (workflowStatus === "ARRIVED" &&
        (previous?.requestId !== dispatchId || previous.status !== "ARRIVED")) {
      setArrivalToast(true);
      const timer = window.setTimeout(() => setArrivalToast(false), 6500);
      lastWorkflowStatusRef.current = { requestId: dispatchId, status: workflowStatus };
      return () => window.clearTimeout(timer);
    }
    lastWorkflowStatusRef.current = { requestId: dispatchId, status: workflowStatus };
  }, [dispatchId, workflowStatus]);

  const showFacilityRoute = async (facility: NearbyFacilityItem) => {
    if (showTurns === facility.facilityId) {
      routeRequestRef.current += 1;
      setShowTurns(null);
      setDirections(null);
      setRoutingFacility(null);
      onClearRoute?.();
      return;
    }

    const requestId = ++routeRequestRef.current;
    setShowTurns(facility.facilityId);
    setDirections({ facilityId: facility.facilityId, route: facility.route, alternate: null, source: "dispatch" });
    onRoute(facility.route, facility.name);
    if (!location) return;

    setRoutingFacility(facility.facilityId);
    const result = await getRealRoadRoute(
      { lat: location.lat, lng: location.lng },
      { lat: facility.lat, lng: facility.lng },
    );
    if (requestId !== routeRequestRef.current) return;
    setRoutingFacility(null);
    if (result) {
      setDirections({
        facilityId: facility.facilityId,
        route: result.route,
        alternate: result.alternate,
        source: "real",
      });
      onRoute(result.route, facility.name, result.alternate, result.via);
    }
  };

  useEffect(() => {
    const controller = new AbortController();
    const timeout = window.setTimeout(async () => {
      if (address.trim().length < 3) {
        setSuggestions([]);
        setSearching(false);
        return;
      }
      setSearching(true);
      try {
        setSuggestions(await searchAddress(address, cityBounds, controller.signal));
      } catch (error) {
        if (!(error instanceof DOMException && error.name === "AbortError")) {
          setSuggestions([]);
          setLocationMessage("Address search is temporarily unavailable. You can still drop a map pin.");
        }
      } finally {
        if (!controller.signal.aborted) setSearching(false);
      }
    }, 350);
    return () => {
      window.clearTimeout(timeout);
      controller.abort();
    };
  }, [address, cityBounds]);

  const useMyLocation = () => {
    setLocationMessage("");
    if (!navigator.geolocation) {
      setLocationMessage("Location is not available in this browser.");
      return;
    }
    navigator.geolocation.getCurrentPosition(
      (position) => {
        onLocationChange(position.coords.latitude, position.coords.longitude, position.coords.accuracy);
        setSuggestions([]);
        setLocationMessage("Using your current location.");
      },
      (error) => {
        const messages: Record<number, string> = {
          1: "Location permission was denied. Search for an address or click the map.",
          2: "Your location could not be determined. Try an address or map pin.",
          3: "Location request timed out. Please try again.",
        };
        setLocationMessage(messages[error.code] ?? "Could not read your location.");
      },
      { enableHighAccuracy: true, timeout: 10000, maximumAge: 30000 },
    );
  };

  const selectSuggestion = (result: GeocodingResult) => {
    onLocationChange(result.lat, result.lng);
    setAddress(result.displayName);
    setSuggestions([]);
    setLocationMessage("Location selected.");
  };

  const ensureVerifiedCaller = () => {
    if (signedInUser?.role === "PATIENT" && signedInUser.phoneVerified && signedInUser.phone) return true;
    setPhoneAuthName(signedInUser?.fullName ?? patientDisplayName);
    setPhoneAuthDigits((signedInUser?.phone ?? patientContactPhone).replace(/^\+91/, "").replace(/\D/g, ""));
    setPhoneAuthOpen(true);
    setPhoneAuthError("");
    return false;
  };

  const signInWithPhone = async (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    if (phoneAuthBusy) return;
    setPhoneAuthBusy(true);
    setPhoneAuthError("");
    try {
      const response = await api.auth.signInWithPhone({ fullName: phoneAuthName.trim(), phone: phoneAuthDigits });
      onAuthUser(response.user);
      setPatientDisplayName(response.user.fullName);
      setPatientContactPhone(response.user.phone ?? "");
      setPhoneAuthOpen(false);
    } catch (error) {
      setPhoneAuthError(error instanceof Error ? error.message : "Patient sign-in failed.");
    } finally {
      setPhoneAuthBusy(false);
    }
  };

  const handleRequest = async (facility: NearbyFacilityItem) => {
    if (!ensureVerifiedCaller()) return;
    const key = facility.placeId ?? String(facility.facilityId);
    if (lockedRequests.current.has(key)) return;
    lockedRequests.current.add(key);
    setRequestingFacility(key);
    setRequestErrors((previous) => ({ ...previous, [key]: "" }));
    try {
      const requestId = await onRequest(facility, {
        ...(bedType ? { bedType } : {}),
        ...(bloodGroup ? { bloodGroup } : {}),
      });
      if (requestId !== null) setRequestLinks((previous) => ({ ...previous, [key]: requestId }));
    } catch (error) {
      setRequestErrors((previous) => ({
        ...previous,
        [key]: error instanceof Error ? error.message : "The request could not be submitted.",
      }));
    } finally {
      lockedRequests.current.delete(key);
      setRequestingFacility(null);
    }
  };

  const sortedResults = [...results].sort((a, b) => a.route.etaMins - b.route.etaMins);
  const filteredResults = activeTab === "emergency"
    ? sortedResults.filter((facility) => facility.facilityType === "HOSPITAL")
    : sortedResults.filter((facility) => facility.facilityType === "PHARMACY");
  const sortedHospitals = sortedResults.filter((facility) => facility.facilityType === "HOSPITAL");

  const startSos = async (preferredFacility?: NearbyFacilityItem) => {
    if (!ensureVerifiedCaller()) return;
    if (!location || originJunctionId === null || sortedHospitals.length === 0) {
      setSosError("Choose a location and wait for nearby hospitals before sending SOS.");
      return;
    }
    const target = preferredFacility ?? sortedHospitals.find((facility) => facility.capacityKnown === false) ??
      sortedHospitals.find((facility) =>
        (facility.traumaLevel ?? 0) >= 3 && (facility.generalBeds ?? 0) > 0,
      );
    if (!target) {
      setSosError("No nearby hospital currently meets P1 trauma and bed requirements. Call 108 or try again.");
      return;
    }
    setCreatingSos(true);
    setSosError("");
    try {
      const key = typeof crypto !== "undefined" && "randomUUID" in crypto
        ? `medroute-sos-${crypto.randomUUID()}`
        : `medroute-sos-${Date.now()}-${Math.random().toString(36).slice(2)}`;
      await onCreateSos(target, key);
    } catch (error) {
      setSosError(error instanceof Error ? error.message : "The emergency request could not be sent.");
    } finally {
      setCreatingSos(false);
    }
  };

  const beginHold = () => {
    if (holdTimerRef.current !== null || dispatch || creatingSos) return;
    const startedAt = Date.now();
    holdProgressTimerRef.current = window.setInterval(
      () => setHoldProgress(Math.min(100, (Date.now() - startedAt) / 15)),
      30,
    );
    holdTimerRef.current = window.setTimeout(() => {
      holdTimerRef.current = null;
      if (holdProgressTimerRef.current !== null) window.clearInterval(holdProgressTimerRef.current);
      holdProgressTimerRef.current = null;
      setHoldProgress(100);
      startSos();
    }, 1500);
  };

  const cancelHold = () => {
    if (holdTimerRef.current !== null) window.clearTimeout(holdTimerRef.current);
    if (holdProgressTimerRef.current !== null) window.clearInterval(holdProgressTimerRef.current);
    holdTimerRef.current = null;
    holdProgressTimerRef.current = null;
    setHoldProgress(0);
  };

  useEffect(() => () => {
    if (holdTimerRef.current !== null) window.clearTimeout(holdTimerRef.current);
    if (holdProgressTimerRef.current !== null) window.clearInterval(holdProgressTimerRef.current);
  }, []);

  const cancelDispatch = async () => {
    if (!dispatch || cancellingSos) return;
    setCancelConfirmOpen(false);
    setCancellingSos(true);
    setCancelError("");
    setSosError("");
    try {
      await onCancelDispatch(dispatch.requestId, cancelReason);
    } catch (error) {
      setCancelError(error instanceof Error ? error.message : "The request could not be cancelled.");
    } finally {
      setCancellingSos(false);
    }
  };

  const confirmCancelDispatch = () => {
    if (!dispatch || cancellingSos) return;
    setCancelConfirmOpen(true);
  };

  const copyLiveStatus = async () => {
    if (!dispatch) return;
    const text = `${dispatch.hospitalName ?? `${APP_NAME} emergency`} · ${dispatch.status} · ` +
      `${dispatch.remainingEtaSeconds === null ? "ETA updating" : `${Math.ceil(dispatch.remainingEtaSeconds / 60)} min ETA`} · ` +
      `${dispatch.remainingDistanceKm === null ? "" : `${dispatch.remainingDistanceKm.toFixed(1)} km away`} · ` +
      `Request #${dispatch.requestId}`;
    try {
      await navigator.clipboard.writeText(text);
      setCopyMessage("Live status copied.");
    } catch {
      setCopyMessage("Could not copy live status on this device.");
    }
  };

  const orderMedicine = async (facility: NearbyFacilityItem) => {
    const key = facility.placeId ?? String(facility.facilityId);
    setRequestingFacility(key);
    setMedicineError("");
    setMedicineRequestId(null);
    try {
      setMedicineRequestId(await onOrderMedicine(facility, medicineItemCode));
    } catch (error) {
      setMedicineError(error instanceof Error ? error.message : "The medicine order could not be submitted.");
    } finally {
      setRequestingFacility(null);
    }
  };

  const isWaiting = ["REQUESTED", "ESCALATED", "DECLINED"].includes(workflowStatus);
  const hasReached = workflowStatus === "ARRIVED";
  const requestedAt = dispatch?.requestedAt ?? dispatch?.createdAt ?? null;
  const waitingSeconds = requestedAt
    ? Math.max(0, Math.floor((now - new Date(requestedAt).getTime()) / 1000))
    : 0;
  const escalationAnchor = dispatch?.lastEscalatedAt ?? requestedAt;
  const escalationElapsedSeconds = escalationAnchor
    ? Math.max(0, Math.floor((now - new Date(escalationAnchor).getTime()) / 1000))
    : 0;
  const escalationSecondsRemaining = Math.max(0, ESCALATION_TIMEOUT_SECONDS - escalationElapsedSeconds);
  const etaAnchor = dispatch?.dispatchedAt ?? dispatch?.acceptedAt;
  const baseEtaSeconds = dispatch?.remainingEtaSeconds ?? dispatch?.initialEtaSeconds ?? 0;
  const etaTime = dispatch?.estimatedArrivalAt ? Date.parse(dispatch.estimatedArrivalAt) : NaN;
  const etaSeconds = Number.isFinite(etaTime)
    ? Math.max(0, Math.ceil((etaTime - now) / 1000))
    : Math.max(0, baseEtaSeconds - (etaAnchor
      ? Math.floor((now - new Date(etaAnchor).getTime()) / 1000)
      : 0));
  const remainingDistance = dispatch?.remainingDistanceKm ?? dispatch?.distanceKm ?? null;
  const arrivingNow = etaSeconds <= 45 || (remainingDistance !== null && remainingDistance <= 0.25);
  const tripDistanceKm = dispatch?.distanceKm ?? dispatch?.hospitalDistanceKm ?? 0;
  const fareBaseInr = dispatch?.demoFareBaseInr ?? 100;
  const farePerKmInr = dispatch?.demoFarePerKmInr ?? 15;
  const demoFareTotalInr = dispatch?.demoFareTotalInr ?? Math.round(fareBaseInr + farePerKmInr * tripDistanceKm);
  const responseSeconds = dispatch?.requestedAt && dispatch.arrivedAt
    ? Math.max(0, Math.floor((Date.parse(dispatch.arrivedAt) - Date.parse(dispatch.requestedAt)) / 1000))
    : 0;
  const legTwoSeconds = dispatch?.boardedAt && dispatch.hospitalArrivedAt
    ? Math.max(0, Math.floor((Date.parse(dispatch.hospitalArrivedAt) - Date.parse(dispatch.boardedAt)) / 1000))
    : 0;
  const paymentStatus = dispatch?.paymentStatus ?? "PENDING";
  const currentStep = hasReached ? 5
    : workflowStatus === "ARRIVING" ? 3
      : workflowStatus === "DISPATCHED" ? 2
        : ["ACCEPTED"].includes(workflowStatus) ? 1 : 0;
  const compactStep = workflowStatus === "COMPLETED" || workflowStatus === "CANCELLED" ? 3
      : ["ARRIVED", "EN_ROUTE_TO_HOSPITAL", "HOSPITAL_ARRIVED"].includes(workflowStatus) ? 3
      : ["DISPATCHED", "ARRIVING"].includes(workflowStatus) ? 2
        : workflowStatus === "ACCEPTED" ? 1 : 0;
  const trackingHeadline = isCancelled ? "Request cancelled"
    : isCompleted ? "Emergency complete"
      : isHospitalArrived ? "Arrived at hospital"
      : hasReached ? "Ambulance has arrived"
        : isWaiting ? workflowStatus === "ESCALATED" ? "Finding a hospital" : "Searching nearby hospitals"
          : isOnHospitalLeg ? "Heading to hospital"
            : arrivingNow ? "Arriving now"
              : `Arriving in ${Math.ceil(etaSeconds / 60)} min`;
  const trackingSteps = [
    { title: "Requested", at: dispatch?.requestedAt ?? null },
    { title: "Accepted", at: dispatch?.acceptedAt ?? null },
    { title: "Dispatched", at: dispatch?.dispatchedAt ?? null },
    { title: "Arriving", at: dispatch?.arrivingAt ?? null },
    { title: "Reached", at: dispatch?.arrivedAt ?? null },
  ];
  const guidance = isCompleted || hasReached
    ? "Ambulance is here outside. Don't panic — the team is reaching you right now."
    : etaSeconds > 240
      ? "Don't panic — help is confirmed and locked on the fastest route. Stay calm and keep your phone nearby."
      : etaSeconds > 120
        ? "Your ambulance is moving steadily toward you. Ask someone nearby to keep the entrance or gate clear."
        : etaSeconds > 60
          ? "Almost there — just a couple of minutes away. Breathe slowly, help is close."
          : "Just 1 minute remaining — you're going to be safe. Help is right around the corner, please be ready.";

  const choosePayment = async (status: "PAID_UPI_DEMO" | "PAID_CASH" | "COVERED_FREE") => {
    if (paymentBusy) return;
    setPaymentBusy(true);
    setPaymentError("");
    try {
      await onPayment(status);
    } catch (error) {
      setPaymentError(error instanceof Error ? error.message : "The demo payment choice could not be saved.");
    } finally {
      setPaymentBusy(false);
    }
  };

  const showDemoAction = (action: string) => {
    setDemoActionMessage(`${action} is simulated in this prototype. No external call was placed.`);
    window.setTimeout(() => setDemoActionMessage(""), 4500);
  };

  const savePatientDetails = async (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    if (!dispatch || savingPatientDetails) return;
    setSavingPatientDetails(true);
    setPatientDetailsMessage("");
    setPatientDetailsError("");
    try {
      await onUpdatePatientDetails({
        patientGateNote,
      });
      setPatientDetailsMessage("Details shared with the response desk.");
    } catch (error) {
      setPatientDetailsError(error instanceof Error ? error.message : "Patient details could not be saved.");
    } finally {
      setSavingPatientDetails(false);
    }
  };

  return (
    <aside className={`patient-panel panel-scroll ${isTrackingFocus ? "patient-panel-tracking" : ""} ${trackingSheetExpanded ? "is-sheet-expanded" : ""}`}>
      {arrivalToast && dispatch && !isTrackingFocus && (
        <div className="arrival-toast" role="status" aria-live="polite">
          <Check size={18} />
          <span><strong>Ambulance has arrived!</strong><small>Accepted {formatLocalTime(dispatch.acceptedAt)} · Arrived {formatLocalTime(dispatch.arrivedAt)}</small></span>
        </div>
      )}
      {demoActionMessage && <div className="demo-action-toast" role="status">{demoActionMessage}</div>}
      {!isTrackingFocus && <div className="panel-heading patient-heading">
        <div>
          <span className="eyebrow"><ShieldCheck size={13} /> PATIENT ASSIST</span>
          <h1>Find care nearby</h1>
          <p>Road-aware options, ranked by live dispatch ETA.</p>
        </div>
        <div className="patient-header-actions">
            <button type="button" className="emergency-108-button" onClick={() => showDemoAction("Call 108")}><Phone size={13} /> Call 108 · Demo</button>
            <div className="patient-emergency-badge"><Siren size={16} /> 24/7</div>
          </div>
      </div>}

      {isTrackingFocus && dispatch && <article className={`patient-tracking-card tracking-sheet ${trackingSheetExpanded ? "is-expanded" : "is-collapsed"}`} aria-live="polite">
        <button
          type="button"
          className="tracking-sheet-handle"
          aria-label={trackingSheetExpanded ? "Collapse emergency details" : "Expand emergency details"}
          onPointerDown={(event) => { sheetPointerStart.current = event.clientY; event.currentTarget.setPointerCapture(event.pointerId); }}
          onPointerUp={(event) => {
            const start = sheetPointerStart.current;
            sheetPointerStart.current = null;
            if (start !== null && Math.abs(event.clientY - start) > 24) {
              suppressHandleClick.current = true;
              updateTrackingSheetExpanded(event.clientY < start);
              window.setTimeout(() => { suppressHandleClick.current = false; }, 0);
            }
          }}
          onClick={() => { if (!suppressHandleClick.current) updateTrackingSheetExpanded(!trackingSheetExpanded); }}
        ><span /></button>
        <header className="tracking-sheet-sticky-header">
          <strong>{trackingSheetExpanded ? "Emergency details" : "Emergency tracking"}</strong>
          <button type="button" aria-expanded={trackingSheetExpanded} onClick={() => updateTrackingSheetExpanded(!trackingSheetExpanded)}>
            {trackingSheetExpanded ? "Hide details" : "Details"} {trackingSheetExpanded ? <ChevronDown size={16} /> : <ChevronUp size={16} />}
          </button>
        </header>
        <div className="tracking-sheet-scroll">
          <section className="tracking-peek-summary">
            <div className="tracking-peek-heading">
              <div className="tracking-peek-title"><span className={`tracking-live-dot ${isWaiting ? "is-pulsing" : ""}`} />
                <h2>{trackingHeadline}</h2></div>
              <div className="tracking-peek-badge"><strong>{!isWaiting && !isCancelled && !isCompleted && !hasReached && etaSeconds < 600 ? formatElapsed(etaSeconds) : workflowStatus}</strong><span>{workflowStatus} · #{dispatch.requestId}</span></div>
            </div>
            <p className="tracking-peek-metrics">
              {remainingDistance !== null ? `${formatDistance(remainingDistance)} away` : isWaiting ? "Finding the nearest response team" : "Route updating"}
              {!isWaiting && dispatch.estimatedArrivalAt ? ` · ETA ~${formatLocalTime(dispatch.estimatedArrivalAt)}` : ""}
              {typeof dispatch.trafficDelaySeconds === "number" ? ` · Live traffic +${Math.max(0, dispatch.trafficDelaySeconds / 60).toFixed(1)} min` : ""}
              {workflowStatus === "ACCEPTED" ? " · Includes 1 min crew prep" : ""}
            </p>
            <div className="tracking-compact-steps" aria-label="Dispatch progress">
              {["Req", "Acc", "Disp", "Arr"].map((label, index) => <div className={`tracking-compact-step ${index <= compactStep ? "is-active" : ""}`} key={label}>
                <span className="tracking-compact-dot">{index < compactStep ? <Check size={10} /> : ""}</span><small>{label}</small>
              </div>)}
            </div>
            <div className="tracking-peek-crew">
              <span className="tracking-avatar">{(dispatch.driverName ?? "DR").split(/\s+/).map((part) => part[0]).join("").slice(0, 2).toUpperCase()}</span>
              <div className="tracking-peek-crew-copy"><strong>{dispatch.driverName ?? (isWaiting ? "Response team" : "Driver details updating")}</strong><small>{dispatch.vehicleNumber ?? dispatch.callSign ?? dispatch.ambulanceType ?? "Ambulance assignment"} · {dispatch.ambulanceType ?? "Unit"}</small></div>
              <span className="tracking-peek-hospital">{dispatch.hospitalName ?? "Nearby hospital"}</span>
              {!isCancelled && !isCompleted && <button type="button" className="tracking-call-round" aria-label="Call crew" onClick={() => showDemoAction("Call Crew")}><Phone size={17} /></button>}
            </div>
          </section>

          <div className="tracking-detail-sections">
            <section className="tracking-detail-card">
              <div className="tracking-detail-title"><Clock3 size={16} /><h3>Live journey</h3></div>
              <div className="tracking-summary-grid">
                <div><small>Accepted</small><strong>{formatLocalTime(dispatch.acceptedAt)}</strong></div>
                <div><small>Arrival estimate</small><strong>{dispatch.estimatedArrivalAt ? formatLocalTime(dispatch.estimatedArrivalAt) : isWaiting ? "Searching" : "Updating"}</strong></div>
                <div><small>Distance</small><strong>{remainingDistance === null ? "—" : formatDistance(remainingDistance)}</strong></div>
                <div><small>Traffic delay</small><strong>{typeof dispatch.trafficDelaySeconds === "number" ? `+${(Math.max(0, dispatch.trafficDelaySeconds) / 60).toFixed(1)} min` : "Updating"}</strong></div>
                <div><small>Request</small><strong>#{dispatch.requestId}</strong></div>
              </div>
            </section>

            <section className="tracking-detail-card">
              <div className="tracking-detail-title"><Navigation size={16} /><h3>Response timeline</h3></div>
              <ol className="tracking-timeline">
                {[
                  { label: "Request sent", at: requestedAt, reached: true },
                  { label: "Hospital accepted", at: dispatch.acceptedAt, reached: Boolean(dispatch.acceptedAt) },
                  { label: "Ambulance dispatched", at: dispatch.dispatchedAt, reached: Boolean(dispatch.dispatchedAt) || ["DISPATCHED", "ARRIVING", "ARRIVED", "EN_ROUTE_TO_HOSPITAL", "COMPLETED"].includes(workflowStatus) },
                  { label: "Arrived at pickup", at: dispatch.arrivedAt, reached: Boolean(dispatch.arrivedAt) || hasReached || isOnHospitalLeg || isHospitalArrived || isCompleted },
                  ...(isOnHospitalLeg || isHospitalArrived || isCompleted ? [
                    { label: "Patient onboard · Heading to ER", at: dispatch.boardedAt ?? null, reached: Boolean(dispatch.boardedAt) || isHospitalArrived || isCompleted },
                    { label: "Arrived at hospital", at: dispatch.hospitalArrivedAt ?? null, reached: Boolean(dispatch.hospitalArrivedAt) || isHospitalArrived || isCompleted },
                  ] : []),
                  ...(isCompleted ? [{ label: "Handover complete", at: dispatch.completedAt ?? null, reached: true }] : []),
                ].map((step) => <li className={step.reached ? "is-reached" : ""} key={step.label}>
                  <span className="tracking-timeline-dot">{step.reached && <Check size={11} />}</span><span><strong>{step.label}</strong><small>{step.at ? formatLocalTime(step.at) : "Waiting for update"}</small></span>
                </li>)}
              </ol>
            </section>

            <section className="tracking-detail-card tracking-full-crew">
              <div className="tracking-detail-title"><Truck size={16} /><h3>Ambulance & hospital</h3></div>
              <strong className="tracking-detail-hospital">{dispatch.hospitalName ?? "Hospital assignment in progress"}</strong>
              <p>{dispatch.vehicleNumber ?? dispatch.callSign ?? "Ambulance being assigned"} · {dispatch.ambulanceType ?? "Response unit"}</p>
              <div className="tracking-detail-person"><span className="tracking-avatar">{(dispatch.driverName ?? "DR").split(/\s+/).map((part) => part[0]).join("").slice(0, 2).toUpperCase()}</span><span><strong>{dispatch.driverName ?? "Response driver"}</strong><small>{dispatch.driverPhone === "DEMO ONLY" ? "Demo contact · no calls" : dispatch.driverPhone ?? "Driver contact pending"}</small></span></div>
              {dispatch.nurseName && <p className="tracking-detail-nurse">Paramedic / nurse · {dispatch.nurseName}</p>}
              {!isCancelled && !isCompleted && <div className="tracking-detail-call-row"><button type="button" className="tracking-call-primary" onClick={() => showDemoAction("Call Crew")}><Phone size={16} /> Call Crew</button>{dispatch.hospitalPhone && <button type="button" className="tracking-call-secondary" onClick={() => showDemoAction("Call Hospital Desk")}><Phone size={15} /> Hospital</button>}</div>}
            </section>

            <section className="tracking-detail-card">
              <div className="tracking-detail-title"><MapPin size={16} /><h3>Pickup contact & gate note</h3></div>
              <div className="tracking-contact-row"><span>{patientDisplayName || dispatch.patientDisplayName || signedInUser?.fullName || "Patient"}</span><strong>{patientContactPhone || dispatch.patientContactPhone || signedInUser?.phone || "Contact not provided"}</strong></div>
              {!isCancelled && !isCompleted && !isOnHospitalLeg && !isHospitalArrived && <form className="tracking-gate-form" onSubmit={(event) => void savePatientDetails(event)}>
                <input aria-label="Gate or entrance note (optional)" placeholder="Gate / entrance note (optional)" maxLength={200} value={patientGateNote} onChange={(event) => setPatientGateNote(event.target.value)} />
                <button type="submit" disabled={savingPatientDetails}>{savingPatientDetails ? "Saving…" : "Save gate note"}</button>
                {patientDetailsMessage && <small role="status">{patientDetailsMessage}</small>}
                {patientDetailsError && <small className="field-error" role="alert">{patientDetailsError}</small>}
              </form>}
            </section>

            {isWaiting && <div className="tracking-wait-note"><span className="tracking-radar"><i /><i /><i /></span><div><strong>{workflowStatus === "DECLINED" ? "Finding the next response team" : `Alerting ${dispatch.hospitalName ?? "Hospital Desk"}`}</strong><small>Sent {formatElapsed(waitingSeconds)} ago · automatic escalation in {formatElapsed(escalationSecondsRemaining)}</small></div></div>}
            {hasReached && !isCompleted && <><button type="button" className="tracking-call-primary" disabled={advanceBusy} onClick={async () => { setAdvanceBusy(true); try { await onAdvanceDispatch("EN_ROUTE_TO_HOSPITAL"); } catch (error) { setSosError(error instanceof Error ? error.message : "The trip could not be started."); } finally { setAdvanceBusy(false); } }}>{advanceBusy ? "Starting trip…" : "Confirm pickup · Head to hospital"}</button><small className="tracking-simulate-helper">Crew confirms boarding in real dispatch · tap to simulate</small></>}
            {isHospitalArrived && !isCompleted && <><div className="tracking-hospital-arrived-note"><strong>At the hospital ER gate</strong><small>The crew can confirm handover from the Hospital Desk.</small></div><button type="button" className="tracking-call-primary" disabled={advanceBusy} onClick={async () => { setAdvanceBusy(true); try { await onAdvanceDispatch("COMPLETED"); } catch (error) { setSosError(error instanceof Error ? error.message : "Handover could not be completed."); } finally { setAdvanceBusy(false); } }}>{advanceBusy ? "Completing handover…" : "Simulate handover complete"}</button></>}
            {isCompleted && <section className="tracking-detail-card tracking-completion-card"><div className="tracking-detail-title"><Check size={17} /><h3>Trip summary</h3></div><div className="tracking-completion-badge">Demo Simulation · ₹0</div><div className="tracking-completion-facts"><div><small>Requested</small><strong>{formatLocalTime(dispatch.requestedAt)}</strong></div><div><small>Accepted</small><strong>{formatLocalTime(dispatch.acceptedAt)}</strong></div><div><small>Dispatched</small><strong>{formatLocalTime(dispatch.dispatchedAt)}</strong></div><div><small>Arrived at pickup</small><strong>{formatLocalTime(dispatch.arrivedAt)}</strong></div><div><small>Onboard / heading to ER</small><strong>{formatLocalTime(dispatch.boardedAt ?? null)}</strong></div><div><small>Arrived at hospital</small><strong>{formatLocalTime(dispatch.hospitalArrivedAt ?? null)}</strong></div><div><small>Completed</small><strong>{formatLocalTime(dispatch.completedAt ?? null)}</strong></div><div><small>Leg 1 response</small><strong>{formatElapsed(responseSeconds)}</strong></div><div><small>Leg 2 transport</small><strong>{formatElapsed(legTwoSeconds)}</strong></div><div><small>Trip distance</small><strong>{formatDistance(tripDistanceKm)}</strong></div><div><small>Crew</small><strong>{dispatch.driverName ?? "Response crew"}</strong></div><div><small>Hospital</small><strong>{dispatch.hospitalName ?? "Assigned hospital"}</strong></div></div><button type="button" className="button button-primary" onClick={onStartNewRequest}>Back to Home · New Request</button><a className="tracking-past-trips-link" href="/profile#past-trips">View Past Trips</a></section>}
            {isCancelled && <button type="button" className="button button-primary" onClick={onStartNewRequest}>Book a new ambulance</button>}
            {cancelError && <div className="cancel-retry-banner" role="alert"><span>{cancelError}</span><button type="button" className="button button-outline button-small" disabled={cancellingSos} onClick={() => void cancelDispatch()}>Retry cancel</button></div>}
            {["REQUESTED", "ESCALATED", "DECLINED", "ACCEPTED", "DISPATCHED", "ARRIVING", "ARRIVED"].includes(workflowStatus) && <button type="button" className="tracking-cancel-bottom" disabled={cancellingSos} onClick={confirmCancelDispatch}>{cancellingSos ? "Cancelling…" : "Cancel Request"}</button>}
          </div>
        </div>
      </article>}

      {!isTrackingFocus && <div className="location-tools">
        <label className="search-field">
          <Search size={16} />
          <input
            value={address}
            onChange={(event) => setAddress(event.target.value)}
            placeholder="Search near your location..."
            aria-label="Search an address"
          />
          {searching && <span className="spinner-small" aria-label="Searching" />}
        </label>
        {suggestions.length > 0 && (
          <div className="address-suggestions">
            {suggestions.map((result, index) => (
              <button type="button" key={`${result.lat}-${result.lng}-${index}`} onClick={() => selectSuggestion(result)}>
                <MapPin size={14} /><span>{result.displayName}</span>
              </button>
            ))}
          </div>
        )}
        <div className="location-row">
          <button type="button" className="button button-outline button-location" onClick={useMyLocation}>
            <LocateFixed size={15} /> Use My Location
          </button>
          <button
            type="button"
            className={`button button-outline button-location ${liveGpsEnabled ? "gps-toggle-active" : ""}`}
            aria-pressed={liveGpsEnabled}
            onClick={() => onLiveGpsEnabledChange(!liveGpsEnabled)}
          >
            <LocateFixed size={15} /> {liveGpsEnabled ? "Live GPS on" : "Live GPS"}
          </button>
          <span className="location-hint"><MapPin size={12} /> Or click the map to drop a pin</span>
        </div>
        {locationMessage && <p className="inline-message" role="status">{locationMessage}</p>}
        {location && (
          <p className="coordinate-readout">Selected point · {location.lat.toFixed(5)}, {location.lng.toFixed(5)}</p>
        )}
        {location && typeof locationAccuracyMeters === "number" && Number.isFinite(locationAccuracyMeters) && (
          <p className="accuracy-chip" role="status">
            {liveGpsEnabled ? "Live GPS" : "Approx"} · ±{locationAccuracyMeters >= 1000
              ? `${(locationAccuracyMeters / 1000).toFixed(1)} km`
              : `${Math.round(locationAccuracyMeters)} m`}
          </p>
        )}
      </div>}

      {!isTrackingFocus && <div className="segmented-tabs patient-tabs" role="tablist" aria-label="Care type">
        <button type="button" role="tab" aria-selected={activeTab === "emergency"} className={activeTab === "emergency" ? "is-active" : ""} onClick={() => setActiveTab("emergency")}>
          <Siren size={14} /> Emergency · P1/P2
        </button>
        <button type="button" role="tab" aria-selected={activeTab === "non_emergency"} className={activeTab === "non_emergency" ? "is-active" : ""} onClick={() => setActiveTab("non_emergency")}>
          <Pill size={14} /> Order medicines · P4
        </button>
      </div>}

      {!isTrackingFocus && activeTab === "emergency" && (
        <div className="sos-launcher">
          {!dispatch ? (
            <>
              <button
                type="button"
                className="hold-sos-button"
                disabled={creatingSos || !location || !snapshotReady}
                onPointerDown={beginHold}
                onPointerUp={cancelHold}
                onPointerLeave={cancelHold}
                onPointerCancel={cancelHold}
                onContextMenu={(event) => event.preventDefault()}
                aria-label="Press and hold for one and a half seconds to send an SOS"
              >
                <span className="hold-sos-progress" style={{ background: `conic-gradient(#fff ${holdProgress}%, #ffffff50 ${holdProgress}% 100%)` }} />
                <span><strong>{creatingSos ? "SENDING SOS…" : "HOLD FOR SOS"}</strong><small>{creatingSos ? "Saving request securely" : "1.5 seconds · P1 ambulance"}</small></span>
              </button>
              <button type="button" className="emergency-108-button" onClick={() => showDemoAction("Call 108")}><Phone size={13} /> Call 108 · Demo</button>
              <p className="honesty-line">Your request is saved by {APP_NAME} and stays visible after refresh.</p>
              <details className="optional-emergency-details" open={showDetails} onToggle={(event) => setShowDetails(event.currentTarget.open)}>
                <summary>Add details (optional)</summary>
                <div className="filter-row">
                  <label className="select-field">
                    <span>Bed type</span>
                    <select value={bedType} onChange={(event) => setBedType(event.target.value as "" | "ICU_BED" | "GENERAL_BED")}>
                      <option value="">Any bed</option>
                      <option value="ICU_BED">ICU bed</option>
                      <option value="GENERAL_BED">General bed</option>
                    </select>
                  </label>
                  <label className="select-field">
                    <span>Blood group</span>
                    <select value={bloodGroup} onChange={(event) => setBloodGroup(event.target.value)}>
                      <option value="">Any blood group</option>
                      {BLOOD_GROUPS.map((group) => <option value={group} key={group}>{group.replace("_", " ")}</option>)}
                    </select>
                  </label>
                </div>
              </details>
              {sosError && <p className="field-error" role="alert">{sosError}</p>}
            </>
          ) : (
            <article className="patient-tracking-card" aria-live="polite">
              <div className={`tracking-status-banner ${isCancelled ? "is-cancelled" : isCompleted || hasReached ? "is-arrived" : isWaiting ? "is-waiting" : "is-live"}`}>
                <span className="tracking-live-dot" />
                <span>{isCancelled ? "Request cancelled" : isCompleted ? "After-care summary" : hasReached ? "Ambulance has arrived" : isWaiting
                  ? workflowStatus === "DECLINED" ? "Escalating your request" : `Alerting ${dispatch.hospitalName ?? "the nearest hospital"}…`
                  : workflowStatus === "ARRIVING" ? "ARRIVING NOW" : workflowStatus}</span>
                <small>#{dispatch.requestId}</small>
              </div>
              {signedInUser?.role === "PATIENT" && (
                <span className="tracking-auth-chip">Signed in as {signedInUser.fullName}</span>
              )}
              {signedInUser?.role === "PATIENT" && !isCompleted && !isCancelled && (
                <form className="guest-patient-details" onSubmit={(event) => void savePatientDetails(event)}>
                  <div><strong>Verified contact</strong><small>{signedInUser.fullName} · {signedInUser.phone}</small></div>
                  <input aria-label="Gate or entrance note (optional)" placeholder="Gate / entrance note (optional)" maxLength={200}
                    value={patientGateNote} onChange={(event) => setPatientGateNote(event.target.value)} />
                  <button type="submit" className="button button-outline button-small" disabled={savingPatientDetails}>
                    {savingPatientDetails ? "Saving…" : "Save gate note"}
                  </button>
                  {patientDetailsMessage && <small role="status">{patientDetailsMessage}</small>}
                  {patientDetailsError && <small className="field-error" role="alert">{patientDetailsError}</small>}
                </form>
              )}

              {isWaiting ? (
                <div className="tracking-wait-state">
                  <span className="tracking-radar" aria-hidden="true"><i /><i /><i /></span>
                  <h2>{workflowStatus === "DECLINED" ? "Finding the next response team" : `Alerting ${dispatch.hospitalName ?? "Hospital Desk"}…`}</h2>
                  <p>Sent {formatElapsed(waitingSeconds)} ago · {formatLocalTime(requestedAt)}</p>
                  <p className="tracking-fallback-note">
                    {workflowStatus === "DECLINED"
                      ? "Your request has been handed to the Control Room for the next response team."
                      : <>If unanswered, this request automatically escalates to the next nearest hospital or Control Room in <strong className="tracking-escalation-clock">{escalationSecondsRemaining > 0 ? formatElapsed(escalationSecondsRemaining) : "now"}</strong>.</>}
                  </p>
                  <div className="tracking-action-row">
                    <button type="button" className="button button-outline button-small" disabled={cancellingSos} onClick={confirmCancelDispatch}>
                      {cancellingSos ? "Cancelling…" : "Cancel Request"}
                    </button>
                    <button type="button" className="button button-danger button-small" onClick={() => showDemoAction("Call 108")}><Phone size={13} /> Call 108 · Demo</button>
                  </div>
                </div>
              ) : isCompleted ? (
                <div className="tracking-payment-state">
                  <div className="tracking-arrived-icon"><Check size={25} /></div>
                  <h2>Demo fare · After-care summary</h2>
                  <p className="tracking-payment-intro">Emergency dispatch is never blocked by payment.</p>
                  <div className="tracking-receipt">
                    <div><span>Hospital</span><strong>{dispatch.hospitalName ?? "Assigned hospital"}</strong></div>
                    <div><span>Ambulance</span><strong>{dispatch.vehicleNumber ?? dispatch.callSign ?? dispatch.ambulanceType ?? "Response unit"}</strong></div>
                    <div><span>Distance traveled</span><strong>{formatDistance(tripDistanceKm)}</strong></div>
                    <div><span>Total response time</span><strong>{formatElapsed(responseSeconds)}</strong></div>
                    <div><span>Base pickup</span><strong>{formatInr(fareBaseInr)}</strong></div>
                    <div><span>Distance rate</span><strong>{formatInr(farePerKmInr)} × {tripDistanceKm.toFixed(1)} km</strong></div>
                    <div className="tracking-receipt-total"><span>Demo Estimate</span><strong>{formatInr(demoFareTotalInr)}</strong></div>
                  </div>
                  {paymentStatus === "PENDING" ? (
                    <div className="tracking-payment-actions">
                      <button type="button" className="button button-primary" disabled={paymentBusy} onClick={() => void choosePayment("PAID_UPI_DEMO")}>
                        {paymentBusy ? "Saving…" : "Pay via UPI (Demo)"}
                      </button>
                      <button type="button" className="button button-outline" disabled={paymentBusy} onClick={() => void choosePayment("PAID_CASH")}>Paid by Cash</button>
                      <button type="button" className="button button-outline button-small" disabled={paymentBusy} onClick={() => void choosePayment("COVERED_FREE")}>Free / Govt 108 Coverage</button>
                    </div>
                  ) : (
                    <div className="tracking-payment-complete" role="status">
                      <Check size={15} /> Payment Completed · {paymentStatus.replace(/_/g, " ")}
                    </div>
                  )}
                  {paymentError && <p className="field-error" role="alert">{paymentError}</p>}
                  <button type="button" className="button button-primary" onClick={onStartNewRequest}>Start New Request</button>
                  <button type="button" className="button button-outline button-small" onClick={onStartNewRequest}>Back to Nearby Care</button>
                </div>
              ) : isCancelled ? (
                <div className="tracking-arrived-state">
                  <div className="tracking-arrived-icon"><Check size={25} /></div>
                  <h2>Request cancelled</h2>
                  <p>{dispatch.cancelReason ? `Reason: ${dispatch.cancelReason}` : "The ambulance was released."}</p>
                  <button type="button" className="button button-primary" onClick={onStartNewRequest}>Book New Ambulance</button>
                  <button type="button" className="button button-outline button-small" onClick={onStartNewRequest}>Back to Map</button>
                </div>
              ) : hasReached ? (
                <div className="tracking-arrived-state">
                  <div className="tracking-arrived-icon"><Check size={25} /></div>
                  <h2>Ambulance has arrived</h2>
                  <p>Crew reached you. Confirm pickup when everyone is ready to travel.</p>
                  <strong>Arrived in {formatElapsed(responseSeconds)}</strong>
                  <button type="button" className="button button-primary" disabled={advanceBusy} onClick={async () => {
                    setAdvanceBusy(true);
                    try { await onAdvanceDispatch("EN_ROUTE_TO_HOSPITAL"); }
                    catch (error) { setSosError(error instanceof Error ? error.message : "The trip could not be started."); }
                    finally { setAdvanceBusy(false); }
                  }}>{advanceBusy ? "Starting trip…" : "Confirm Pickup · Heading to Hospital"}</button>
                  <button type="button" className="button button-outline button-small" disabled={cancellingSos} onClick={confirmCancelDispatch}>Cancel before boarding</button>
                </div>
              ) : (
                <>
                  <div className="tracking-eta-hero">
                    <span className="eyebrow"><Truck size={14} /> {isOnHospitalLeg ? "TRIP TO HOSPITAL" : "LIVE AMBULANCE TRACKING"}</span>
                    <h2>{isOnHospitalLeg ? `Heading to ${dispatch.hospitalName ?? "hospital"}` : arrivingNow ? "Arriving now" : `Arriving in ${Math.ceil(etaSeconds / 60)} min${Math.ceil(etaSeconds / 60) === 1 ? "" : "s"}`}</h2>
                    {etaSeconds < 600 && !arrivingNow && <strong className="tracking-countdown">{formatElapsed(etaSeconds)}</strong>}
                    <div className="tracking-meta-row">
                      <span>Accepted at {formatLocalTime(dispatch.acceptedAt)}</span>
                      <span>ETA ~{formatLocalTime(dispatch.estimatedArrivalAt)}</span>
                      {remainingDistance !== null && <span>{formatDistance(remainingDistance)} away</span>}
                    </div>
                    {dispatch.trafficSource && (
                      <div className="tracking-traffic-meta">
                        <span className={`tracking-traffic-badge ${dispatch.trafficSource === "TOMTOM_LIVE" ? "is-live" : ""}`}>
                          {dispatch.trafficSource === "TOMTOM_LIVE" ? "LIVE TRAFFIC" : "IST TRAFFIC PROFILE"}
                        </span>
                        {typeof dispatch.trafficDelaySeconds === "number" &&
                          <span>Traffic impact +{Math.max(0, dispatch.trafficDelaySeconds / 60).toFixed(1)} min</span>}
                        {dispatch.extendedEtaFlag &&
                          <span>Long-distance response · desk can prioritize a faster unit</span>}
                        {typeof dispatch.simSpeedMultiplier === "number" && dispatch.simSpeedMultiplier > 1 &&
                          <span>Demo playback {dispatch.simSpeedMultiplier}×</span>}
                      </div>
                    )}
                  </div>
                  <div className="tracking-stepper" aria-label="Dispatch progress">
                    {trackingSteps.map((step, index) => (
                      <div className={`tracking-step ${index < currentStep ? "is-complete" : ""} ${index === currentStep ? "is-current" : ""}`} key={step.title}>
                        <span className="tracking-step-marker">{index < currentStep ? <Check size={12} /> : index + 1}</span>
                        <span className="tracking-step-copy"><strong>{step.title}</strong><small>{step.at ? formatLocalTime(step.at) : "Pending"}</small></span>
                      </div>
                    ))}
                  </div>
                  <div className="tracking-crew-card">
                    <div className="tracking-crew-heading">
                      <div><strong>{dispatch.hospitalName ?? "Assigned hospital"}</strong><span>{dispatch.ambulanceType ?? "Ambulance"} Ambulance · {dispatch.vehicleNumber ?? dispatch.callSign ?? "Unit assigned"}</span></div>
                      <span className="tracking-unit-badge">{dispatch.ambulanceType ?? "ALS"}</span>
                    </div>
                    <div className="tracking-crew-person">
                      <span className="tracking-avatar">{(dispatch.driverName ?? "DR").split(/\s+/).map((part) => part[0]).join("").slice(0, 2).toUpperCase()}</span>
                      <div><strong>{dispatch.driverName ?? "Response driver"}</strong><small>Driver</small></div>
                      {dispatch.driverPhone && dispatch.driverPhone !== "DEMO ONLY" &&
                        <button type="button" className="button button-outline button-small" onClick={() => showDemoAction("Call Driver")}><Phone size={13} /> Call Driver · Demo</button>}
                      {dispatch.driverPhone === "DEMO ONLY" &&
                        <span className="tracking-demo-contact">DEMO ONLY · no calls</span>}
                    </div>
                    <div className="tracking-nurse-row"><span>Paramedic / nurse</span><strong>{dispatch.nurseName ?? "On-duty response team"}</strong></div>
                    <div className="tracking-action-row">
                      {dispatch.hospitalPhone && <button type="button" className="button button-outline button-small" onClick={() => showDemoAction("Call Hospital Desk")}><Phone size={13} /> Call Hospital Desk · Demo</button>}
                      <button type="button" className="button button-danger button-small" onClick={() => showDemoAction("Call 108")}><Phone size={13} /> Call 108 · Demo</button>
                      <button type="button" className="button button-outline button-small" onClick={() => void copyLiveStatus()}><Copy size={13} /> Copy Live Status</button>
                    </div>
                    {copyMessage && <small className="tracking-copy-message" role="status">{copyMessage}</small>}
                  </div>
                  <p className="tracking-guidance">{guidance}</p>
                  {["ACCEPTED", "DISPATCHED", "ARRIVING"].includes(workflowStatus) && (
                    <button type="button" className="button button-outline button-small" disabled={cancellingSos} onClick={confirmCancelDispatch}>
                      {cancellingSos ? "Cancelling…" : "Cancel Request"}
                    </button>
                  )}
                </>
              )}
              {sosError && <p className="field-error" role="alert">{sosError}</p>}
              {cancelError && <div className="cancel-retry-banner" role="alert">
                <span>{cancelError}</span>
                <button type="button" className="button button-outline button-small" disabled={cancellingSos} onClick={() => void cancelDispatch()}>
                  {cancellingSos ? "Cancelling…" : "Retry cancel"}
                </button>
              </div>}
            </article>
          )}
        </div>
      )}

      {!isTrackingFocus && activeTab === "non_emergency" && (
        <div className="medicine-order-intro">
          <label className="select-field"><span>Demo medicine basket</span>
            <select value={medicineItemCode} onChange={(event) => setMedicineItemCode(event.target.value)}>
              <option value="FIRST_AID">Bandages / first-aid supplies</option>
              <option value="TRAUMA_KIT">First-aid kit</option>
              <option value="INSULIN">Insulin · cold-chain delivery</option>
            </select>
          </label>
          <p>Uses a normal delivery rider — emergencies are always prioritized first.</p>
          {medicineError && <p className="field-error" role="alert">{medicineError}</p>}
          {medicineRequestId !== null && <a className="tracking-link" href={`/track/${medicineRequestId}`}>Track delivery #{medicineRequestId} <ArrowUpRight size={14} /></a>}
        </div>
      )}

      {!isTrackingFocus && <>
      <div className="results-heading">
        <div>
          <h2>{activeTab === "emergency" ? "Nearest hospitals" : "Nearby pharmacies"}</h2>
          <span>{filteredResults.length} options · sorted by road ETA</span>
        </div>
        <button
          type="button"
          className="icon-button"
          title="Refresh nearby results"
          disabled={!location || loading}
          onClick={() => location && onNearby({
            lat: location.lat,
            lng: location.lng,
            mode: activeTab,
            ...(bedType ? { bedType } : {}),
            ...(bloodGroup ? { bloodGroup } : {}),
          })}
        >
          <RotateCwIcon />
        </button>
      </div>

      {loading && <div className="result-loading"><span className="spinner-small" /> Finding facilities by road…</div>}
      {!loading && nearbyError && (
        <div className="nearby-fallback-notice" role="status">
          <span>{nearbyError}</span>
          <button type="button" className="button button-outline button-small" disabled={!location} onClick={() => location && onNearby({
            lat: location.lat,
            lng: location.lng,
            mode: activeTab,
            ...(bedType ? { bedType } : {}),
            ...(bloodGroup ? { bloodGroup } : {}),
          })}>Retry</button>
        </div>
      )}
      {!loading && !snapshotReady && <div className="empty-panel"><AlertTriangle size={18} /><span>Connect the dispatch service to see live care options.</span></div>}
      {!loading && snapshotReady && !location && <div className="empty-panel"><MapPin size={18} /><span>Choose your location to find the fastest care options.</span></div>}
      {!loading && location && filteredResults.length === 0 && (
        <div className="empty-panel"><MapPin size={18} /><span>No matching facilities were found nearby. Try another location or filters.</span></div>
      )}

      <div className="facility-list">
        {filteredResults.map((facility, index) => {
          const facilityKey = facility.placeId ?? String(facility.facilityId);
          const requestId = requestLinks[facilityKey];
          return (
            <article className={`facility-card ${index === 0 ? "facility-card-fastest" : ""}`} key={facilityKey}>
              <div className="facility-card-top">
                <span className={`facility-type-chip facility-chip-${facility.facilityType.toLowerCase()}`}>{facility.facilityType.replace("_", " ")}</span>
                <span className="eta-chip"><Clock3 size={13} /> {formatDuration(facility.route.etaMins)}</span>
              </div>
              <h3>{facility.name}</h3>
              <p className="facility-subtitle">{facility.address || facility.zone} · {formatDistance(facility.route.distanceKm)} {facility.routeSource === "OSRM" || facility.routeSource === "CITY_GRAPH" || facility.routeSource === "TRAFFIC_ENGINE" ? "by road" : "estimated"}</p>
              {facility.facilityType === "HOSPITAL" && facility.isStale && facility.capacityKnown !== false && (
                <div className="stale-warning"><AlertTriangle size={13} /> Capacity data may be out of date</div>
              )}
              <div className="facility-facts">
                {facility.facilityType === "HOSPITAL" && (
                  facility.capacityKnown === false
                    ? <span>Capacity not reported by map source</span>
                    : <>
                    <span><b>{facility.icuBeds ?? "—"}</b> ICU</span>
                    <span><b>{facility.generalBeds ?? "—"}</b> general</span>
                    <span><b>{facility.traumaLevel ?? "—"}</b> trauma</span>
                  </>
                )}
                {facility.capacityKnown !== false &&
                  (facility.facilityType === "HOSPITAL" || facility.facilityType === "BLOOD_BANK") && (
                  <span className={facility.bloodAvailable ? "blood-available" : "blood-unavailable"}>
                    <b>{facility.bloodAvailable ? "●" : "—"}</b>
                    {facility.facilityType === "BLOOD_BANK"
                      ? facility.bloodAvailable ? "Blood stock available" : "No reported blood stock"
                      : facility.bloodAvailable ? "Blood available" : "No requested blood"}
                  </span>
                )}
                {facility.is24x7 && <span><b>24/7</b> open</span>}
                {facility.phone && <button type="button" className="facility-demo-contact" onClick={() => showDemoAction("Facility contact")}>
                  <Phone size={12} /> {facility.phone} · Demo
                </button>}
              </div>
              <div className="facility-actions">
                <button type="button" className="button button-outline button-small" onClick={() => {
                  void showFacilityRoute(facility);
                }}>
                  <Navigation size={14} /> {showTurns === facility.facilityId ? "Hide Directions" : "Show Fastest Route"}
                </button>
                {activeTab === "emergency" && (
                  <button
                    type="button"
                    className="button button-sos button-small"
                    disabled={Boolean(dispatch) || creatingSos}
                    onClick={() => void startSos(facility)}
                  >
                    <Siren size={14} /> Alert this hospital
                  </button>
                )}
                {activeTab === "non_emergency" && (
                  <button type="button" className="button button-primary button-small" disabled={requestingFacility === facilityKey} onClick={() => void orderMedicine(facility)}>
                    {requestingFacility === facilityKey ? <span className="spinner-small" /> : <Pill size={14} />} Order P4
                  </button>
                )}
              </div>
              {showTurns === facility.facilityId && (
                <div className="turn-list">
                  {(() => {
                    const selected = directions?.facilityId === facility.facilityId ? directions : null;
                    const route = selected?.route ?? facility.route;
                    return (
                      <>
                        <div className="turn-list-title"><Navigation size={13} /> Directions · {route.etaMins.toFixed(1)} min · {route.distanceKm.toFixed(1)} km {selected?.source === "real" ? "· real roads" : "· dispatch estimate"}</div>
                        {routingFacility === facility.facilityId && <p className="directions-loading">Loading real-road directions…</p>}
                        {selected?.alternate && (
                          <p className="directions-alternate">Alternate: {selected.alternate.etaMins.toFixed(1)} min · {selected.alternate.distanceKm.toFixed(1)} km</p>
                        )}
                        {route.turns.length > 0
                          ? route.turns.map((turn, turnIndex) => (
                      <div className="turn-row" key={`${turn.junctionId}-${turnIndex}`}>
                        <span>{turnIndex + 1}</span><p>{turn.instructionText}</p><small>{Math.round(turn.distanceMeters)} m</small>
                      </div>
                          ))
                          : <p className="muted-copy">Follow the highlighted route to the facility.</p>}
                      </>
                    );
                  })()}
                </div>
              )}
              {requestId !== undefined && (
                <a className="tracking-link" href={`/track/${requestId}`}>Track request #{requestId} <ArrowUpRight size={14} /></a>
              )}
              {requestErrors[facilityKey] && <p className="field-error" role="alert">{requestErrors[facilityKey]}</p>}
            </article>
          );
        })}
      </div>

      <p className="panel-footnote">Facility ETAs use the dispatch road graph.</p>
      </>}
      {phoneAuthOpen && <div className="medroute-modal-backdrop" role="presentation">
        <section className="medroute-verify-modal" role="dialog" aria-modal="true" aria-labelledby="phone-verify-title">
          <button type="button" className="medroute-modal-close" aria-label="Close sign in" onClick={() => setPhoneAuthOpen(false)}>×</button>
          <span className="eyebrow">BEFORE BOOKING</span>
          <h2 id="phone-verify-title">Patient sign in</h2>
          <p>Enter your name and mobile number to continue. We’ll share this contact with the response crew.</p>
          <form onSubmit={(event) => void signInWithPhone(event)}>
            <label>Full name<input required minLength={2} maxLength={160} value={phoneAuthName} onChange={(event) => setPhoneAuthName(event.target.value)} autoComplete="name" /></label>
            <label>Indian mobile number <span className="auth-optional">+91</span><input required inputMode="numeric" pattern="[6-9][0-9]{9}" maxLength={10} placeholder="10-digit mobile number" value={phoneAuthDigits} onChange={(event) => setPhoneAuthDigits(event.target.value.replace(/\D/g, "").slice(0, 10))} autoComplete="tel-national" /></label>
            <button type="submit" className="button button-primary" disabled={phoneAuthBusy}>{phoneAuthBusy ? "Signing in…" : "Continue to Book SOS"}</button>
          </form>
          {phoneAuthError && <p className="field-error" role="alert">{phoneAuthError}</p>}
          <a className="verify-emergency-call" href="tel:108"><Phone size={15} /> Call 108 · Demo</a>
        </section>
      </div>}
      {cancelConfirmOpen && <div className="medroute-modal-backdrop" role="presentation">
        <section className="medroute-verify-modal cancel-confirm-modal" role="dialog" aria-modal="true" aria-labelledby="cancel-confirm-title">
          <button type="button" className="medroute-modal-close" aria-label="Keep request" onClick={() => setCancelConfirmOpen(false)}>×</button>
          <span className="eyebrow">DISPATCH #{dispatch?.requestId}</span>
          <h2 id="cancel-confirm-title">Cancel ambulance request?</h2>
          <p>The crew will be notified and the ambulance released.</p>
          <label>Reason<select value={cancelReason} onChange={(event) => setCancelReason(event.target.value)}>
            <option>No longer needed</option><option>Duplicate request</option><option>Wrong pickup location</option><option>Other</option>
          </select></label>
          <div className="medroute-modal-actions"><button type="button" className="button button-outline" disabled={cancellingSos} onClick={() => setCancelConfirmOpen(false)}>Keep request</button><button type="button" className="button button-danger" disabled={cancellingSos} onClick={() => void cancelDispatch()}>{cancellingSos ? "Cancelling…" : "Confirm cancellation"}</button></div>
        </section>
      </div>}
    </aside>
  );
}

function RotateCwIcon() {
  return <span aria-hidden="true" className="refresh-glyph">↻</span>;
}
