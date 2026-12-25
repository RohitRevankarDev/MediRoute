import { api } from "@/lib/api";
import type { NearbyRealPlace } from "@/lib/types";

export type RealPlace = NearbyRealPlace;

const cache = new Map<string, { places: RealPlace[]; expiresAt: number }>();
const LAST_PLACES_KEY = "medroute:real-places:last";
const CACHE_PREFIX = "medroute:real-places:";
const CACHE_TTL_MS = 30 * 60 * 1000;

function cacheKey(lat: number, lng: number, mode: "emergency" | "non_emergency"): string {
  return `${lat.toFixed(2)},${lng.toFixed(2)}:${mode}`;
}

function readPlaceCache(key: string): RealPlace[] | null {
  const inMemory = cache.get(key);
  if (inMemory && inMemory.expiresAt > Date.now()) return inMemory.places;
  if (inMemory) cache.delete(key);
  if (typeof window === "undefined") return null;
  try {
    const stored = window.sessionStorage.getItem(`${CACHE_PREFIX}${key}`);
    if (!stored) return null;
    const parsed: unknown = JSON.parse(stored);
    if (
      typeof parsed !== "object" || parsed === null ||
      !("expiresAt" in parsed) || typeof parsed.expiresAt !== "number" ||
      parsed.expiresAt < Date.now() ||
      !("places" in parsed) || !Array.isArray(parsed.places)
    ) return null;
    const places = parsed.places as RealPlace[];
    cache.set(key, { places, expiresAt: Date.now() + CACHE_TTL_MS });
    return places;
  } catch {
    return null;
  }
}

export async function getNearbyRealPlaces(
  lat: number,
  lng: number,
  mode: "emergency" | "non_emergency" = "emergency",
  signal?: AbortSignal,
): Promise<RealPlace[]> {
  if (!Number.isFinite(lat) || !Number.isFinite(lng) || Math.abs(lat) > 90 || Math.abs(lng) > 180) {
    return [];
  }
  const key = cacheKey(lat, lng, mode);
  const cached = readPlaceCache(key);
  if (cached) return cached;

  const controller = new AbortController();
  const timeout = setTimeout(() => controller.abort(), 25_000);
  const abortFromCaller = () => controller.abort();
  signal?.addEventListener("abort", abortFromCaller, { once: true });
  try {
    const places = await api.realPlacesNearby({
      lat,
      lng,
      mode,
      signal: controller.signal,
    });
    cache.set(key, { places, expiresAt: Date.now() + CACHE_TTL_MS });
    if (typeof window !== "undefined") {
      try {
        window.sessionStorage.setItem(`${CACHE_PREFIX}${key}`, JSON.stringify({
          expiresAt: Date.now() + CACHE_TTL_MS,
          places,
        }));
        window.localStorage.setItem(LAST_PLACES_KEY, JSON.stringify(places));
      } catch {
        // Storage can be unavailable in private browsing; the in-memory cache remains usable.
      }
    }
    return places;
  } catch (error) {
    if (controller.signal.aborted || (error instanceof DOMException && error.name === "AbortError")) {
      return [];
    }
    throw error;
  } finally {
    signal?.removeEventListener("abort", abortFromCaller);
    clearTimeout(timeout);
  }
}

export function readCachedRealPlaces(): RealPlace[] {
  if (typeof window === "undefined") return [];
  try {
    const stored = window.localStorage.getItem(LAST_PLACES_KEY);
    if (!stored) return [];
    const places: unknown = JSON.parse(stored);
    return Array.isArray(places) ? places as RealPlace[] : [];
  } catch {
    return [];
  }
}
