"use client";

import { ArrowLeft, Ambulance, Clock3, MapPin, Phone, Radio, ShieldCheck } from "lucide-react";
import { useCallback, useEffect, useState } from "react";
import { useParams } from "next/navigation";
import MapClientWrapper from "@/components/MapClientWrapper";
import { api, getLiveWebSocketUrl } from "@/lib/api";
import { APP_NAME } from "@/lib/brand";
import { calmGuidanceForEta } from "@/lib/calmGuidance";
import { driverProfileForUnit } from "@/lib/driverProfiles";
import type { CityState, RerouteAlert, TrackPayload, WebSocketEnvelope } from "@/lib/types";

const TRACK_STEPS = ["QUEUED", "EN_ROUTE_PICKUP", "EN_ROUTE_DEST", "COMPLETED"] as const;
function humanStatus(status: string): string {
  return status.replaceAll("_", " ").toLowerCase().replace(/^\w/, (letter) => letter.toUpperCase());
}

export default function TrackRequestPage() {
  const params = useParams<{ id: string }>();
  const requestId = Number(params.id);
  const [track, setTrack] = useState<TrackPayload | null>(null);
  const [snapshot, setSnapshot] = useState<CityState | null>(null);
  const [connection, setConnection] = useState<"connecting" | "live" | "polling">("connecting");
  const [error, setError] = useState("");
  const [rerouteAlert, setRerouteAlert] = useState<RerouteAlert | null>(null);
  const [progressFromMap, setProgressFromMap] = useState<number | null>(null);
  const [now, setNow] = useState(Date.now());
  const [demoContactMessage, setDemoContactMessage] = useState("");

  useEffect(() => {
    const timer = window.setInterval(() => setNow(Date.now()), 1000);
    return () => window.clearInterval(timer);
  }, []);

  const refreshTrack = useCallback(async () => {
    if (!Number.isSafeInteger(requestId) || requestId <= 0) {
      setError("This tracking link is not valid.");
      return;
    }
    try {
      setTrack(await api.track(requestId));
      setError("");
    } catch (cause) {
      setError(cause instanceof Error ? cause.message : "Tracking information is unavailable.");
    }
  }, [requestId]);

  const refreshState = useCallback(async () => {
    try {
      setSnapshot(await api.publicCity());
    } catch {
      setConnection("polling");
    }
  }, []);

  useEffect(() => {
    void refreshTrack();
    void refreshState();
    const poll = window.setInterval(() => {
      void refreshTrack();
      void refreshState();
    }, 4000);
    return () => window.clearInterval(poll);
  }, [refreshTrack, refreshState]);

  useEffect(() => {
    let active = true;
    let socket: WebSocket | null = null;
    let retryTimer: number | undefined;
    let delay = 1000;
    const connect = () => {
      if (!active) return;
      try {
        socket = new WebSocket(getLiveWebSocketUrl());
      } catch {
        setConnection("polling");
        retryTimer = window.setTimeout(connect, delay);
        delay = Math.min(delay * 2, 12000);
        return;
      }
      socket.onopen = () => {
        delay = 1000;
        setConnection("live");
      };
      socket.onmessage = (event) => {
        try {
          const message = JSON.parse(String(event.data)) as WebSocketEnvelope<unknown>;
          const data = message.data as { requestId?: number; requests?: CityState["requests"]; activeAssignments?: CityState["activeAssignments"] };
          if (message.type === "state_snapshot") {
            const state = message.data as CityState;
            setSnapshot(state);
            if (state.requests.some((request) => request.requestId === requestId) || state.activeAssignments.some((item) => item.requestId === requestId)) {
              void refreshTrack();
            }
          } else if (message.type === "reroute_alert" && data.requestId === requestId) {
            setRerouteAlert(message.data as RerouteAlert);
            void refreshTrack();
          } else if (message.type === "sim_event" && data.requestId === requestId) {
            void refreshTrack();
          }
        } catch {
          setConnection("polling");
        }
      };
      socket.onerror = () => socket?.close();
      socket.onclose = () => {
        if (!active) return;
        setConnection("polling");
        retryTimer = window.setTimeout(connect, delay);
        delay = Math.min(delay * 2, 12000);
      };
    };
    connect();
    return () => {
      active = false;
      if (retryTimer !== undefined) window.clearTimeout(retryTimer);
      socket?.close();
    };
  }, [requestId, refreshTrack]);

  const targetFacility = track?.targetFacilityId === null || track?.targetFacilityId === undefined
    ? undefined
    : snapshot?.facilities.find((facility) => facility.id === track.targetFacilityId);
  const currentStep = TRACK_STEPS.indexOf(track?.status as typeof TRACK_STEPS[number]);
  const origin = snapshot?.junctions.find((junction) => junction.id === track?.originJunctionId);
  const trackingRoute = track?.status === "EN_ROUTE_DEST"
    ? track.leg2
    : track?.leg1 ?? null;
  const progressPercent = track?.status === "COMPLETED"
    ? 100
    : track?.status === "EN_ROUTE_DEST"
      ? 72
      : track?.status === "EN_ROUTE_PICKUP"
        ? 38
        : 8;
  const displayedProgress = progressFromMap ?? progressPercent;
  const assignedUnit = track?.unitId === null || track?.unitId === undefined
    ? undefined
    : snapshot?.fleetUnits.find((unit) => unit.id === track.unitId);
  const driver = track?.callSign
    ? driverProfileForUnit({ callSign: track.callSign, unitClass: assignedUnit?.unitClass, id: track.unitId ?? undefined })
    : null;
  const routeProgress = progressFromMap === null
    ? 0
    : track?.status === "EN_ROUTE_PICKUP"
    ? Math.max(0, Math.min(1, (displayedProgress - 15) / 35))
    : track?.status === "EN_ROUTE_DEST"
      ? Math.max(0, Math.min(1, (displayedProgress - 55) / 40))
      : null;
  const remainingEta = track?.status === "COMPLETED"
    ? 0
    : trackingRoute && routeProgress !== null
      ? trackingRoute.etaMins * (1 - routeProgress)
      : track?.plannedEtaMins ?? null;
  const guidance = driver
    ? calmGuidanceForEta(remainingEta, driver.name, Math.floor(now / 15_000))
    : null;

  const showDemoContact = (label: string) => {
    setDemoContactMessage(`${label} is simulated. No external call was placed.`);
    window.setTimeout(() => setDemoContactMessage(""), 4000);
  };

  useEffect(() => {
    setProgressFromMap(null);
  }, [track?.requestId, track?.status]);

  return (
    <main className="track-page">
      <header className="track-topbar">
        <a href="/" className="track-back"><ArrowLeft size={16} /> Dispatch workspace</a>
        <a href="/" className="track-brand"><span className="brand-mark"><Ambulance size={19} /></span><strong>{APP_NAME}</strong></a>
        <button type="button" className="emergency-108-button" onClick={() => showDemoContact("Call 108")}><Phone size={13} /> Call 108 · Demo</button>
        <span className={`track-live ${connection === "live" ? "track-live-on" : ""}`}><i />{connection === "live" ? "LIVE UPDATES" : "AUTO-REFRESHING"}</span>
      </header>

      <div className="track-layout">
        <section className="track-info">
          <span className="eyebrow"><ShieldCheck size={13} /> SECURE REQUEST TRACKING</span>
          <h1>Emergency response</h1>
          <p className="track-request-id">Request #{Number.isSafeInteger(requestId) ? requestId : params.id}</p>
          {error && <div className="track-error" role="alert">{error}</div>}
          {track && (
            <>
              <div className="track-status-card">
                <div className="track-status-heading"><span className="track-current-status">{humanStatus(track.status)}</span><span className="track-priority">{track.priorityTier}</span></div>
                <div className="track-progress" role="progressbar" aria-label="Dispatch progress" aria-valuemin={0} aria-valuemax={100} aria-valuenow={displayedProgress}>
                  <span style={{ width: `${displayedProgress}%` }} />
                </div>
                <div className="status-stepper">
                  {TRACK_STEPS.map((step, index) => {
                    const complete = currentStep >= index;
                    return <div className={`status-step ${complete ? "status-step-done" : ""} ${currentStep === index ? "status-step-current" : ""}`} key={step}>
                      <span className="status-step-circle">{complete ? "✓" : index + 1}</span><small>{humanStatus(step)}</small>
                    </div>;
                  })}
                </div>
              </div>
              <div className="track-detail-grid">
                <div className="track-detail-card"><Ambulance size={18} /><span>Assigned unit</span><strong>{track.callSign ?? "Awaiting assignment"}</strong></div>
                <div className="track-detail-card"><MapPin size={18} /><span>Destination</span><strong>{targetFacility?.name ?? (track.targetFacilityId ? `Facility #${track.targetFacilityId}` : "Being coordinated")}</strong></div>
                <div className="track-detail-card"><Clock3 size={18} /><span>Estimated travel</span><strong>{track.status === "COMPLETED" ? "Arrived" : track.plannedEtaMins === null ? "Calculating" : `${track.plannedEtaMins.toFixed(1)} min`}</strong></div>
                <div className="track-detail-card"><MapPin size={18} /><span>Pickup point</span><strong>{origin?.name ?? `Junction #${track.originJunctionId}`}</strong></div>
              </div>
              {driver && guidance && (
                <section className="driver-details-card">
                  <div className="driver-card-heading"><span className="eyebrow">DRIVER DETAILS</span><span className="demo-profile-pill">Demo profile</span></div>
                  <strong className="driver-profile-name">{driver.name}</strong>
                  <div className="driver-profile-facts">
                    <span><small>Vehicle</small>{driver.vehicleNumber}</span>
                    <span><small>Unit</small>{driver.unitType}</span>
                    <span><small>Badge</small>{driver.badge}</span>
                    <span><small>Status</small>{humanStatus(assignedUnit?.status ?? track.status)}</span>
                    <span><small>Destination</small>{targetFacility?.name ?? "Being coordinated"}</span>
                    <span><small>ETA</small>{remainingEta !== null && remainingEta < 1 ? "Arriving now" : remainingEta !== null ? `Arriving in ${remainingEta.toFixed(1)} min` : "Calculating"}</span>
                    <span><small>Languages · experience</small>{driver.languages} · {driver.experienceYears} yrs</span>
                  </div>
                  <div className="driver-contact-row">
                    <button type="button" className="driver-call-button" onClick={() => showDemoContact("Driver contact")}>Call driver · Demo</button>
                    <button type="button" className="emergency-108-button" onClick={() => showDemoContact("Call 108")}><Phone size={13} /> Call 108 · Demo</button>
                  </div>
                  {demoContactMessage && <small className="tracking-copy-message" role="status">{demoContactMessage}</small>}
                  <div className="calm-guidance-card" role="status">
                    <p>{guidance.reassurance}</p>
                    <p>{guidance.preparation}</p>
                  </div>
                </section>
              )}
              {rerouteAlert && (
                <div className="track-turn-alert" role="status">
                  <Radio size={17} /><div><strong>Route update</strong><p>{rerouteAlert.spokenMessage}</p></div>
                </div>
              )}
              {trackingRoute?.turns.length ? (
                <div className="track-turn-list">
                  <h2>Next route instructions</h2>
                  {trackingRoute.turns.slice(0, 4).map((turn, index) => (
                    <div className="track-turn-row" key={`${turn.junctionId}-${index}`}><span>{index + 1}</span><p>{turn.instructionText}</p><small>{Math.round(turn.distanceMeters)} m</small></div>
                  ))}
                </div>
              ) : null}
            </>
          )}
        </section>
        <section className="track-map">
          <MapClientWrapper
            mode="patient"
            snapshot={snapshot}
            routePreview={trackingRoute}
            routePreviewName={track?.callSign ? `${track.callSign} · Request #${track.requestId}` : "Live request"}
            routePreviewLeg2={null}
            selectedRequestId={track?.requestId ?? null}
            onTrackingProgressChange={setProgressFromMap}
            patientLocation={origin ? { lat: origin.lat, lng: origin.lng } : null}
            rerouteAlert={rerouteAlert}
            onMapLocationChange={() => undefined}
            onRoadUpdate={() => undefined}
            onCapacityUpdate={() => undefined}
            onUnitStatusUpdate={() => undefined}
            onAssignmentSelect={() => undefined}
          />
        </section>
      </div>
    </main>
  );
}
