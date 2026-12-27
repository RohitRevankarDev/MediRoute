"use client";

import { AlertTriangle, Ambulance, BellRing, Building2, Check, Clock3, MapPin, Phone, RotateCcw } from "lucide-react";
import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { api } from "@/lib/api";
import RoleGuard from "@/components/RoleGuard";
import { APP_NAME } from "@/lib/brand";
import type { CityState, FleetUnit, TrackPayload } from "@/lib/types";

const ALL_HOSPITALS = "all";

function localTime(value: string | null): string {
  return value
    ? new Date(value).toLocaleTimeString("en-IN", { hour: "numeric", minute: "2-digit", hour12: true })
    : "—";
}

function elapsed(seconds: number): string {
  const mins = Math.floor(seconds / 60);
  return `${mins}:${String(seconds % 60).padStart(2, "0")}`;
}

function waitingSeconds(dispatch: TrackPayload, now: number): number {
  const time = dispatch.requestedAt ?? dispatch.createdAt;
  return time ? Math.max(0, Math.floor((now - new Date(time).getTime()) / 1000)) : 0;
}

function isPending(status: string): boolean {
  return status === "REQUESTED" || status === "ESCALATED";
}

function requiredAmbulanceClass(
  snapshot: CityState | null,
  dispatch: TrackPayload,
): FleetUnit["unitClass"] | null {
  const configuredClass = snapshot?.requests.find((request) => request.requestId === dispatch.requestId)
    ?.requiredAmbulanceType;
  if (configuredClass === "ALS_AMB" || configuredClass === "BLS_AMB") return configuredClass;
  if (configuredClass) return null;
  return dispatch.requestType === "EMERGENCY" ? "ALS_AMB" : "BLS_AMB";
}

function eligibleAmbulances(snapshot: CityState | null, dispatch: TrackPayload): FleetUnit[] {
  const requiredClass = requiredAmbulanceClass(snapshot, dispatch);
  if (!snapshot || requiredClass === null) return [];
  let units = snapshot.fleetUnits.filter((unit) =>
    unit.status === "IDLE" && unit.unitClass === requiredClass,
  );
  if (
    units.length === 0 &&
    requiredClass === "ALS_AMB" &&
    dispatch.priorityTier === "P1"
  ) {
    units = snapshot.fleetUnits.filter((unit) => unit.status === "IDLE" && unit.unitClass === "BLS_AMB");
  }
  const hospital = snapshot.facilities.find((facility) => facility.id === dispatch.hospitalId);
  const hospitalJunction = snapshot.junctions.find((junction) => junction.id === hospital?.junctionId);
  const distanceFromHospital = (unit: FleetUnit) => {
    const junction = snapshot.junctions.find((item) => item.id === unit.currentJunctionId);
    if (!junction || !hospitalJunction) return Number.POSITIVE_INFINITY;
    const toRadians = (degrees: number) => degrees * Math.PI / 180;
    const latDelta = toRadians(hospitalJunction.lat - junction.lat);
    const lngDelta = toRadians(hospitalJunction.lng - junction.lng);
    const a = Math.sin(latDelta / 2) ** 2 +
      Math.cos(toRadians(junction.lat)) * Math.cos(toRadians(hospitalJunction.lat)) *
      Math.sin(lngDelta / 2) ** 2;
    return 6371 * 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
  };
  return units.sort((left, right) => {
    const leftStationedHere = left.stationFacilityId === dispatch.hospitalId ||
      (!left.stationFacilityId && left.homeZone === hospital?.zone);
    const rightStationedHere = right.stationFacilityId === dispatch.hospitalId ||
      (!right.stationFacilityId && right.homeZone === hospital?.zone);
    if (leftStationedHere !== rightStationedHere) return leftStationedHere ? -1 : 1;
    return distanceFromHospital(left) - distanceFromHospital(right) || left.id - right.id;
  });
}

function ambulanceOptionLocation(snapshot: CityState | null, unit: FleetUnit, dispatch: TrackPayload): string {
  if (!snapshot) return "Location unavailable";
  if (dispatch.hospitalSource === "OVERPASS" || dispatch.hospitalSource === "CACHE") {
    return `Demo start at ${dispatch.hospitalName ?? "selected hospital"}`;
  }
  const target = snapshot.facilities.find((facility) => facility.id === dispatch.hospitalId);
  const targetJunction = snapshot.junctions.find((junction) => junction.id === target?.junctionId);
  const unitJunction = snapshot.junctions.find((junction) => junction.id === unit.currentJunctionId);
  const estimateKm = (junctionId: number) => {
    const junction = snapshot.junctions.find((item) => item.id === junctionId);
    if (!junction || !unitJunction) return Number.POSITIVE_INFINITY;
    return Math.hypot(
      (junction.lat - unitJunction.lat) * 111,
      (junction.lng - unitJunction.lng) * 111 * Math.cos(unitJunction.lat * Math.PI / 180),
    );
  };
  const station = snapshot.facilities.find((facility) => facility.id === unit.stationFacilityId) ??
    snapshot.facilities
      .filter((facility) => facility.facilityType === "HOSPITAL")
      .map((facility) => ({
        facility,
        distance: estimateKm(facility.junctionId),
      }))
      .sort((left, right) => left.distance - right.distance)[0]?.facility;
  const isStationedHere = unit.stationFacilityId === dispatch.hospitalId ||
    (!unit.stationFacilityId && unit.homeZone === target?.zone);
  if (isStationedHere && target) return `Stationed at ${target.name}`;
  const distance = targetJunction && unitJunction
    ? Math.hypot(
      (targetJunction.lat - unitJunction.lat) * 111,
      (targetJunction.lng - unitJunction.lng) * 111 * Math.cos(unitJunction.lat * Math.PI / 180),
    )
    : null;
  return `${station?.name ?? unit.homeZone}${distance === null ? "" : ` · ~${distance.toFixed(1)} km away`}`;
}

export default function HospitalDeskPage() {
  return <RoleGuard roles={HOSPITAL_ROLES} loginPath="/hospital/login"><HospitalDeskContent /></RoleGuard>;
}

const HOSPITAL_ROLES: import("@/lib/types").UserRole[] = ["HOSPITAL_DESK", "CONTROL_ROOM"];

function HospitalDeskContent() {
  const [snapshot, setSnapshot] = useState<CityState | null>(null);
  const [dispatches, setDispatches] = useState<TrackPayload[]>([]);
  const [selectedHospital, setSelectedHospital] = useState(ALL_HOSPITALS);
  const [selectedAmbulance, setSelectedAmbulance] = useState<Record<number, number>>({});
  const [simulationSpeed, setSimulationSpeed] = useState<Record<number, 1 | 2 | 5>>({});
  const [soundEnabled, setSoundEnabled] = useState(false);
  const [busyRequestId, setBusyRequestId] = useState<number | null>(null);
  const [resettingFleet, setResettingFleet] = useState(false);
  const [message, setMessage] = useState("");
  const [now, setNow] = useState(() => Date.now());
  const [refreshError, setRefreshError] = useState("");
  const audioContextRef = useRef<AudioContext | null>(null);
  const latestAlertIdRef = useRef<number | null>(null);

  const refreshState = useCallback(async () => {
    try {
      setSnapshot(await api.hospitalState());
    } catch (error) {
      setRefreshError(error instanceof Error ? error.message : "The dispatch service is unavailable.");
    }
  }, []);

  const refreshDispatches = useCallback(async () => {
    try {
      setDispatches(await api.hospitalRequests());
      setRefreshError("");
    } catch (error) {
      setRefreshError(error instanceof Error ? error.message : "Dispatch requests could not be refreshed.");
    }
  }, []);

  useEffect(() => {
    void refreshState();
    void refreshDispatches();
    const stateTimer = window.setInterval(() => void refreshState(), 5000);
    const dispatchTimer = window.setInterval(() => void refreshDispatches(), 1500);
    const clockTimer = window.setInterval(() => setNow(Date.now()), 1000);
    return () => {
      window.clearInterval(stateTimer);
      window.clearInterval(dispatchTimer);
      window.clearInterval(clockTimer);
      if (audioContextRef.current) void audioContextRef.current.close();
    };
  }, [refreshState, refreshDispatches]);

  const hospitals = snapshot?.facilities.filter((facility) => facility.facilityType === "HOSPITAL") ?? [];
  const visibleDispatches = useMemo(() => dispatches.filter((dispatch) =>
    selectedHospital === ALL_HOSPITALS || String(dispatch.hospitalId ?? "") === selectedHospital,
  ), [dispatches, selectedHospital]);
  const incoming = visibleDispatches.filter((dispatch) => isPending(dispatch.status));
  const active = visibleDispatches.filter((dispatch) =>
    ["ACCEPTED", "DISPATCHED", "ARRIVING", "ARRIVED", "EN_ROUTE_TO_HOSPITAL", "HOSPITAL_ARRIVED", "COMPLETED"].includes(dispatch.status),
  );
  useEffect(() => {
    const newest = incoming[0];
    if (!newest || newest.requestId === latestAlertIdRef.current) return;
    latestAlertIdRef.current = newest.requestId;
    if (!soundEnabled || !audioContextRef.current) return;
    const context = audioContextRef.current;
    const oscillator = context.createOscillator();
    const gain = context.createGain();
    oscillator.type = "sine";
    oscillator.frequency.value = 740;
    gain.gain.setValueAtTime(0.0001, context.currentTime);
    gain.gain.exponentialRampToValueAtTime(0.07, context.currentTime + 0.03);
    gain.gain.exponentialRampToValueAtTime(0.0001, context.currentTime + 0.28);
    oscillator.connect(gain);
    gain.connect(context.destination);
    oscillator.start();
    oscillator.stop(context.currentTime + 0.3);
  }, [incoming, soundEnabled]);

  const toggleSound = async () => {
    if (!soundEnabled) {
      const context = new window.AudioContext();
      await context.resume();
      audioContextRef.current = context;
      setSoundEnabled(true);
      setMessage("Incoming SOS sound enabled.");
      return;
    }
    setSoundEnabled(false);
  };

  const acceptRequest = async (dispatch: TrackPayload) => {
    if (busyRequestId !== null) return;
    const availableUnits = eligibleAmbulances(snapshot, dispatch);
    if (availableUnits.length === 0) {
      const requiredClass = requiredAmbulanceClass(snapshot, dispatch);
      setMessage(requiredClass
        ? `No ${requiredClass === "ALS_AMB" ? "ALS" : "BLS"} ambulance is currently available.`
        : "No eligible ambulance is currently available.");
      return;
    }
    const preferredId = selectedAmbulance[dispatch.requestId] ?? availableUnits[0]?.id;
    setBusyRequestId(dispatch.requestId);
    setMessage("");
    try {
      const unit = availableUnits.find((candidate) => candidate.id === preferredId);
      await api.acceptHospitalRequest(dispatch.requestId, unit ? {
        ambulanceId: unit.id,
        vehicleNumber: unit.callSign,
        ambulanceType: unit.unitClass === "ALS_AMB" ? "ALS" : "BLS",
        driverName: unit.driverName ?? `Demo Driver ${unit.callSign}`,
        driverPhone: unit.driverPhone ?? "DEMO ONLY",
        nurseName: unit.nurseName ?? `Demo Paramedic ${unit.callSign}`,
      } : {});
      setMessage(`Request #${dispatch.requestId} accepted. The assignment is saved to the dispatch record.`);
      await Promise.all([refreshDispatches(), refreshState()]);
    } catch (error) {
      setMessage(error instanceof Error ? error.message : "The ambulance could not be assigned.");
    } finally {
      setBusyRequestId(null);
    }
  };

  const declineRequest = async (dispatch: TrackPayload) => {
    if (busyRequestId !== null) return;
    setBusyRequestId(dispatch.requestId);
    setMessage("");
    try {
      const result = await api.declineHospitalRequest(dispatch.requestId);
      setMessage(result.workflowStatus === "ESCALATED"
        ? `Request #${dispatch.requestId} escalated to ${result.dispatch.hospitalName ?? "the next response desk"}.`
        : `Request #${dispatch.requestId} escalated to Control Room.`);
      await refreshDispatches();
    } catch (error) {
      setMessage(error instanceof Error ? error.message : "The request could not be escalated.");
    } finally {
      setBusyRequestId(null);
    }
  };

  const completeRequest = async (dispatch: TrackPayload) => {
    if (!["DISPATCHED", "ARRIVING", "ARRIVED", "EN_ROUTE_TO_HOSPITAL", "HOSPITAL_ARRIVED"].includes(dispatch.status) || busyRequestId !== null) return;
    setBusyRequestId(dispatch.requestId);
    setMessage("");
    try {
      const nextStatus = ["DISPATCHED", "ARRIVING"].includes(dispatch.status) ? "ARRIVED"
        : dispatch.status === "ARRIVED" ? "EN_ROUTE_TO_HOSPITAL"
        : dispatch.status === "EN_ROUTE_TO_HOSPITAL" ? "HOSPITAL_ARRIVED" : "COMPLETED";
      await api.advanceHospitalRequest(dispatch.requestId, nextStatus);
      setMessage(dispatch.status === "HOSPITAL_ARRIVED"
        ? `Handover completed for request #${dispatch.requestId}.`
        : ["DISPATCHED", "ARRIVING"].includes(dispatch.status)
          ? `Pickup marked for request #${dispatch.requestId}.`
        : dispatch.status === "EN_ROUTE_TO_HOSPITAL"
          ? `ER arrival marked for request #${dispatch.requestId}. Confirm handover when ready.`
          : `Crew departed for request #${dispatch.requestId}.`);
      await Promise.all([refreshDispatches(), refreshState()]);
    } catch (error) {
      setMessage(error instanceof Error ? error.message : "The dispatch status could not be updated.");
    } finally {
      setBusyRequestId(null);
    }
  };

  const updateSimulationSpeed = async (dispatch: TrackPayload, multiplier: 1 | 2 | 5) => {
    if (busyRequestId !== null) return;
    setBusyRequestId(dispatch.requestId);
    setMessage("");
    try {
      await api.updateSimulationSpeed(dispatch.requestId, multiplier);
      setSimulationSpeed((current) => ({ ...current, [dispatch.requestId]: multiplier }));
      setMessage(`Demo GPS playback set to ${multiplier}× for request #${dispatch.requestId}.`);
      await refreshDispatches();
    } catch (error) {
      setMessage(error instanceof Error ? error.message : "Playback speed could not be updated.");
    } finally {
      setBusyRequestId(null);
    }
  };

  const resetDemoFleet = async () => {
    if (resettingFleet) return;
    setResettingFleet(true);
    setMessage("");
    try {
      const result = await api.resetDemoFleet();
      setMessage(`Released ${result.releasedStaleUnits} stale unit(s). Active rides were left untouched.`);
      await refreshState();
    } catch (error) {
      setMessage(error instanceof Error ? error.message : "The demo fleet could not be reset.");
    } finally {
      setResettingFleet(false);
    }
  };

  const requestCard = (dispatch: TrackPayload, isIncoming: boolean) => {
    const status = dispatch.status;
    const etaSeconds = dispatch.status === "HOSPITAL_ARRIVED" ? null : dispatch.remainingEtaSeconds ?? dispatch.initialEtaSeconds;
    const availableUnits = isIncoming ? eligibleAmbulances(snapshot, dispatch) : [];
    const requiredClass = requiredAmbulanceClass(snapshot, dispatch);
    const hasBlsFallback = requiredClass === "ALS_AMB" &&
      dispatch.priorityTier === "P1" &&
      availableUnits.length > 0 &&
      availableUnits.every((candidate) => candidate.unitClass === "BLS_AMB");
    const selectedId = selectedAmbulance[dispatch.requestId];
    const selectedUnitId = availableUnits.some((candidate) => candidate.id === selectedId)
      ? selectedId
      : availableUnits[0]?.id ?? "";
    const unit = snapshot?.fleetUnits.find((candidate) => candidate.id === dispatch.ambulanceId);
    const isCompleted = status === "COMPLETED";
    const paymentIsComplete = dispatch.paymentStatus !== null && dispatch.paymentStatus !== "PENDING";
    const selectedSpeed = simulationSpeed[dispatch.requestId] ?? dispatch.simSpeedMultiplier ?? 1;
    return (
      <article className={`hospital-sos-card hospital-dispatch-card ${isIncoming ? "is-incoming" : "is-active"}`} key={dispatch.requestId}>
        <div className="hospital-sos-card-heading">
          <span className="sos-priority-badge">{dispatch.priorityTier} · {isIncoming ? "INCOMING SOS" : status}</span>
          <span className="hospital-wait-clock"><Clock3 size={13} /> {elapsed(waitingSeconds(dispatch, now))}</span>
        </div>
        <h2>{dispatch.hospitalName ?? "Unassigned hospital request"}</h2>
        <div className="hospital-sos-facts">
          {dispatch.patientLat !== null && dispatch.patientLng !== null &&
            <span><MapPin size={15} /> Patient {dispatch.patientLat.toFixed(5)}, {dispatch.patientLng.toFixed(5)}</span>}
          {isIncoming && dispatch.hospitalDistanceKm !== null && <span>{dispatch.hospitalDistanceKm.toFixed(1)} km road distance</span>}
          {!isIncoming && !isCompleted && dispatch.remainingDistanceKm !== null && <span>{dispatch.remainingDistanceKm.toFixed(1)} km remaining</span>}
          {etaSeconds !== null && <span><Ambulance size={15} /> {Math.ceil(etaSeconds / 60)} min ETA</span>}
          {dispatch.hospitalPhone && <button type="button" className="hospital-call-demo"
            onClick={() => setMessage("Demo only — no call was placed to the hospital.")}>
            <Phone size={14} /> Hospital desk · demo contact
          </button>}
          {dispatch.patientDisplayName && <span>Patient · {dispatch.patientDisplayName}</span>}
          {dispatch.patientContactPhone && <span>Patient contact · {dispatch.patientContactPhone} (demo display only)</span>}
          {dispatch.patientBloodGroup && <span>Blood group · {dispatch.patientBloodGroup}</span>}
          {dispatch.patientGateNote && <span>Gate note · {dispatch.patientGateNote}</span>}
          {dispatch.hospitalLat !== null && dispatch.hospitalLng !== null &&
            <span><MapPin size={14} /> Hospital {dispatch.hospitalLat.toFixed(5)}, {dispatch.hospitalLng.toFixed(5)}</span>}
          <span>Sent {localTime(dispatch.requestedAt ?? dispatch.createdAt)}</span>
        </div>
        {isIncoming ? (
          <>
            <label className="hospital-assignment-select">
              <span>Available ambulance</span>
              <select
                value={selectedUnitId}
                onChange={(event) => setSelectedAmbulance((current) => ({
                  ...current,
                  [dispatch.requestId]: Number(event.target.value),
                }))}
                disabled={availableUnits.length === 0}
              >
                {availableUnits.map((candidate) => (
                  <option value={candidate.id} key={candidate.id}>
                    {candidate.callSign} · {candidate.unitClass === "ALS_AMB" ? "ALS" : "BLS fallback"} · {ambulanceOptionLocation(snapshot, candidate, dispatch)}
                  </option>
                ))}
                {availableUnits.length === 0 && (
                  <option value="">
                    {requiredClass
                      ? `No ${requiredClass === "ALS_AMB" ? "ALS" : "BLS"} ambulance currently available`
                      : "No eligible ambulance currently available"}
                  </option>
                )}
              </select>
            </label>
            {hasBlsFallback && (
              <p className="hospital-fallback-note" role="status">
                No idle ALS units are available anywhere; a BLS fallback is shown for this P1 request.
              </p>
            )}
            <div className="hospital-sos-actions">
              <button type="button" className="button button-primary" disabled={busyRequestId !== null || availableUnits.length === 0} onClick={() => void acceptRequest(dispatch)}>
                <Ambulance size={16} /> {busyRequestId === dispatch.requestId ? "Assigning…" : "Accept"}
              </button>
              <button type="button" className="button button-outline button-small" disabled={busyRequestId !== null} onClick={() => void declineRequest(dispatch)}>
                <AlertTriangle size={15} /> Decline / Escalate
              </button>
            </div>
          </>
        ) : (
          <>
            <div className="hospital-active-summary">
              <span><Check size={14} /> Accepted at {localTime(dispatch.acceptedAt)}</span>
              <span><Ambulance size={14} /> {dispatch.vehicleNumber ?? unit?.callSign ?? "Unit"} · {dispatch.driverName ?? "Response crew"}</span>
              {dispatch.nurseName && <span>Paramedic · {dispatch.nurseName}</span>}
              {dispatch.driverPhone === "DEMO ONLY" && <span>Demo contact · not callable</span>}
              {status === "ARRIVED" && <strong>Arrived at pickup · Confirm boarding to begin hospital trip</strong>}
              {status === "EN_ROUTE_TO_HOSPITAL" && <strong>Patient onboard · Heading to hospital</strong>}
              {status === "HOSPITAL_ARRIVED" && <strong>At hospital ER gate · Mark handover complete</strong>}
              {!isCompleted && status !== "ARRIVED" && status !== "HOSPITAL_ARRIVED" && <strong>En route · Auto-GPS tracking active</strong>}
              {!isCompleted && status !== "ARRIVED" && status !== "HOSPITAL_ARRIVED" && etaSeconds !== null &&
                <strong className="tabular-nums">Arriving in {elapsed(etaSeconds)}</strong>}
              {!isCompleted && status !== "ARRIVED" && status !== "HOSPITAL_ARRIVED" && (
                <label className="hospital-speed-control">
                  <span>Demo GPS playback</span>
                  <select
                    value={selectedSpeed}
                    disabled={busyRequestId !== null}
                    onChange={(event) => {
                      const value = Number(event.target.value);
                      if (value === 1 || value === 2 || value === 5) {
                        void updateSimulationSpeed(dispatch, value);
                      }
                    }}
                  >
                    <option value={1}>1× · real time</option>
                    <option value={2}>2× · demo</option>
                    <option value={5}>5× · fast demo</option>
                  </select>
                </label>
              )}
              {isCompleted && (
                dispatch.paymentStatus === null
                  ? <strong>Legacy dispatch · no payment record</strong>
                  : <strong className={paymentIsComplete ? "hospital-payment-complete" : "hospital-payment-pending"}>
                    {paymentIsComplete ? "Payment Completed" : "Demo payment pending"}
                    {paymentIsComplete && ` · ${dispatch.paymentStatus?.replace(/_/g, " ")}`}
                  </strong>
              )}
            </div>
            {["DISPATCHED", "ARRIVING", "ARRIVED", "EN_ROUTE_TO_HOSPITAL", "HOSPITAL_ARRIVED"].includes(status) && (
              <div className="hospital-sos-actions">
                <button type="button" className="button button-primary" disabled={busyRequestId !== null} onClick={() => void completeRequest(dispatch)}>
                  <Check size={15} /> {busyRequestId === dispatch.requestId ? "Updating…" : status === "HOSPITAL_ARRIVED" ? "Confirm Handover · Complete Trip" : status === "EN_ROUTE_TO_HOSPITAL" ? "Mark Arrived at ER" : status === "ARRIVED" ? "Depart Now · Start Hospital Trip" : "Mark Arrived at Pickup"}
                </button>
              </div>
            )}
          </>
        )}
      </article>
    );
  };

  return (
    <main className="hospital-desk-page">
      <header className="hospital-desk-header">
        <a className="hospital-desk-brand" href="/">
          <span className="brand-mark"><Ambulance size={18} /></span>
          <strong>{APP_NAME} · Hospital Desk</strong>
        </a>
        <label className="hospital-selector">
          <Building2 size={16} />
          <select value={selectedHospital} onChange={(event) => setSelectedHospital(event.target.value)}>
            <option value={ALL_HOSPITALS}>All Hospitals</option>
            {hospitals.map((hospital) => <option key={hospital.id} value={hospital.id}>{hospital.name}</option>)}
          </select>
        </label>
        <button type="button" className={`button ${soundEnabled ? "button-primary" : "button-outline"}`} onClick={() => void toggleSound()}>
          <BellRing size={15} /> {soundEnabled ? "Alarm Sound On" : "Enable Alarm Sound"}
        </button>
        <button type="button" className="button button-outline" disabled={resettingFleet} onClick={() => void resetDemoFleet()}>
          <RotateCcw size={15} /> {resettingFleet ? "Resetting…" : "Reset Demo Fleet"}
        </button>
      </header>

      <section className="hospital-desk-content">
        <div className="hospital-desk-heading">
          <span className="eyebrow">ER INTAKE · BACKEND-SYNCED</span>
          <h1>Emergency response desk</h1>
          <p>Accept, assign and advance persisted emergency dispatches. Patient Mode refreshes from the same source of truth.</p>
        </div>
        {message && <p className="hospital-desk-message" role="status">{message}</p>}
        {refreshError && <p className="hospital-desk-message is-error" role="alert">{refreshError}</p>}

        <div className="hospital-dispatch-section">
          <div className="hospital-section-heading"><h2>Incoming SOS</h2><span>{incoming.length} waiting</span></div>
          {incoming.length === 0 ? (
            <div className="hospital-empty-state">
              <Building2 size={28} />
              <strong>No incoming SOS</strong>
              <span>New patient requests appear here automatically and remain after refresh.</span>
            </div>
          ) : incoming.map((dispatch) => requestCard(dispatch, true))}
        </div>

        <div className="hospital-dispatch-section">
          <div className="hospital-section-heading"><h2>Active dispatches</h2><span>{active.filter((dispatch) => dispatch.status !== "COMPLETED").length} in progress</span></div>
          {active.length === 0
            ? <p className="hospital-dispatch-empty">Accepted ambulances and lifecycle controls will appear here.</p>
            : active.map((dispatch) => requestCard(dispatch, false))}
        </div>
      </section>
    </main>
  );
}
