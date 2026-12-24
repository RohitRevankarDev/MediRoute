# MedRoute Learning Notes

These notes are for a college CS student studying AI-assisted code before placement interviews. Use them to understand and verify the implementation; be ready to explain the trade-offs and limitations in your own words.

## Backend: classes and concepts

| Class/file | What it does | CS concept and why this design |
|---|---|---|
| `MedRouteApplication` | Starts Spring Boot, scans components/configuration properties, and defines the backend `APP_NAME` constant. | Dependency injection and application composition avoid manually constructing a service graph in `main`. |
| `config/AppProperties` | Binds `app.brand-name` and `app.city-graph-path`. | Typed configuration is easier to validate and test than scattering string lookups across services. |
| `model/Enums` | Defines supported unit classes/statuses, facility/item/request/priority types, and routing engines. | Finite state spaces prevent typos that would otherwise travel through stringly typed code. |
| `model/CityGraphData` | Java records mirror the graph seed JSON: junctions, roads, facilities, capacities, supply, and fleet. | Immutable data carriers make the seed contract explicit without ORM entities. |
| `model/DispatchModels` | Records carry commands, route results, scorecards, outcomes, reroute alerts, nearby results, batch plans, and rebalance moves. | Small immutable DTOs make service boundaries explicit and keep transport data separate from SQL rows. |
| `data/OsmExtractorCli` | Downloads road features from Overpass or produces a synthetic graph; validates references before writing JSON. | A command-line ETL boundary isolates external data ingestion from request-time dispatch; straight JDK HTTP/JSON avoids a heavyweight GIS stack. |
| `data/CityDataSeeder` | Validates and transactionally seeds the database only when `junctions` is empty. | Idempotent startup work avoids duplicate seed rows; parent-first insertion respects foreign keys. |
| `router/BearingTurnUtil` | Computes haversine distance, initial bearings, and turn instructions. | Spherical geometry and angle normalization turn a node path into human-readable maneuvers. |
| `router/GraphRouterService` | Builds an immutable adjacency snapshot from SQL and finds routes using `NAIVE`, Dijkstra, or A*. Tracks route edge load for herd avoidance. | Adjacency lists plus a priority queue are efficient for sparse graphs; `AtomicReference` replaces a whole immutable snapshot without exposing partial updates. |
| `triage/TriageService` | Scores queued priorities with aging caps and allows one narrow preemption case. | A deterministic scoring function makes queue ordering explainable; explicit caps prevent lower tiers from growing without bound. |
| `logistics/LogisticsService` | Plans compatible two-stop routine supply batches and identifies idle ambulance zone-rebalancing moves. | Greedy plan selection and route-cost comparison are easier to inspect than a general optimization solver for this demo-sized workload. |
| `dispatch/DispatchService` | Creates/idempotently retrieves requests, ranks candidate unit/destination combinations, reserves capacity/inventory, handles preemption, linked blood requests, holds, and reroutes. | Transactional state changes, row locks, conditional updates, and explicit scorecards address races and make dispatch explainable without an ORM unit-of-work layer. |
| `config/CorsConfig` | Parses `CORS_ORIGINS` and configures allowed API origins/methods/headers. | A single property-backed allowlist is clearer than wildcard origins with credentials. |
| `config/WebSocketConfig` | Registers the plain WebSocket handler at `/ws/live` with the same allowed origins. | Uses the Spring WebSocket endpoint directly rather than adding a STOMP broker for simple server-to-client events. |
| `config/LiveWebSocketHandler` | Tracks sessions and broadcasts JSON envelopes, synchronizing each session's writes. | Per-session serialization prevents concurrent send races while copy-on-write storage permits safe session iteration. |
| `config/RateLimitFilter` | Applies per-IP sliding windows and returns JSON 429 responses. | A small in-memory deque is adequate for a single-instance demo; a distributed deployment would need shared rate-limit state. |
| `api/ApiController` | Maps health/state/nearby/dispatch/tracking/admin/simulation/replay/benchmark/export HTTP routes to services. | A thin controller keeps HTTP parsing and status codes out of domain logic. |
| `api/GlobalExceptionHandler` | Converts validation, bad request, missing entity, conflict, and unexpected failures into consistent JSON. | Central error mapping avoids duplicating response construction in each route and does not expose stack traces. |
| `sim/SimulationService` | Controls the paused-by-default simulation, scheduler, events, state snapshots, Chaos Mode, replay, exports, and reset. | A bounded single-thread scheduler keeps state progression predictable; reset is transactional and restores the graph seed. |
| `sim/BenchmarkService` | Runs a seeded 250-event comparison across the engines using cloned graph and capacity state, then records/broadcasts the report. | Controlled inputs and isolated mutable capacity make comparisons repeatable without consuming live dispatch capacity. |
| `GraphRouterTest` | Uses in-memory snapshots to test optimal routes, one-way/blocked roads, unreachable routes, herd avoidance, and turn classes. | Unit tests isolate algorithms from database setup and exercise observable guarantees. |
| `ConcurrencyRaceTest` | Optionally races 20 P1 requests against a fixture hospital with two ICU beds and three test ambulances. | Latches make contention simultaneous; a real MySQL run verifies row-lock behavior that mocks cannot prove. It is gated by `RUN_MYSQL_TESTS=true`. |

### Key backend ideas to explain

- The graph is sparse: each junction stores only outgoing roads. Dijkstra visits by accumulated travel cost; A* orders by accumulated cost plus a lower-bound straight-line travel-time estimate.
- A route's ETA uses `base_mins * traffic_multiplier` plus `HERD_ALPHA * activeUnitsOnEdge`. The live router snapshots those edge counts before the search. Registering/releasing route edges discourages sending every unit down the same corridor.
- Dispatch first ranks candidates from a snapshot, then rechecks state while holding rows in a transaction. A candidate that is no longer available is rolled back; the next candidate can be tried.
- `TransactionTemplate` is explicit in the service code; it does not mean every deadlock is automatically retried. The implementation has candidate fallback on stale/unavailable rows, not a generic deadlock retry loop.

## Frontend: components and concepts

| File/component | What it does | CS concept and why this design |
|---|---|---|
| `src/app/layout.tsx` | Defines global metadata, viewport, manifest, and shared CSS. | App Router layouts avoid repeating document-level setup on each route. |
| `src/app/page.tsx` (`HomePage`) | Owns workspace mode, city snapshot, socket reconnect, polling fallback, requests, route selection, and top-level errors. | A composition root keeps shared state in one parent rather than duplicating it across sibling panels. |
| `src/app/track/[id]/page.tsx` | Shows a read-only request status, destination, route, turns, and reroute alert. | A route parameter maps a stable URL to a resource; no admin callbacks are exposed from this view. |
| `components/PatientPanel.tsx` | Handles location/address selection, emergency/non-emergency filters, nearby facility cards, route preview, and request submission. | Debounced search plus `AbortController` avoids flooding the geocoder and ignoring stale results. |
| `components/ControlRoomPanel.tsx` | Presents dispatch form, live queue/feed, scorecard, resource-hold countdowns, replay slider, spoken alert, and benchmark charts. | Tabs separate workflows while props keep network calls and shared state owned by the page. |
| `components/CityMap.tsx` | Creates the MapLibre map, converts state to GeoJSON, renders roads/routes/markers, and exposes road/facility/unit interactions. | Imperative map resources are kept in refs and reconciled from React state; style reloads require rebuilding custom layers. |
| `components/MapClientWrapper.tsx` | Dynamically imports `CityMap` with server rendering disabled and a loading state. | Defers browser-only WebGL/DOM code until client runtime to avoid SSR access errors. |
| `src/lib/api.ts` | Implements typed REST calls, JSON bodies, request idempotency keys, downloads, and Photon/Nominatim lookup. | A shared API boundary centralizes URL/error handling instead of embedding fetch logic in each component. |
| `src/lib/types.ts` | Mirrors backend camelCase JSON and WebSocket DTOs in TypeScript. | Static types catch contract drift during development; they do not replace runtime validation of untrusted network data. |
| `src/lib/brand.ts` | Holds frontend `APP_NAME`, tagline, and description. | One frontend source avoids repeating brand copy among page metadata and headers. |
| `src/app/globals.css` | Styles the workspace, map overlays, responsive panels, and tracking view. | Shared design tokens/styles keep visual behavior consistent across the two modes. |
| `scripts/copy-maplibre-worker.mjs` | Copies MapLibre v6 worker modules into `public/maplibre` before dev/build. | Explicitly serving the worker avoids runtime worker URL/bundler resolution surprises. |
| `next.config.ts` | Enables React strict mode, disables the powered-by header and generated agent rules/upgrades. | Centralized framework configuration avoids patching generated output. |

## Spring Boot 4 and Jackson 3 gotchas

- This POM uses modular Spring Boot 4 starters: `spring-boot-starter-webmvc`, `spring-boot-starter-websocket`, `spring-boot-starter-jdbc`, and `spring-boot-starter-validation`; tests use `spring-boot-starter-webmvc-test` and `spring-boot-starter-jdbc-test`.
- Boot 4's Jackson 3 types are under `tools.jackson.*`; do not copy old `com.fasterxml.jackson.databind.*` imports into this project.
- SQL uses `JdbcTemplate` with `?` placeholders and `TransactionTemplate` for explicit transaction boundaries. There is no Hibernate/JPA mapping or `@Transactional` entity workflow.
- Spring Boot reads the `DB_*` values from the process environment; a local `.env` file is loaded by the provided PowerShell launch script, not by Maven itself.
- `schema.sql` runs on startup (`spring.sql.init.mode: always`); the seeder checks whether `junctions` already has rows before loading the city graph.

## MapLibre v6 and Next.js gotchas

- The map is initialized only in the browser: `MapClientWrapper` uses `dynamic(..., { ssr: false })`.
- The worker copy script ships `maplibre-gl-worker.mjs` and, when present, `maplibre-gl-shared.mjs`; `CityMap` points MapLibre to `/maplibre/maplibre-gl-worker.mjs`.
- Calling `map.setStyle()` discards custom sources and layers. Re-add them after `style.load`, then repopulate sources from the latest React snapshot.
- Keep `attributionControl` visible. Styles come from OpenFreeMap and map data uses OpenStreetMap attribution.
- A failed tile request is not an offline tile cache: the app shows a map warning while locally computed routes and backend state can still be available.

## 12 likely interview questions

1. **Dijkstra vs. A*?** Dijkstra expands by known cost `g(n)`; A* uses `g(n) + h(n)`, where this router's `h` is haversine distance divided by the graph's maximum observed speed. The lower-bound heuristic can reduce explored nodes while retaining optimal ETA.
2. **Why is the A* heuristic admissible here?** The graph maximum speed is the largest `distance_km / base_mins` observed, and road multipliers are at least 1.0; straight-line distance cannot exceed route distance. Thus the estimated remaining time does not overstate the modeled road time, assuming valid graph geometry and non-negative edge costs.
3. **What is herd avoidance?** Each active route increments edge counters; routing adds `0.35` minutes per active unit on an edge. A second unit may choose a parallel path, reducing simulated congestion concentration.
4. **How does aging and preemption work?** Scores are `P1: 1000 + 30×wait`, `P2: min(950, 400 + 15×wait)`, `P3: min(600, 150 + 8×wait)`, `P4: min(450, 50 + 4×wait)`. Preemption is narrower than general priority ordering: only a P1 emergency may take an ALS ambulance from a P3 transfer while it is still `EN_ROUTE_PICKUP`.
5. **What do `FOR UPDATE SKIP LOCKED` and lock order do?** The dispatch attempt first locks request rows, then unit rows (skipping a unit locked by another attempt), then hospital capacity, inventory, and holds in stable order. This prevents duplicate assignment and reduces circular waits; it does not make deadlocks impossible.
6. **How is a linked blood courier created?** If an assigned emergency requests blood, the service checks stock at the target. If a refrigerated stocked source is needed, it creates a child `BLOOD_STAT` with a parent request and tries to dispatch a `MED_COURIER`.
7. **What does a TTL hold protect?** A 10-minute hold reserves a bed or inventory during dispatch. Expiry/release changes only a still-`HELD` row and refunds inside the transaction, so duplicate expiry cannot refund twice; arrival marks held rows `CONSUMED`.
8. **Why an `Idempotency-Key`?** Network retries can repeat a POST. The unique `dispatch_requests.idempotency_key` lets the service return the original outcome instead of inserting a duplicate SOS.
9. **Why compare P95 and average ETA?** The mean describes typical assigned route performance; P95 exposes the slower tail. Benchmark ETA samples are successful assignments, while generated events also include events that may remain unassigned, so state the denominator when presenting results.
10. **Why not simply call Google Maps?** The demo needs controlled, reproducible routing costs, road closures, and algorithm comparisons without a paid routing dependency. OpenStreetMap-derived geometry supplies the seed graph; this is not a replacement for a production navigation provider.
11. **How would you scale to 100,000 junctions?** Keep adjacency-list routing, profile first, add spatial indexing for nearest-junction lookup, partition/precompute routes or landmarks where useful, cache versioned graph snapshots, and move rate limits/coordination to shared infrastructure. Validate traffic data and operational failover before claiming production readiness.
12. **Why JDBC instead of JPA, and what is the trade-off?** Dispatch needs visible SQL, ordered row locks, conditional updates, and explicit transaction boundaries. JDBC makes those operations clear; the trade-off is hand-written mapping and more SQL maintenance.
