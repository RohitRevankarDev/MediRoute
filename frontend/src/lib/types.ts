export type UnitClass = "ALS_AMB" | "BLS_AMB" | "MED_COURIER";
export type UnitStatus = "IDLE" | "EN_ROUTE_PICKUP" | "EN_ROUTE_DEST" | "OFFLINE";
export type FacilityType = "HOSPITAL" | "CLINIC" | "BLOOD_BANK" | "PHARMACY";
export type RequestType = "EMERGENCY" | "TRANSFER" | "BLOOD_STAT" | "MED_ROUTINE";
export type PriorityTier = "P1" | "P2" | "P3" | "P4";
export type EngineMode = "NAIVE" | "DIJKSTRA" | "ASTAR";
export type TrafficLevel = "LOW" | "MODERATE" | "HEAVY" | "SEVERE";
export type TrafficSource = "TOMTOM_LIVE" | "ESTIMATED_IST_PROFILE";
export type Position = [lng: number, lat: number];

export interface TrafficSegment {
  startIdx: number;
  endIdx: number;
  category: TrafficLevel;
  magnitude: number;
  speedKmh: number;
  delaySeconds: number;
}

export interface TrafficRoutePayload {
  routeCoords: [lat: number, lng: number][];
  distanceMeters: number;
  liveDurationSeconds: number;
  noTrafficDurationSeconds: number;
  historicDurationSeconds: number | null;
  trafficDelaySeconds: number;
  trafficLevel: TrafficLevel;
  trafficSource: TrafficSource;
  trafficSegments: TrafficSegment[];
}

export interface Junction {
  id: number;
  name: string;
  zone: string;
  lat: number;
  lng: number;
}

export interface Road {
  id: number;
  fromId: number;
  toId: number;
  name: string;
  roadType: string;
  distanceKm: number;
  baseMins: number;
  trafficMultiplier: number;
  isBlocked: boolean;
  geometry: Position[];
}

export interface InventoryItem {
  itemCode: string;
  itemCategory: "BLOOD" | "MED_CRITICAL" | "MED_ROUTINE";
  qtyAvailable: number;
}

export interface Facility {
  id: number;
  name: string;
  facilityType: FacilityType;
  zone: string;
  junctionId: number;
  phone: string | null;
  is24x7: boolean;
  lastReportedAt: string | null;
  isStale: boolean;
  traumaLevel: number | null;
  icuBeds: number | null;
  generalBeds: number | null;
  inventory: InventoryItem[];
  bloodStock: number;
  bloodAvailable: boolean;
}

export interface FleetUnit {
  id: number;
  callSign: string;
  unitClass: UnitClass;
  hasColdChain: boolean;
  homeZone: string;
  currentJunctionId: number;
  status: UnitStatus;
  stationFacilityId: number | null;
  driverName: string | null;
  driverPhone: string | null;
  nurseName: string | null;
  isDemoUnit: boolean;
}

export interface TurnInstruction {
  maneuver: string;
  junctionId: number;
  junctionName: string;
  distanceMeters: number;
  instructionText: string;
}

export interface RouteResult {
  reachable: boolean;
  engineMode: EngineMode;
  nodeIds: number[];
  edgeIds: number[];
  polyline: Position[];
  etaMins: number;
  distanceKm: number;
  nodesExplored: number;
  computeMs: number;
  turns: TurnInstruction[];
  trafficSource?: TrafficSource;
  trafficDelaySeconds?: number;
  noTrafficDurationSeconds?: number;
  trafficLevel?: TrafficLevel;
  trafficSegments?: TrafficSegment[];
}

export interface DispatchRequest {
  requestId: number;
  requestType: RequestType;
  priorityTier: PriorityTier;
  priorityScore: number;
  waitMins: number;
  originJunctionId: number;
  destinationFacilityId: number | null;
  requiredAmbulanceType: string | null;
  requiredBedType: string | null;
  requiredItemCode: string | null;
  coldChainRequired: boolean;
  status: string;
  createdAt: string;
  simClockMin: number;
  workflowStatus?: string | null;
  requestedAt?: string | null;
  acceptedAt?: string | null;
  dispatchedAt?: string | null;
  arrivingAt?: string | null;
  arrivedAt?: string | null;
  hospitalId?: number | null;
  hospitalName?: string | null;
  hospitalPhone?: string | null;
  hospitalPlaceId?: string | null;
  hospitalSource?: "OVERPASS" | "CACHE" | "CITY_GRAPH" | null;
  hospitalLat?: number | null;
  hospitalLng?: number | null;
  hospitalDistanceKm?: number | null;
  hospitalEtaSeconds?: number | null;
  ambulanceId?: number | null;
  vehicleNumber?: string | null;
  ambulanceType?: string | null;
  driverName?: string | null;
  driverPhone?: string | null;
  nurseName?: string | null;
  initialEtaSeconds?: number | null;
  remainingEtaSeconds?: number | null;
  estimatedArrivalAt?: string | null;
  distanceKm?: number | null;
  remainingDistanceKm?: number | null;
  ambulanceLat?: number | null;
  ambulanceLng?: number | null;
  routeProgress?: number;
  routeCoords?: Position[] | null;
  patientLat?: number | null;
  patientLng?: number | null;
  paymentStatus?: "PENDING" | "PAID_UPI_DEMO" | "PAID_CASH" | "COVERED_FREE" | null;
  demoFareBaseInr?: number | null;
  demoFarePerKmInr?: number | null;
  demoFareTotalInr?: number | null;
  paymentCompletedAt?: string | null;
}

export interface CostBreakdown {
  leg1Mins?: number;
  leg2Mins?: number;
  prepWaitMins?: number;
  herdPenaltyMins?: number;
  stalenessPenaltyMins?: number;
  totalScoreMins?: number;
  [key: string]: number | string | boolean | null | undefined;
}

export interface ActiveAssignment {
  assignmentId: number;
  requestId: number;
  unitId: number;
  sourceFacilityId: number | null;
  targetFacilityId: number | null;
  leg1: RouteResult | null;
  leg2: RouteResult | null;
  plannedEtaMins: number;
  actualMins: number | null;
  costBreakdown: CostBreakdown;
  rerouteCount: number;
  wasPreempted: boolean;
  batchGroupId: string | null;
  engineMode: EngineMode;
}

export interface ResourceHold {
  holdId: number;
  requestId: number;
  facilityId: number;
  resourceType: "ICU_BED" | "GENERAL_BED" | "INVENTORY";
  itemCode: string | null;
  qty: number;
  holdStatus: "HELD" | "CONSUMED" | "RELEASED" | "EXPIRED";
  expiresAt: string;
}

export interface SimulationEvent {
  id: number;
  simRunId: string;
  simClockMin: number;
  eventType: string;
  requestId: number | null;
  unitId: number | null;
  payload: Record<string, unknown>;
  createdAt: string | null;
}

export interface CityState {
  brandName: string;
  simRunId: string;
  running: boolean;
  speed: 1 | 5 | 10;
  rushHour: boolean;
  simClockMin: number;
  activeEngineMode: EngineMode;
  junctions: Junction[];
  roads: Road[];
  facilities: Facility[];
  fleetUnits: FleetUnit[];
  requests: DispatchRequest[];
  activeAssignments: ActiveAssignment[];
  resourceHolds: ResourceHold[];
  simulationEvents: SimulationEvent[];
}

export interface NearbyFacilityItem {
  facilityId: number;
  placeId?: string;
  address?: string;
  name: string;
  facilityType: FacilityType;
  zone: string;
  junctionId: number;
  lat: number;
  lng: number;
  phone: string | null;
  is24x7: boolean;
  traumaLevel: number | null;
  icuBeds: number | null;
  generalBeds: number | null;
  bloodAvailable: boolean;
  isStale: boolean;
  source?: "OVERPASS" | "CACHE" | "CITY_GRAPH" | "DEMO_FALLBACK";
  routeSource?: "OSRM" | "STRAIGHT_LINE" | "CITY_GRAPH" | "TRAFFIC_ENGINE";
  expandedSearchRadiusKm?: number;
  capabilityTier?: "TRAUMA_ER" | "ICU_HOSPITAL" | "HOSPITAL_ER" | "HOSPITAL" | "HEALTH_CENTRE";
  capacityKnown?: boolean;
  route: RouteResult;
}

export interface NearbyRealPlace {
  id: string;
  name: string;
  facilityType: FacilityType;
  lat: number;
  lng: number;
  phone: string | null;
  address: string;
  expandedSearchRadiusKm: number;
  capabilityTier: "TRAUMA_ER" | "ICU_HOSPITAL" | "HOSPITAL_ER" | "HOSPITAL" | "HEALTH_CENTRE";
  source: "OVERPASS" | "CITY_GRAPH" | "DEMO_FALLBACK";
}

export interface DispatchOutcome {
  requestId: number | null;
  assignmentId: number | null;
  duplicate: boolean;
  assigned: boolean;
  preemptedRequestId: number | null;
  linkedBloodRequestId: number | null;
  status: string;
  unitId: number | null;
  targetFacilityId: number | null;
  leg1: RouteResult | null;
  leg2: RouteResult | null;
  scorecard: ExplainableScorecard | null;
  message: string | null;
}

export interface DisqualifiedCandidate {
  facilityId: number;
  facilityName: string;
  distanceKm: number;
  reason: string;
}

export interface ExplainableScorecard {
  unitId: number;
  unitCallSign: string;
  sourceFacilityId: number | null;
  targetFacilityId: number | null;
  targetFacilityName: string | null;
  leg1Mins: number;
  leg2Mins: number;
  prepWaitMins: number;
  herdPenaltyMins: number;
  stalenessPenaltyMins: number;
  totalScoreMins: number;
  linkedBloodRequestId: number | null;
  disqualified: DisqualifiedCandidate[];
}

export interface RerouteAlert {
  requestId: number;
  assignmentId: number;
  unitId: number;
  unitCallSign: string;
  blockedRoadId: number;
  blockedRoadName: string;
  oldEtaMins: number;
  newEtaMins: number;
  oldPolyline: Position[];
  newPolyline: Position[];
  nextTurn: TurnInstruction | null;
  hospitalChanged: boolean;
  newTargetFacilityId: number | null;
  spokenMessage: string;
}

export interface TrackPayload {
  requestId: number;
  requestType: RequestType;
  priorityTier: PriorityTier;
  status: string;
  originJunctionId: number;
  destinationFacilityId: number | null;
  createdAt: string | null;
  assignedAt: string | null;
  pickupAt: string | null;
  completedAt: string | null;
  assignmentId: number | null;
  unitId: number | null;
  callSign: string | null;
  sourceFacilityId: number | null;
  targetFacilityId: number | null;
  leg1: RouteResult | null;
  leg2: RouteResult | null;
  plannedEtaMins: number | null;
  costBreakdown: CostBreakdown | null;
  workflowStatus: string | null;
  legacyStatus: string;
  requestedAt: string | null;
  lastEscalatedAt: string | null;
  acceptedAt: string | null;
  dispatchedAt: string | null;
  arrivingAt: string | null;
  arrivedAt: string | null;
  boardedAt?: string | null;
  hospitalArrivedAt?: string | null;
  cancelReason?: string | null;
  cancelledAt?: string | null;
  hospitalId: number | null;
  hospitalName: string | null;
  hospitalPhone: string | null;
  hospitalPlaceId: string | null;
  hospitalSource: "OVERPASS" | "CACHE" | "CITY_GRAPH" | null;
  hospitalLat: number | null;
  hospitalLng: number | null;
  hospitalDistanceKm: number | null;
  hospitalEtaSeconds: number | null;
  trafficSource?: TrafficSource | null;
  trafficDelaySeconds?: number | null;
  noTrafficEtaSeconds?: number | null;
  trafficLevel?: TrafficLevel | null;
  trafficSegments?: TrafficSegment[] | null;
  lastTrafficRefreshAt?: string | null;
  extendedEtaFlag?: boolean;
  simSpeedMultiplier?: number | null;
  leg2TrafficSource?: TrafficSource | null;
  leg2TrafficDelaySeconds?: number | null;
  leg2TrafficLevel?: TrafficLevel | null;
  leg2TrafficSegments?: TrafficSegment[] | null;
  ambulanceId: number | null;
  vehicleNumber: string | null;
  ambulanceType: string | null;
  driverName: string | null;
  driverPhone: string | null;
  nurseName: string | null;
  initialEtaSeconds: number | null;
  remainingEtaSeconds: number | null;
  estimatedArrivalAt: string | null;
  distanceKm: number | null;
  remainingDistanceKm: number | null;
  ambulanceLat: number | null;
  ambulanceLng: number | null;
  routeProgress: number;
  routeCoords: Position[] | null;
  clientSessionId: string | null;
  patientLat: number | null;
  patientLng: number | null;
  patientAccuracyMeters: number | null;
  patientDisplayName: string | null;
  patientContactPhone: string | null;
  patientBloodGroup: string | null;
  patientGateNote: string | null;
  paymentStatus: "PENDING" | "PAID_UPI_DEMO" | "PAID_CASH" | "COVERED_FREE" | null;
  demoFareBaseInr: number | null;
  demoFarePerKmInr: number | null;
  demoFareTotalInr: number | null;
  paymentCompletedAt: string | null;
}

export interface BenchmarkResult {
  engineMode: EngineMode;
  totalEvents: number;
  avgEtaMins: number;
  p95EtaMins: number;
  hospitalRedirects: number;
  p4OnTimePct: number;
  doubleBookings: number;
  avgNodesExplored: number;
  avgComputeMs: number;
  assignedEvents: number;
}

export interface BenchmarkReport {
  benchmarkRunId: string;
  seed: number;
  totalEvents: number;
  results: BenchmarkResult[];
}

export interface WebSocketEnvelope<T> {
  type: "state_snapshot" | "dispatch_update" | "reroute_alert" | "sim_event" | "benchmark_done";
  timestamp: string;
  data: T;
}

export interface GeocodingResult {
  displayName: string;
  lat: number;
  lng: number;
}

export interface CreateRequestInput {
  requestType: RequestType;
  priorityTier: PriorityTier;
  originJunctionId: number;
  destFacilityId?: number;
  reqAmbType?: UnitClass;
  reqBedType?: "ICU_BED" | "GENERAL_BED";
  reqItemCode?: string;
  coldChainRequired?: boolean;
  engineMode?: EngineMode;
  hospitalDeskFlow?: boolean;
  clientSessionId?: string;
  patientLat?: number;
  patientLng?: number;
  accuracyMeters?: number;
  guestSessionId?: string;
  patientDisplayName?: string;
  patientContactPhone?: string;
  patientBloodGroup?: string;
  patientGateNote?: string;
  hospital?: {
    placeId?: string;
    source: "OVERPASS" | "CACHE" | "CITY_GRAPH" | "DEMO_FALLBACK";
    name: string;
    phone?: string | null;
    lat: number;
    lng: number;
    distanceKm: number;
    etaSeconds: number;
    routeCoords?: Position[];
  };
}

export type UserRole = "PATIENT" | "HOSPITAL_DESK" | "CONTROL_ROOM";

export interface UserProfile {
  id: number;
  email: string;
  fullName: string;
  phone: string | null;
  role: UserRole;
  hospitalId: number | null;
  authProvider: "LOCAL" | "GOOGLE";
  bloodGroup: string | null;
  emergencyContactName: string | null;
  emergencyContactPhone: string | null;
  allergiesNote: string | null;
  demo: boolean;
  phoneVerified: boolean;
}

export interface AuthResponse {
  accessToken: string;
  tokenType: "Bearer";
  expiresInSeconds: number;
  user: UserProfile;
}
