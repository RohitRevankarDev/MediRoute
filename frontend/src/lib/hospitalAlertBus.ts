export interface HospitalCandidate {
  facilityId: number;
  placeId?: string;
  name: string;
  phone: string | null;
  lat: number;
  lng: number;
}

export interface SosAlert {
  alertId: string;
  createdAt: number;
  patientLocation: { lat: number; lng: number };
  accuracyMeters: number | null;
  originJunctionId: number;
  engineMode: "NAIVE" | "DIJKSTRA" | "ASTAR";
  candidates: HospitalCandidate[];
  activeIndex: number;
}

export type HospitalAlertEvent =
  | { kind: "sos"; alert: SosAlert; eventId: string }
  | { kind: "busy"; alertId: string; activeIndex: number; eventId: string }
  | { kind: "accepted"; alertId: string; requestId: number; eventId: string }
  | { kind: "closed"; alertId: string; eventId: string };

const CHANNEL_NAME = "medroute-sos";
const EVENT_KEY = "medroute:sos:event";
const PRESENCE_KEY = "medroute:hospital-desk:heartbeat";
const PRESENCE_TTL_MS = 15_000;

let channel: BroadcastChannel | null = null;

function getChannel(): BroadcastChannel | null {
  if (typeof window === "undefined" || !("BroadcastChannel" in window)) return null;
  channel ??= new BroadcastChannel(CHANNEL_NAME);
  return channel;
}

export function publishHospitalEvent(event: HospitalAlertEvent): void {
  if (typeof window === "undefined") return;
  getChannel()?.postMessage(event);
  try {
    window.localStorage.setItem(EVENT_KEY, JSON.stringify(event));
  } catch {
    // BroadcastChannel still synchronizes open tabs when local storage is unavailable.
  }
}

export function subscribeHospitalEvents(listener: (event: HospitalAlertEvent) => void): () => void {
  const currentChannel = getChannel();
  const handleMessage = (message: MessageEvent<unknown>) => {
    if (isHospitalAlertEvent(message.data)) listener(message.data);
  };
  const handleStorage = (event: StorageEvent) => {
    if (event.key !== EVENT_KEY || !event.newValue) return;
    try {
      const payload: unknown = JSON.parse(event.newValue);
      if (isHospitalAlertEvent(payload)) listener(payload);
    } catch {
      return;
    }
  };
  currentChannel?.addEventListener("message", handleMessage);
  window.addEventListener("storage", handleStorage);
  return () => {
    currentChannel?.removeEventListener("message", handleMessage);
    window.removeEventListener("storage", handleStorage);
  };
}

export function isHospitalAlertEvent(value: unknown): value is HospitalAlertEvent {
  return typeof value === "object" && value !== null &&
    "kind" in value && ["sos", "busy", "accepted", "closed"].includes(String(value.kind)) &&
    "eventId" in value && typeof value.eventId === "string";
}

export function readLastHospitalEvent(): HospitalAlertEvent | null {
  if (typeof window === "undefined") return null;
  try {
    const value: unknown = JSON.parse(window.localStorage.getItem(EVENT_KEY) ?? "null");
    return isHospitalAlertEvent(value) ? value : null;
  } catch {
    return null;
  }
}

export function setHospitalDeskPresence(open: boolean): void {
  if (typeof window === "undefined") return;
  try {
    if (open) window.localStorage.setItem(PRESENCE_KEY, String(Date.now()));
    else window.localStorage.removeItem(PRESENCE_KEY);
  } catch {
    return;
  }
}

export function isHospitalDeskOpen(): boolean {
  if (typeof window === "undefined") return false;
  try {
    const lastSeen = Number(window.localStorage.getItem(PRESENCE_KEY));
    return Number.isFinite(lastSeen) && Date.now() - lastSeen < PRESENCE_TTL_MS;
  } catch {
    return false;
  }
}

export function newHospitalEventId(): string {
  return typeof crypto !== "undefined" && "randomUUID" in crypto
    ? crypto.randomUUID()
    : `${Date.now()}-${Math.random().toString(36).slice(2)}`;
}
