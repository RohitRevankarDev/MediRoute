import type {
  BenchmarkReport,
  AuthResponse,
  CityState,
  CreateRequestInput,
  DispatchOutcome,
  EngineMode,
  GeocodingResult,
  NearbyFacilityItem,
  NearbyRealPlace,
  RerouteAlert,
  SimulationEvent,
  TrackPayload,
  TrafficRoutePayload,
  UnitStatus,
  UserProfile,
} from "@/lib/types";
import type { CityBounds } from "@/lib/geoAnimation";
import { APP_NAME } from "@/lib/brand";

const API_BASE = (process.env.NEXT_PUBLIC_API_URL ?? "http://localhost:8000").replace(/\/+$/, "");
const REQUEST_TIMEOUT_MS = 10_000;
const AUTH_TOKEN_KEY = "medroute.auth.token";
const AUTH_USER_KEY = "medroute.auth.user";
const GUEST_SESSION_KEY = "medroute.guest.session";
const PATIENT_SESSION_KEY = "medroute.patient.session";

export function getAuthToken(): string | null {
  return typeof window === "undefined" ? null : window.localStorage.getItem(AUTH_TOKEN_KEY);
}

export function getStoredUser(): UserProfile | null {
  if (typeof window === "undefined") return null;
  const value = window.localStorage.getItem(AUTH_USER_KEY);
  if (!value) return null;
  try {
    return JSON.parse(value) as UserProfile;
  } catch {
    window.localStorage.removeItem(AUTH_USER_KEY);
    return null;
  }
}

export function getGuestSessionId(): string | null {
  if (typeof window === "undefined") return null;
  return window.localStorage.getItem(GUEST_SESSION_KEY)
    ?? window.localStorage.getItem(PATIENT_SESSION_KEY);
}

export function saveAuth(response: AuthResponse): void {
  window.localStorage.setItem(AUTH_TOKEN_KEY, response.accessToken);
  window.localStorage.setItem(AUTH_USER_KEY, JSON.stringify(response.user));
}

export function clearAuth(): void {
  if (typeof window === "undefined") return;
  window.localStorage.removeItem(AUTH_TOKEN_KEY);
  window.localStorage.removeItem(AUTH_USER_KEY);
}

export function getLiveWebSocketUrl(): string {
  const configured = process.env.NEXT_PUBLIC_WS_URL;
  const derived = `${API_BASE.replace(/^https:/i, "wss:").replace(/^http:/i, "ws:")}/ws/live`;
  const url = new URL(configured || derived);
  const token = getAuthToken();
  const guestSessionId = getGuestSessionId();
  if (token) {
    url.searchParams.set("access_token", token);
  } else if (guestSessionId) {
    url.searchParams.set("guestSessionId", guestSessionId);
  }
  return url.toString();
}

export function getTrafficTileUrlTemplate(): string {
  return `${API_BASE}/api/traffic/tiles/{z}/{x}/{y}`;
}

export class ApiError extends Error {
  readonly status: number;
  readonly code: string | null;

  constructor(message: string, status: number, code: string | null = null) {
    super(message);
    this.name = "ApiError";
    this.status = status;
    this.code = code;
  }
}

async function request<T>(
  path: string,
  init?: RequestInit,
  timeoutMs = REQUEST_TIMEOUT_MS,
  includeAuth = true,
): Promise<T> {
  let response: Response;
  const controller = new AbortController();
  const timeout = setTimeout(
    () => controller.abort(new DOMException("The dispatch service did not respond in time.", "TimeoutError")),
    timeoutMs,
  );
  const abort = () => controller.abort(init?.signal?.reason);
  let token: string | null = null;
  init?.signal?.addEventListener("abort", abort, { once: true });
  try {
    const headers = new Headers(init?.headers);
    headers.set("Accept", "application/json");
    token = includeAuth ? getAuthToken() : null;
    if (token) headers.set("Authorization", `Bearer ${token}`);
    response = await fetch(`${API_BASE}${path}`, {
      ...init,
      signal: controller.signal,
      headers,
      cache: "no-store",
    });
  } catch (error) {
    if (init?.signal?.aborted) {
      throw error;
    }
    if (controller.signal.aborted) {
      throw new ApiError("The dispatch service did not respond in time. Check the backend and retry.", 0, "TIMEOUT");
    }
    throw new ApiError(`The ${APP_NAME} backend could not be reached.`, 0);
  } finally {
    clearTimeout(timeout);
    init?.signal?.removeEventListener("abort", abort);
  }

  if (!response.ok) {
    const body: unknown = await response.json().catch(() => null);
    const details =
      typeof body === "object" && body !== null
        ? (body as { message?: unknown; error?: unknown })
        : null;
    const message =
      typeof details?.message === "string"
        ? details.message
        : typeof details?.error === "string"
          ? details.error
          : `Request failed (${response.status}).`;
    if (response.status === 401 && includeAuth && token) {
      clearAuth();
      if (typeof window !== "undefined") {
        if (window.location.pathname.startsWith("/hospital")
            && window.location.pathname !== "/hospital/login") {
          window.location.assign("/hospital/login");
        } else if (window.location.pathname.startsWith("/control-room")
            && window.location.pathname !== "/control-room/login") {
          window.location.assign("/control-room/login");
        }
      }
    }
    throw new ApiError(message, response.status, typeof details?.error === "string" ? details.error : null);
  }
  return (await response.json()) as T;
}

function jsonBody(value: unknown): Pick<RequestInit, "headers" | "body"> {
  return {
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(value),
  };
}

function newIdempotencyKey(): string {
  if (typeof crypto !== "undefined" && typeof crypto.randomUUID === "function") {
    return crypto.randomUUID();
  }
  return `medroute-${Date.now()}-${Math.random().toString(36).slice(2)}`;
}

export const api = {
  health: () => request<{ status: string; appBrand: string; dbConnected: boolean }>("/api/health", undefined, REQUEST_TIMEOUT_MS, false),
  state: () => request<CityState>("/api/state"),
  hospitalState: () => request<CityState>("/api/hospital/state"),
  publicCity: () => request<CityState>("/api/city", undefined, REQUEST_TIMEOUT_MS, false),
  auth: {
    signInWithPhone: async (body: { fullName: string; phone: string }) => {
      const response = await request<AuthResponse>("/api/auth/phone/sign-in", {
        method: "POST", ...jsonBody(body),
      }, 45_000, false);
      saveAuth(response);
      return response;
    },
    requestPhoneOtp: (body: { fullName: string; phone: string }) =>
      request<{ demoOtpEnabled: boolean; demoOtp: string | null; resendAfterSeconds: number; message: string }>(
        "/api/auth/phone/request-otp", { method: "POST", ...jsonBody(body) }, REQUEST_TIMEOUT_MS, false),
    verifyPhoneOtp: async (body: { phone: string; otp: string }) => {
      const response = await request<AuthResponse>("/api/auth/phone/verify-otp", {
        method: "POST", ...jsonBody(body),
      }, REQUEST_TIMEOUT_MS, false);
      saveAuth(response);
      return response;
    },
    register: async (body: {
      fullName: string;
      email: string;
      password: string;
      phone?: string;
    }) => {
      const response = await request<AuthResponse>("/api/auth/register", {
        method: "POST",
        ...jsonBody(body),
      }, REQUEST_TIMEOUT_MS, false);
      saveAuth(response);
      return response;
    },
    login: async (body: { email: string; password: string }) => {
      const response = await request<AuthResponse>("/api/auth/login", {
        method: "POST",
        ...jsonBody(body),
      }, REQUEST_TIMEOUT_MS, false);
      saveAuth(response);
      return response;
    },
    google: async (credential: string) => {
      const response = await request<AuthResponse>("/api/auth/google", {
        method: "POST",
        ...jsonBody({ credential }),
      }, REQUEST_TIMEOUT_MS, false);
      saveAuth(response);
      return response;
    },
    me: async () => {
      const profile = await request<UserProfile>("/api/auth/me");
      if (typeof window !== "undefined") {
        window.localStorage.setItem(AUTH_USER_KEY, JSON.stringify(profile));
      }
      return profile;
    },
    updateProfile: async (body: {
      fullName: string;
      phone?: string;
      bloodGroup?: string;
      emergencyContactName?: string;
      emergencyContactPhone?: string;
      allergiesNote?: string;
    }) => {
      const profile = await request<UserProfile>("/api/auth/profile", {
        method: "PUT",
        ...jsonBody(body),
      });
      if (typeof window !== "undefined") {
        window.localStorage.setItem(AUTH_USER_KEY, JSON.stringify(profile));
      }
      return profile;
    },
    signOut: () => clearAuth(),
  },
  nearby: async (params: {
    lat: number;
    lng: number;
    mode: "emergency" | "non_emergency";
    bedType?: string;
    bloodGroup?: string;
    signal?: AbortSignal;
  }) => {
    const query = new URLSearchParams({
      lat: String(params.lat),
      lng: String(params.lng),
      mode: params.mode,
    });
    if (params.bedType) query.set("bedType", params.bedType);
    if (params.bloodGroup) query.set("bloodGroup", params.bloodGroup);
    const controller = new AbortController();
    const timeout = window.setTimeout(
      () => controller.abort(new DOMException("Nearby facility lookup timed out.", "TimeoutError")),
      12_000,
    );
    const abort = () => controller.abort(params.signal?.reason);
    params.signal?.addEventListener("abort", abort, { once: true });
    try {
      return await request<NearbyFacilityItem[]>(
        `/api/nearby?${query}`,
        { signal: controller.signal },
        15_000,
      );
    } catch (error) {
      if (params.signal?.aborted) throw error;
      if (controller.signal.aborted) {
        throw new ApiError("Road routing timed out. Showing straight-line ETA estimates.", 0, "TIMEOUT");
      }
      throw error;
    } finally {
      window.clearTimeout(timeout);
      params.signal?.removeEventListener("abort", abort);
    }
  },
  trafficStatus: () =>
    request<{ trafficSource: string; liveTrafficEnabled: boolean; trafficTilesEnabled: boolean }>(
      "/api/traffic/status",
    ),
  realPlacesNearby: (params: {
    lat: number;
    lng: number;
    mode: "emergency" | "non_emergency";
    signal?: AbortSignal;
  }) => {
    const query = new URLSearchParams({
      lat: String(params.lat),
      lng: String(params.lng),
      mode: params.mode,
    });
    return request<NearbyRealPlace[]>(
      `/api/real-places/nearby?${query}`,
      { signal: params.signal },
      25_000,
    );
  },
  trafficRoute: (
    origin: { lat: number; lng: number },
    destination: { lat: number; lng: number },
    signal?: AbortSignal,
  ) => {
    const query = new URLSearchParams({
      originLat: String(origin.lat),
      originLng: String(origin.lng),
      destinationLat: String(destination.lat),
      destinationLng: String(destination.lng),
    });
    return request<TrafficRoutePayload>(
      `/api/traffic/route?${query}`,
      { signal },
      15_000,
    );
  },
  createRequest: (body: CreateRequestInput, idempotencyKey = newIdempotencyKey()) =>
    request<DispatchOutcome>("/api/dispatch", {
      method: "POST",
      ...jsonBody(body),
      headers: { "Content-Type": "application/json", "Idempotency-Key": idempotencyKey },
    }, 45_000),
  track: (requestId: number | string) => {
    const guestSessionId = getGuestSessionId();
    const query = guestSessionId ? `?guestSessionId=${encodeURIComponent(guestSessionId)}` : "";
    return request<TrackPayload>(`/api/track/${encodeURIComponent(String(requestId))}${query}`);
  },
  hospitalRequests: () => request<TrackPayload[]>("/api/requests/hospital"),
  activeDispatch: (clientSessionId: string) => {
    const query = new URLSearchParams({ clientSessionId });
    const guestSessionId = getGuestSessionId();
    if (guestSessionId && !getAuthToken()) query.set("guestSessionId", guestSessionId);
    return request<Partial<TrackPayload>>(`/api/requests/active?${query}`);
  },
  acceptHospitalRequest: (
    requestId: number,
    assignment: {
      ambulanceId?: number;
      vehicleNumber?: string;
      ambulanceType?: string;
      driverName?: string;
      driverPhone?: string;
      nurseName?: string;
    } = {},
  ) => request<TrackPayload>(`/api/requests/${requestId}/accept`, {
    method: "PATCH",
    ...jsonBody(assignment),
  }),
  declineHospitalRequest: (requestId: number) =>
    request<{ workflowStatus: string; dispatch: TrackPayload }>(
      `/api/requests/${requestId}/decline`,
      { method: "PATCH" },
    ),
  advanceHospitalRequest: (requestId: number, status: "ARRIVED" | "EN_ROUTE_TO_HOSPITAL" | "HOSPITAL_ARRIVED" | "COMPLETED" = "COMPLETED") =>
    request<TrackPayload>(`/api/requests/${requestId}/status`, {
      method: "PATCH",
      ...jsonBody({ status }),
    }),
  updateSimulationSpeed: (requestId: number, multiplier: 1 | 2 | 5) =>
    request<TrackPayload>(`/api/requests/${requestId}/simulation-speed`, {
      method: "PATCH",
      ...jsonBody({ multiplier }),
    }),
  updateHospitalPayment: (
    requestId: number,
    status: "PAID_UPI_DEMO" | "PAID_CASH" | "COVERED_FREE",
  ) => request<TrackPayload>(`/api/requests/${requestId}/payment${ownerQuery()}`, {
    method: "PATCH",
    ...jsonBody({ status }),
  }),
  cancelHospitalRequest: (requestId: number, reason?: string) =>
    request<TrackPayload>(`/api/dispatch/${requestId}/cancel`, {
      method: "POST", ...jsonBody({ reason }),
    }),
  updatePatientDetails: (
    requestId: number,
    body: { patientDisplayName?: string; patientContactPhone?: string; patientGateNote?: string },
  ) => request<TrackPayload>(`/api/requests/${requestId}/patient-details${ownerQuery()}`, {
    method: "PATCH",
    ...jsonBody(body),
  }),
  myHistory: () => request<TrackPayload[]>("/api/requests/my-history"),
  toggleRoad: (roadId: number, body: { isBlocked?: boolean; trafficMultiplier?: number }) =>
    request<{ roadId: number; isBlocked: boolean; trafficMultiplier: number; rerouteAlerts: RerouteAlert[] }>(
      `/api/roads/${roadId}/toggle-block`,
      { method: "PATCH", ...jsonBody(body) },
    ),
  updateCapacity: (
    facilityId: number,
    body: { icuBeds?: number; generalBeds?: number; markStale?: boolean },
  ) =>
    request<{ facilityId: number; icuBeds: number | null; generalBeds: number | null; markStale: boolean; rerouteAlerts: RerouteAlert[] }>(
      `/api/hospitals/${facilityId}/capacity`,
      { method: "PATCH", ...jsonBody(body) },
    ),
  updateUnitStatus: (unitId: number, status: UnitStatus) =>
    request<{ unitId: number; status: UnitStatus }>(`/api/units/${unitId}/status`, {
      method: "PATCH",
      ...jsonBody({ status }),
    }),
  resetDemoFleet: () =>
    request<{ releasedStaleUnits: number; activeRidesUntouched: boolean }>(
      "/api/dev/fleet/reset",
      { method: "POST" },
    ),
  control: (body: {
    action: string;
    speed?: number;
    rushHour?: boolean;
    engineMode?: EngineMode;
  }) => request<CityState>("/api/sim/control", { method: "POST", ...jsonBody(body) }),
  replay: (simRunId: string) =>
    request<SimulationEvent[]>(`/api/replay/${encodeURIComponent(simRunId)}`),
  benchmark: () =>
    request<BenchmarkReport>("/api/benchmark/run", { method: "POST" }),
  exportRun: async (simRunId: string, format: "json" | "csv"): Promise<void> => {
    let response: Response;
    try {
      response = await fetch(
        `${API_BASE}/api/export/${encodeURIComponent(simRunId)}?format=${format}`,
        {
          cache: "no-store",
          headers: getAuthToken()
            ? { Authorization: `Bearer ${getAuthToken()}` }
            : undefined,
        },
      );
    } catch {
      throw new ApiError(`The ${APP_NAME} backend could not be reached.`, 0);
    }
    if (!response.ok) {
      if (response.status === 401 && getAuthToken()) {
        clearAuth();
        if (window.location.pathname.startsWith("/control-room")) {
          window.location.assign("/control-room/login");
        }
      }
      throw new ApiError(`Export failed (${response.status}).`, response.status);
    }
    const blob = await response.blob();
    const url = URL.createObjectURL(blob);
    const link = document.createElement("a");
    link.href = url;
    link.download = `medroute-${simRunId}.${format}`;
    link.click();
    window.setTimeout(() => URL.revokeObjectURL(url), 1000);
  },
};

function ownerQuery(): string {
  const guestSessionId = getGuestSessionId();
  return guestSessionId && !getAuthToken()
    ? `?guestSessionId=${encodeURIComponent(guestSessionId)}`
    : "";
}

function isWithinCityBounds(lat: number, lng: number, bounds: CityBounds): boolean {
  return lat >= bounds.minLat && lat <= bounds.maxLat && lng >= bounds.minLng && lng <= bounds.maxLng;
}

function photonResults(data: unknown, bounds: CityBounds): GeocodingResult[] {
  if (typeof data !== "object" || data === null || !("features" in data) || !Array.isArray(data.features)) {
    return [];
  }
  return data.features.flatMap((feature): GeocodingResult[] => {
    if (typeof feature !== "object" || feature === null || !("geometry" in feature) || !("properties" in feature)) {
      return [];
    }
    const geometry = feature.geometry;
    const properties = feature.properties;
    if (
      typeof geometry !== "object" ||
      geometry === null ||
      !("coordinates" in geometry) ||
      !Array.isArray(geometry.coordinates) ||
      typeof properties !== "object" ||
      properties === null
    ) {
      return [];
    }
    const [lng, lat] = geometry.coordinates;
    if (typeof lng !== "number" || typeof lat !== "number" || !isWithinCityBounds(lat, lng, bounds)) return [];
    const address = properties as Record<string, unknown>;
    const displayName = [address.name, address.street, address.city, address.state, address.country]
      .filter((part): part is string => typeof part === "string" && part.length > 0)
      .join(", ");
    return [{ displayName: displayName || "Unnamed location", lat, lng }];
  });
}

async function nominatimSearch(
  query: string,
  bounds: CityBounds,
  signal?: AbortSignal,
): Promise<GeocodingResult[]> {
  const params = new URLSearchParams({
    q: query,
    format: "jsonv2",
    limit: "5",
    viewbox: `${bounds.minLng},${bounds.maxLat},${bounds.maxLng},${bounds.minLat}`,
    bounded: "1",
  });
  const response = await fetch(`https://nominatim.openstreetmap.org/search?${params}`, {
    signal,
    headers: { Accept: "application/json" },
  });
  if (!response.ok) throw new Error(`Address search failed (${response.status}).`);
  const data: unknown = await response.json();
  if (!Array.isArray(data)) return [];
  return data.flatMap((entry): GeocodingResult[] => {
    if (typeof entry !== "object" || entry === null) return [];
    const item = entry as Record<string, unknown>;
    const lat = typeof item.lat === "string" ? Number(item.lat) : NaN;
    const lng = typeof item.lon === "string" ? Number(item.lon) : NaN;
    if (!Number.isFinite(lat) || !Number.isFinite(lng) || !isWithinCityBounds(lat, lng, bounds)) return [];
    return [{ displayName: String(item.display_name ?? "Unnamed location"), lat, lng }];
  });
}

export async function searchAddress(
  query: string,
  bounds: CityBounds | null,
  signal?: AbortSignal,
): Promise<GeocodingResult[]> {
  const trimmed = query.trim();
  if (trimmed.length < 3 || !bounds) return [];
  const params = new URLSearchParams({
    q: trimmed,
    limit: "5",
    lat: String(bounds.centerLat),
    lon: String(bounds.centerLng),
    bbox: `${bounds.minLng},${bounds.minLat},${bounds.maxLng},${bounds.maxLat}`,
  });
  try {
    const response = await fetch(`https://photon.komoot.io/api/?${params}`, {
      signal,
      headers: { Accept: "application/json" },
    });
    if (!response.ok) throw new Error(`Address search failed (${response.status}).`);
    const results = photonResults(await response.json(), bounds);
    if (results.length > 0) return results;
  } catch (error) {
    if (error instanceof DOMException && error.name === "AbortError") throw error;
  }
  return nominatimSearch(trimmed, bounds, signal);
}
