"use client";

import {
  Activity,
  AlertOctagon,
  ArrowDownRight,
  ArrowUpRight,
  ChevronLeft,
  ChevronRight,
  Clock3,
  Play,
  ShieldAlert,
  Siren,
  Volume2,
  VolumeX,
} from "lucide-react";
import {
  Bar,
  BarChart,
  CartesianGrid,
  ResponsiveContainer,
  Tooltip,
  XAxis,
  YAxis,
} from "recharts";
import { useEffect, useMemo, useState, type FormEvent } from "react";
import { api } from "@/lib/api";
import type {
  ActiveAssignment,
  BenchmarkReport,
  CityState,
  CreateRequestInput,
  DispatchOutcome,
  EngineMode,
  PriorityTier,
  RequestType,
  ResourceHold,
  RerouteAlert,
} from "@/lib/types";

type PanelTab = "dispatch" | "queue" | "scorecard" | "replay" | "arena";

interface ControlRoomPanelProps {
  snapshot: CityState | null;
  selectedAssignment: ActiveAssignment | null;
  alert: RerouteAlert | null;
  onAssignmentSelect: (assignment: ActiveAssignment) => void;
  onControl: (body: { action: string; speed?: number; rushHour?: boolean; engineMode?: EngineMode }) => Promise<void>;
  onCreateRequest: (body: CreateRequestInput) => Promise<DispatchOutcome>;
  onDismissAlert: () => void;
}

const TABS: { id: PanelTab; label: string }[] = [
  { id: "dispatch", label: "Dispatch" },
  { id: "queue", label: "Queue & Feed" },
  { id: "scorecard", label: "Scorecard" },
  { id: "replay", label: "Replay" },
  { id: "arena", label: "Arena" },
];

const METRICS: { key: keyof BenchmarkReport["results"][number]; label: string; suffix?: string }[] = [
  { key: "avgEtaMins", label: "Average ETA", suffix: " min" },
  { key: "p95EtaMins", label: "95th percentile ETA", suffix: " min" },
  { key: "hospitalRedirects", label: "Hospital redirects" },
  { key: "p4OnTimePct", label: "P4 on time", suffix: "%" },
  { key: "doubleBookings", label: "Double bookings" },
  { key: "avgNodesExplored", label: "Average nodes explored" },
  { key: "avgComputeMs", label: "Average compute time", suffix: " ms" },
];

function formatClock(simClockMin: number): string {
  const total = Math.max(0, Math.floor(simClockMin));
  return `${String(Math.floor(total / 60) % 24).padStart(2, "0")}:${String(total % 60).padStart(2, "0")}`;
}

function holdSeconds(hold: ResourceHold, now: number): number {
  return Math.max(0, Math.ceil((new Date(hold.expiresAt).getTime() - now) / 1000));
}

function eventTone(eventType: string): string {
  if (["PREEMPTED", "REROUTED", "REDIRECTED", "OFFLINE_REASSIGNED"].includes(eventType)) return "feed-event-warn";
  if (["HELD", "BLOOD_LINKED", "ARRIVED", "COMPLETED"].includes(eventType)) return "feed-event-good";
  return "feed-event-neutral";
}

export default function ControlRoomPanel({
  snapshot,
  selectedAssignment,
  alert,
  onAssignmentSelect,
  onControl,
  onCreateRequest,
  onDismissAlert,
}: ControlRoomPanelProps) {
  const [activeTab, setActiveTab] = useState<PanelTab>("dispatch");
  const [priorityTier, setPriorityTier] = useState<PriorityTier>("P1");
  const [requestType, setRequestType] = useState<RequestType>("EMERGENCY");
  const [originJunctionId, setOriginJunctionId] = useState<number | "">("");
  const [destinationFacilityId, setDestinationFacilityId] = useState<number | "">("");
  const [bedType, setBedType] = useState("");
  const [itemCode, setItemCode] = useState("");
  const [ambulanceType, setAmbulanceType] = useState("");
  const [coldChainRequired, setColdChainRequired] = useState(false);
  const [submitting, setSubmitting] = useState(false);
  const [outcome, setOutcome] = useState<DispatchOutcome | null>(null);
  const [formError, setFormError] = useState("");
  const [now, setNow] = useState(Date.now());
  const [replayEvents, setReplayEvents] = useState<CityState["simulationEvents"]>([]);
  const [replayIndex, setReplayIndex] = useState(0);
  const [replayLoading, setReplayLoading] = useState(false);
  const [replayError, setReplayError] = useState("");
  const [benchmark, setBenchmark] = useState<BenchmarkReport | null>(null);
  const [benchmarkRunning, setBenchmarkRunning] = useState(false);
  const [benchmarkError, setBenchmarkError] = useState("");
  const [muted, setMuted] = useState(false);
  const [controlError, setControlError] = useState("");

  useEffect(() => {
    const timer = window.setInterval(() => setNow(Date.now()), 1000);
    return () => window.clearInterval(timer);
  }, []);

  useEffect(() => {
    if (!alert || muted || typeof window === "undefined" || !("speechSynthesis" in window)) return;
    try {
      window.speechSynthesis.cancel();
      window.speechSynthesis.speak(new SpeechSynthesisUtterance(alert.spokenMessage));
    } catch {
      setMuted(true);
    }
    return () => window.speechSynthesis.cancel();
  }, [alert, muted]);

  useEffect(() => {
    if (snapshot?.junctions.length && originJunctionId === "") {
      setOriginJunctionId(snapshot.junctions[0].id);
    }
  }, [snapshot, originJunctionId]);

  const queue = useMemo(
    () => [...(snapshot?.requests ?? [])].sort((a, b) => b.priorityScore - a.priorityScore),
    [snapshot?.requests],
  );
  const originOptions = useMemo(() => {
    if (!snapshot) return [];
    if (requestType !== "BLOOD_STAT") return snapshot.junctions;
    const requestedBloodCode = itemCode.startsWith("BLOOD_") ? itemCode.slice("BLOOD_".length) : null;
    const sourceJunctionIds = new Set(
      snapshot.facilities
        .filter((facility) => facility.inventory.some((item) =>
          item.itemCategory === "BLOOD" &&
          item.qtyAvailable > 0 &&
          (!requestedBloodCode || item.itemCode === requestedBloodCode),
        ))
        .map((facility) => facility.junctionId),
    );
    return snapshot.junctions.filter((junction) => sourceJunctionIds.has(junction.id));
  }, [snapshot, requestType, itemCode]);

  useEffect(() => {
    if (originOptions.length > 0 && !originOptions.some((junction) => junction.id === originJunctionId)) {
      setOriginJunctionId(originOptions[0].id);
    }
  }, [originOptions, originJunctionId]);

  const selectedEvent = replayEvents[replayIndex];
  const selectedFacility = selectedAssignment?.targetFacilityId === null || selectedAssignment?.targetFacilityId === undefined
    ? undefined
    : snapshot?.facilities.find((facility) => facility.id === selectedAssignment.targetFacilityId);

  const submitCall = async (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    if (originJunctionId === "") {
      setFormError("Select an origin junction.");
      return;
    }
    if ((requestType === "BLOOD_STAT" || requestType === "MED_ROUTINE") && destinationFacilityId === "") {
      setFormError("Select a destination facility for this supply request.");
      return;
    }
    setSubmitting(true);
    setFormError("");
    setOutcome(null);
    try {
      const request: CreateRequestInput = {
        requestType,
        priorityTier,
        originJunctionId,
        ...(destinationFacilityId !== "" ? { destFacilityId: destinationFacilityId } : {}),
        ...(bedType ? { reqBedType: bedType as "ICU_BED" | "GENERAL_BED" } : {}),
        ...(itemCode ? { reqItemCode: itemCode } : {}),
        ...(ambulanceType ? { reqAmbType: ambulanceType as "ALS_AMB" | "BLS_AMB" } : {}),
        ...(requestType === "MED_ROUTINE" || requestType === "BLOOD_STAT" ? { coldChainRequired } : {}),
        engineMode: snapshot?.activeEngineMode ?? "DIJKSTRA",
      };
      setOutcome(await onCreateRequest(request));
    } catch (error) {
      setFormError(error instanceof Error ? error.message : "The dispatch request could not be created.");
    } finally {
      setSubmitting(false);
    }
  };

  const runControl = async (body: { action: string; speed?: number; rushHour?: boolean; engineMode?: EngineMode }) => {
    setControlError("");
    try {
      await onControl(body);
    } catch (error) {
      setControlError(error instanceof Error ? error.message : "Simulation control failed.");
    }
  };

  const loadReplay = async () => {
    if (!snapshot?.simRunId) return;
    setReplayLoading(true);
    setReplayError("");
    try {
      const events = await api.replay(snapshot.simRunId);
      setReplayEvents(events);
      setReplayIndex(Math.max(0, events.length - 1));
    } catch (error) {
      setReplayError(error instanceof Error ? error.message : "Could not load simulation events.");
    } finally {
      setReplayLoading(false);
    }
  };

  const runBenchmark = async () => {
    setBenchmarkRunning(true);
    setBenchmarkError("");
    try {
      setBenchmark(await api.benchmark());
    } catch (error) {
      setBenchmarkError(error instanceof Error ? error.message : "Benchmark did not complete.");
    } finally {
      setBenchmarkRunning(false);
    }
  };

  return (
    <aside className="control-panel panel-scroll">
      {alert && (
        <section className="cabin-alert" role="alert">
          <div className="cabin-alert-icon"><ShieldAlert size={20} /></div>
          <div className="cabin-alert-body">
            <div className="cabin-alert-title"><strong>Cabin caution · Route changed</strong><span>LIVE</span></div>
            <p>{alert.blockedRoadName} blocked · {alert.nextTurn?.maneuver ?? "Rerouting"} at {alert.nextTurn?.junctionName ?? "next junction"} · {Math.round(alert.nextTurn?.distanceMeters ?? 0)} m</p>
            <div className="cabin-alert-eta">{alert.oldEtaMins.toFixed(1)} min <ArrowDownRight size={14} /> {alert.newEtaMins.toFixed(1)} min</div>
          </div>
          <div className="cabin-alert-actions">
            <button type="button" className="icon-button alert-volume" aria-label={muted ? "Unmute voice caution" : "Mute voice caution"} onClick={() => setMuted((value) => !value)}>
              {muted ? <VolumeX size={16} /> : <Volume2 size={16} />}
            </button>
            <button type="button" className="icon-button alert-dismiss" aria-label="Dismiss route alert" onClick={onDismissAlert}>×</button>
          </div>
        </section>
      )}

      <div className="panel-heading control-heading">
        <div>
          <span className="eyebrow"><Activity size={13} /> OPERATIONS</span>
          <h1>Control room</h1>
          <p>Dispatch, observe and coordinate the city response.</p>
        </div>
        <span className={`simulation-state ${snapshot?.running ? "simulation-state-on" : ""}`}>
          <i /> {snapshot?.running ? "LIVE SIM" : "PAUSED"}
        </span>
      </div>

      <div className="control-summary">
        <div><span>SIM CLOCK</span><strong>{formatClock(snapshot?.simClockMin ?? 0)}</strong></div>
        <div><span>ACTIVE</span><strong>{snapshot?.activeAssignments.length ?? 0}</strong></div>
        <div><span>QUEUED</span><strong>{queue.filter((request) => request.status === "QUEUED").length}</strong></div>
      </div>

      <div className="segmented-tabs control-tabs" role="tablist" aria-label="Control room panels">
        {TABS.map((tab) => (
          <button type="button" role="tab" aria-selected={activeTab === tab.id} className={activeTab === tab.id ? "is-active" : ""} key={tab.id} onClick={() => setActiveTab(tab.id)}>
            {tab.label}
          </button>
        ))}
      </div>

      {controlError && <p className="inline-error" role="alert">{controlError}</p>}

      {activeTab === "dispatch" && (
        <div className="control-tab-content">
          <section className="control-card">
            <div className="card-title-row"><div><span className="eyebrow">CALL LAUNCHER</span><h2>New dispatch request</h2></div><Siren size={18} /></div>
            <form className="dispatch-form" onSubmit={(event) => void submitCall(event)}>
              <div className="form-grid-two">
                <label className="select-field"><span>Priority</span>
                  <select value={priorityTier} onChange={(event) => setPriorityTier(event.target.value as PriorityTier)}>
                    {(["P1", "P2", "P3", "P4"] as const).map((tier) => <option value={tier} key={tier}>{tier}{tier === "P1" ? " · Critical" : ""}</option>)}
                  </select>
                </label>
                <label className="select-field"><span>Request type</span>
                  <select value={requestType} onChange={(event) => {
                    setRequestType(event.target.value as RequestType);
                    setItemCode("");
                    setDestinationFacilityId("");
                    setColdChainRequired(false);
                  }}>
                    <option value="EMERGENCY">Emergency</option>
                    <option value="TRANSFER">Transfer</option>
                    <option value="BLOOD_STAT">Blood STAT</option>
                    <option value="MED_ROUTINE">Medical supply</option>
                  </select>
                </label>
              </div>
              <label className="select-field"><span>Origin junction</span>
                <select value={originJunctionId} onChange={(event) => setOriginJunctionId(Number(event.target.value))} required>
                  {originOptions.map((junction) => <option value={junction.id} key={junction.id}>{junction.name} · {junction.zone}</option>)}
                </select>
              </label>
              <div className="form-grid-two">
                <label className="select-field"><span>Required bed</span>
                  <select value={bedType} onChange={(event) => setBedType(event.target.value)}>
                    <option value="">Not specified</option>
                    <option value="ICU_BED">ICU bed</option>
                    <option value="GENERAL_BED">General bed</option>
                  </select>
                </label>
                {requestType !== "BLOOD_STAT" && requestType !== "MED_ROUTINE" && <label className="select-field"><span>Ambulance class</span>
                  <select value={ambulanceType} onChange={(event) => setAmbulanceType(event.target.value)}>
                    <option value="">Automatic</option>
                    <option value="ALS_AMB">ALS ambulance</option>
                    <option value="BLS_AMB">BLS ambulance</option>
                  </select>
                </label>}
              </div>
              {(requestType === "BLOOD_STAT" || requestType === "MED_ROUTINE" || requestType === "TRANSFER") && (
                <label className="select-field"><span>Destination facility{requestType === "TRANSFER" ? " (optional)" : ""}</span>
                  <select value={destinationFacilityId} onChange={(event) => setDestinationFacilityId(event.target.value ? Number(event.target.value) : "")} required={requestType !== "TRANSFER"}>
                    <option value="">Select a destination</option>
                    {(snapshot?.facilities ?? []).filter((facility) => facility.facilityType === "HOSPITAL" || facility.facilityType === "CLINIC").map((facility) => (
                      <option key={facility.id} value={facility.id}>{facility.name} · {facility.zone}</option>
                    ))}
                  </select>
                </label>
              )}
              {(requestType === "EMERGENCY" || requestType === "BLOOD_STAT") && (
                <label className="select-field"><span>Blood group{requestType === "EMERGENCY" ? " (optional)" : ""}</span>
                  <select value={itemCode} onChange={(event) => setItemCode(event.target.value)} required={requestType === "BLOOD_STAT"}>
                    <option value="">Select an item</option>
                    <option value="BLOOD_O_NEG">O negative blood</option>
                    <option value="BLOOD_O_POS">O positive blood</option>
                    <option value="BLOOD_A_POS">A positive blood</option>
                  </select>
                </label>
              )}
              {requestType === "MED_ROUTINE" && (
                <label className="select-field"><span>Supply item</span>
                  <select value={itemCode} onChange={(event) => setItemCode(event.target.value)} required>
                    <option value="">Select an item</option>
                    <option value="TRAUMA_KIT">Trauma kit</option>
                    <option value="INSULIN">Insulin</option>
                    <option value="FIRST_AID">First aid supplies</option>
                  </select>
                </label>
              )}
              {(requestType === "MED_ROUTINE" || requestType === "BLOOD_STAT") && (
                <label className="checkbox-field">
                  <input type="checkbox" checked={coldChainRequired} onChange={(event) => setColdChainRequired(event.target.checked)} />
                  <span>Requires cold-chain transport</span>
                </label>
              )}
              {formError && <p className="field-error" role="alert">{formError}</p>}
              <button type="submit" className="button button-primary button-full" disabled={submitting || !snapshot?.junctions.length}>
                {submitting ? <span className="spinner-small" /> : <Siren size={15} />}
                {submitting ? "Dispatching…" : "Create Dispatch"}
              </button>
            </form>
            {outcome && (
              <div className={`dispatch-outcome ${outcome.assigned ? "dispatch-outcome-good" : "dispatch-outcome-warn"}`} role="status">
                <strong>{outcome.assigned ? "Unit assigned" : outcome.status}</strong>
                <span>{outcome.message ?? `Request #${outcome.requestId ?? "—"} ${outcome.status.toLowerCase()}.`}</span>
                {outcome.requestId && <a href={`/track/${outcome.requestId}`}>Open tracking <ArrowUpRight size={13} /></a>}
              </div>
            )}
          </section>
          <section className="chaos-card">
            <div className="chaos-card-icon"><AlertOctagon size={18} /></div>
            <div><strong>Chaos mode</strong><p>Inject a six-call crash surge, block priority roads and stress ICU capacity.</p></div>
            <button type="button" className="button button-danger button-small" onClick={() => void runControl({ action: "chaosMode" })}>Trigger</button>
          </section>
        </div>
      )}

      {activeTab === "queue" && (
        <div className="control-tab-content">
          <section className="control-card">
            <div className="card-title-row"><div><span className="eyebrow">LIVE PRIORITY QUEUE</span><h2>{queue.length} active requests</h2></div><span className="live-indicator"><i /> LIVE</span></div>
            <div className="queue-list">
              {queue.length === 0 && <p className="empty-copy">No active requests. New calls appear here as dispatch begins.</p>}
              {queue.map((request) => (
                <button
                  type="button"
                  className={`queue-item priority-${request.priorityTier.toLowerCase()} ${request.priorityTier === "P4" && request.waitMins > 20 ? "queue-aging" : ""}`}
                  key={request.requestId}
                  onClick={() => {
                    const assignment = snapshot?.activeAssignments.find((item) => item.requestId === request.requestId);
                    if (assignment) {
                      onAssignmentSelect(assignment);
                      setActiveTab("scorecard");
                    }
                  }}
                >
                  <span className="queue-priority">{request.priorityTier}</span>
                  <span className="queue-description"><strong>#{request.requestId} · {request.requestType.replace("_", " ")}</strong><small>{request.status} · {request.requiredBedType ?? request.requiredItemCode ?? "Resource pending"}</small></span>
                  <span className="queue-score"><b>{request.priorityScore.toFixed(1)}</b><small>score</small></span>
                  <span className="queue-age">{request.waitMins.toFixed(0)}m{request.priorityTier === "P4" && request.waitMins > 20 ? <ArrowUpRight size={13} /> : null}</span>
                </button>
              ))}
            </div>
          </section>
          <section className="control-card">
            <div className="card-title-row"><div><span className="eyebrow">RESOURCE HOLDS</span><h2>Active TTL reservations</h2></div><Clock3 size={17} /></div>
            <div className="holds-list">
              {(snapshot?.resourceHolds ?? []).length === 0 && <p className="empty-copy">No active resource holds.</p>}
              {(snapshot?.resourceHolds ?? []).map((hold) => <HoldCountdown hold={hold} now={now} key={hold.holdId} />)}
            </div>
          </section>
          <section className="control-card">
            <div className="card-title-row"><div><span className="eyebrow">EVENT FEED</span><h2>Latest dispatch events</h2></div><Activity size={17} /></div>
            <div className="event-feed">
              {(snapshot?.simulationEvents ?? []).slice(0, 40).map((event) => (
                <div className={`feed-event ${eventTone(event.eventType)}`} key={event.id}>
                  <span className="feed-event-dot" />
                  <span><strong>{event.eventType.replaceAll("_", " ")}</strong><small>{event.requestId ? `Request #${event.requestId}` : event.payload.message ? String(event.payload.message) : "Simulation event"}</small></span>
                  <time>{event.simClockMin.toFixed(0)}m</time>
                </div>
              ))}
              {(snapshot?.simulationEvents ?? []).length === 0 && <p className="empty-copy">Events will appear as the simulation runs.</p>}
            </div>
          </section>
        </div>
      )}

      {activeTab === "scorecard" && (
        <div className="control-tab-content">
          {selectedAssignment ? (
            <section className="control-card scorecard-card">
              <div className="card-title-row">
                <div><span className="eyebrow">EXPLAINABLE DISPATCH</span><h2>Request #{selectedAssignment.requestId}</h2></div>
                <span className="engine-pill">{selectedAssignment.engineMode}</span>
              </div>
              <div className="scorecard-unit">
                <span className="unit-avatar">{snapshot?.fleetUnits.find((unit) => unit.id === selectedAssignment.unitId)?.unitClass === "ALS_AMB" ? "A" : "B"}</span>
                <div><strong>{snapshot?.fleetUnits.find((unit) => unit.id === selectedAssignment.unitId)?.callSign ?? `Unit ${selectedAssignment.unitId}`}</strong><small>{selectedFacility?.name ?? "Destination pending"}</small></div>
                <span className="eta-chip"><Clock3 size={12} /> {selectedAssignment.plannedEtaMins.toFixed(1)} min</span>
              </div>
              <div className="score-equation">
                <ScoreRow label="Leg 1" value={selectedAssignment.costBreakdown.leg1Mins} />
                <ScoreRow label="Leg 2" value={selectedAssignment.costBreakdown.leg2Mins} />
                <ScoreRow label="Prep wait" value={selectedAssignment.costBreakdown.prepWaitMins} />
                <ScoreRow label="Herd penalty" value={selectedAssignment.costBreakdown.herdPenaltyMins} />
                <ScoreRow label="Staleness penalty" value={selectedAssignment.costBreakdown.stalenessPenaltyMins} />
                <div className="score-total"><span>Total route score</span><strong>{Number(selectedAssignment.costBreakdown.totalScoreMins ?? selectedAssignment.plannedEtaMins).toFixed(2)} min</strong></div>
              </div>
              {typeof selectedAssignment.costBreakdown.linkedBloodRequestId === "number" && (
                <div className="linked-blood-link"><span>Linked blood courier request</span><a href={`/track/${selectedAssignment.costBreakdown.linkedBloodRequestId}`}>#{selectedAssignment.costBreakdown.linkedBloodRequestId} <ArrowUpRight size={12} /></a></div>
              )}
              {Array.isArray(selectedAssignment.costBreakdown.disqualified) && selectedAssignment.costBreakdown.disqualified.length > 0 && (
                <div className="disqualified-list">
                  <h3>Closer hospitals ruled out</h3>
                  {(selectedAssignment.costBreakdown.disqualified as Array<{ facilityName?: string; reason?: string; distanceKm?: number }>).map((candidate, index) => (
                    <div className="disqualified-row" key={`${candidate.facilityName}-${index}`}><span>{candidate.facilityName ?? "Facility"} · {Number(candidate.distanceKm ?? 0).toFixed(1)} km</span><small>{candidate.reason ?? "Not eligible"}</small></div>
                  ))}
                </div>
              )}
              <div className="scorecard-hint"><AlertOctagon size={15} /><span>Disruptions update the route score and reroute alert in real time.</span></div>
            </section>
          ) : (
            <div className="empty-panel dark-empty"><Activity size={20} /><span>Select an active assignment on the map or in the queue to inspect its scorecard.</span></div>
          )}
        </div>
      )}

      {activeTab === "replay" && (
        <div className="control-tab-content">
          <section className="control-card replay-card">
            <div className="card-title-row"><div><span className="eyebrow">BLACK-BOX TIME TRAVEL</span><h2>Simulation replay</h2></div><button type="button" className="button button-outline button-small" disabled={!snapshot?.simRunId || replayLoading} onClick={() => void loadReplay()}>{replayLoading ? "Loading…" : "Load run"}</button></div>
            <p className="muted-copy">Scrub the event log for run <code>{snapshot?.simRunId ?? "—"}</code>.</p>
            {replayError && <p className="field-error">{replayError}</p>}
            <div className="replay-controls">
              <button type="button" className="icon-button" disabled={!replayEvents.length || replayIndex <= 0} onClick={() => setReplayIndex((index) => Math.max(0, index - 1))} aria-label="Previous event"><ChevronLeft size={17} /></button>
              <input aria-label="Replay event position" type="range" min={0} max={Math.max(0, replayEvents.length - 1)} value={replayIndex} disabled={!replayEvents.length} onChange={(event) => setReplayIndex(Number(event.target.value))} />
              <button type="button" className="icon-button" disabled={!replayEvents.length || replayIndex >= replayEvents.length - 1} onClick={() => setReplayIndex((index) => Math.min(replayEvents.length - 1, index + 1))} aria-label="Next event"><ChevronRight size={17} /></button>
            </div>
            <div className="replay-position">{replayEvents.length ? `Event ${replayIndex + 1} of ${replayEvents.length}` : "No replay loaded"}</div>
            {selectedEvent && (
              <div className="replay-event-card">
                <span className="event-type-tag">{selectedEvent.eventType.replaceAll("_", " ")}</span>
                <strong>{selectedEvent.simClockMin.toFixed(1)} simulation minutes</strong>
                <small>{selectedEvent.createdAt ?? "Timestamp unavailable"} · {selectedEvent.requestId ? `Request #${selectedEvent.requestId}` : "System event"}</small>
                <pre>{JSON.stringify(selectedEvent.payload, null, 2)}</pre>
              </div>
            )}
          </section>
        </div>
      )}

      {activeTab === "arena" && (
        <div className="control-tab-content">
          <section className="control-card arena-card">
            <div className="card-title-row"><div><span className="eyebrow">ALGORITHM ARENA</span><h2>Compare routing engines</h2></div><button type="button" className="button button-primary button-small" disabled={benchmarkRunning} onClick={() => void runBenchmark()}>{benchmarkRunning ? <span className="spinner-small" /> : <Play size={13} />}{benchmarkRunning ? "Running…" : "Run 250 events"}</button></div>
            <p className="muted-copy">Deterministic seeded comparison; the live dispatch tables are not modified.</p>
            {benchmarkError && <p className="field-error">{benchmarkError}</p>}
            {benchmark && <p className="benchmark-meta">Seed {benchmark.seed} · {benchmark.totalEvents} events · run {benchmark.benchmarkRunId}</p>}
            {benchmark && (
              <div className="benchmark-grid">
                {METRICS.map((metric) => {
                  const chartData = benchmark.results.map((result) => ({
                    engine: result.engineMode,
                    value: Number(result[metric.key]),
                  }));
                  return (
                    <div className="benchmark-chart" key={metric.key}>
                      <strong>{metric.label}</strong>
                      <ResponsiveContainer width="100%" height={132}>
                        <BarChart data={chartData} margin={{ top: 8, right: 4, bottom: 0, left: -22 }}>
                          <CartesianGrid stroke="#243445" vertical={false} />
                          <XAxis dataKey="engine" tick={{ fill: "#91a4b7", fontSize: 10 }} axisLine={false} tickLine={false} />
                          <YAxis tick={{ fill: "#91a4b7", fontSize: 9 }} axisLine={false} tickLine={false} />
                          <Tooltip formatter={(value) => [`${Number(value).toFixed(2)}${metric.suffix ?? ""}`, metric.label]} contentStyle={{ background: "#111c29", border: "1px solid #2b3d4d", borderRadius: 9, color: "#e5edf5" }} />
                          <Bar dataKey="value" fill="#35c99a" radius={[4, 4, 0, 0]} />
                        </BarChart>
                      </ResponsiveContainer>
                    </div>
                  );
                })}
              </div>
            )}
            {!benchmark && !benchmarkRunning && <div className="arena-empty"><Activity size={23} /><span>Run the arena to see ETA, safety and compute metrics.</span></div>}
            {benchmark && <div className="benchmark-summary"><span><strong>{benchmark.results.length}</strong> engines</span><span><strong>{benchmark.results.reduce((total, result) => total + result.assignedEvents, 0)}</strong> assignments evaluated</span><span><strong>{benchmark.results.every((result) => result.doubleBookings === 0) ? "0" : "Check"}</strong> double bookings</span></div>}
          </section>
        </div>
      )}
    </aside>
  );
}

function HoldCountdown({ hold, now }: { hold: ResourceHold; now: number }) {
  const seconds = holdSeconds(hold, now);
  return (
    <div className={`hold-row ${seconds <= 30 ? "hold-expiring" : ""}`}>
      <div><strong>{hold.resourceType.replace("_", " ")}</strong><small>Request #{hold.requestId} · Facility #{hold.facilityId}{hold.itemCode ? ` · ${hold.itemCode}` : ""}</small></div>
      <span>{seconds > 0 ? `${Math.floor(seconds / 60)}:${String(seconds % 60).padStart(2, "0")}` : "Expired"}</span>
    </div>
  );
}

function ScoreRow({ label, value }: { label: string; value: unknown }) {
  const numeric = typeof value === "number" ? value : Number(value ?? 0);
  return <div className="score-row"><span>{label}</span><b>{numeric.toFixed(2)} min</b></div>;
}
