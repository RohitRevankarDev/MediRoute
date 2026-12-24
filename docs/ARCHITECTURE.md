# MedRoute Architecture

MedRoute uses four application layers, with provider and database integrations at the edge:

1. **Presentation:** the Next.js App Router pages and React components render Patient Mode, the Control Room, maps, tracking, and benchmark views.
2. **HTTP and live transport:** Spring MVC `ApiController` handles `/api/**`; `RateLimitFilter` limits requests; `GlobalExceptionHandler` maps errors; `LiveWebSocketHandler` publishes plain JSON at `/ws/live`.
3. **Domain services:** `DispatchService`, `GraphRouterService`, `TriageService`, `LogisticsService`, `SimulationService`, and `BenchmarkService` implement dispatch, routing, prioritization, simulation, and evaluation.
4. **Persistence and data:** `JdbcTemplate` and `TransactionTemplate` access MySQL; `CityDataSeeder` loads `backend/data/city_graph.json`; `GraphRouterService` keeps an in-memory routing snapshot for fast route queries.

## End-to-end data flow

### Patient lookup

The browser obtains a coordinate from a map click, geolocation, or address search (Photon with Nominatim fallback). The frontend calls `GET /api/nearby?lat=...&lng=...&mode=...`. `DispatchService` maps the coordinate to a junction and ranks eligible facilities using the current road graph. The JSON response contains camelCase fields and route polylines as `[lng, lat]` positions.

### Emergency dispatch

Patient Mode sends `POST /api/requests` with an `Idempotency-Key`. `ApiController` constructs a `CreateRequestCommand`; `DispatchService` selects a suitable unit and destination, then commits the assignment and resource reservation transactionally. A duplicate key returns the existing outcome. The backend broadcasts `sim_event` and `state_snapshot`; the tracking page combines those live messages with REST refreshes.

### Roadblock and targeted reroute

Control Room sends `PATCH /api/roads/{roadId}/toggle-block`. `DispatchService` updates the road and graph snapshot, finds active assignments whose path used that road, and evaluates alternatives. Successful changes emit `reroute_alert` messages containing the old/new polylines, ETA delta, next turn, and spoken message. The frontend displays the reroute and can read the caution using the browser Speech Synthesis API.

## Relational schema (11 normalized tables)

Every table uses InnoDB, `utf8mb4`, and `utf8mb4_0900_ai_ci`. IDs are primary keys unless noted. Foreign keys express the normalized relationships rather than copying facility, junction, or inventory details into requests.

| Table | Columns and relationships |
|---|---|
| `junctions` | `id`, `name`, `zone`, `lat`, `lng`; graph vertex. |
| `roads` | `id`, `from_id`, `to_id`, `name`, `road_type`, `distance_km`, `base_mins`, `traffic_multiplier`, `is_blocked`, `geometry_json`; `from_id` and `to_id` reference `junctions.id`. Geometry is JSON in `[lng, lat]` order. |
| `fleet_units` | `id`, unique `call_sign`, `unit_class`, `has_cold_chain`, `home_zone`, `current_junction_id`, `status`; `current_junction_id` references `junctions.id`. |
| `facilities` | `id`, `name`, `facility_type`, `zone`, `junction_id`, `phone`, `is_24x7`, `last_reported_at`; `junction_id` references `junctions.id`. |
| `hospital_capacity` | `facility_id` primary key and FK to `facilities.id`, `trauma_level`, `icu_beds`, `general_beds`; bed counts have non-negative checks. |
| `supply_hubs` | `facility_id` primary key and FK to `facilities.id`, `avg_prep_mins`, `has_cold_chain`. |
| `supply_inventory` | Composite primary key (`facility_id`, `item_code`), `item_category`, `qty_available`; `facility_id` references `supply_hubs.facility_id`. |
| `dispatch_requests` | Auto-increment `id`, unique `idempotency_key`, `request_type`, `priority_tier`, `origin_junction_id`, nullable `dest_facility_id`, `req_amb_type`, `req_bed_type`, `req_item_code`, `cold_chain_required`, nullable self-reference `parent_request_id`, `status`, `created_at`, nullable `assigned_at`, `pickup_at`, `completed_at`; origin/destination reference junction/facility rows. |
| `resource_holds` | Auto-increment `id`, `request_id`, `facility_id`, `resource_type`, nullable `item_code`, `qty`, `hold_status`, `expires_at`; references `dispatch_requests.id` and `facilities.id`. |
| `dispatch_assignments` | Auto-increment `id`, `request_id`, `unit_id`, nullable `source_facility_id` and `target_facility_id`, `leg1_path_json`, nullable `leg2_path_json`, `planned_eta_mins`, nullable `actual_mins`, `cost_breakdown_json`, `reroute_count`, `was_preempted`, nullable `batch_group_id`, `engine_mode`; references request, unit, and facilities. |
| `simulation_events` | Auto-increment `id`, `sim_run_id`, `sim_clock_min`, `event_type`, nullable `request_id` and `unit_id`, `payload_json`, `created_at`; optional request/unit references support event history. |

Checks constrain the class/status/type/engine fields to their supported values; `supply_inventory.qty_available`, `hospital_capacity.icu_beds`, and `general_beds` cannot be negative.

### Composite indexes

- `fleet_units(status, unit_class)` serves idle-unit searches by status and class.
- `dispatch_requests(status, priority_tier, created_at)` serves active/queued request scans and priority-ordered work.
- `roads(from_id, is_blocked)` supports outgoing-edge lookup and blocked-road filtering.
- `resource_holds(hold_status, expires_at)` supports expiring only currently held resources.
- `simulation_events(sim_run_id, sim_clock_min)` supports ordered run replay and time-window access.

The unique `fleet_units.call_sign`, `dispatch_requests.idempotency_key`, and composite `supply_inventory(facility_id, item_code)` keys are integrity constraints, not substitutes for the composite query indexes above.

## Concurrency and reliability

- `DispatchService` uses `TransactionTemplate` for request insertion and each candidate assignment attempt. If a candidate's locked state or capacity has changed, it rolls that attempt back and tries the next candidate. This explicit boundary avoids relying on `@Transactional` proxy interception for self-invoked helpers. It is a candidate retry/fallback pattern, **not** a general retry policy for MySQL deadlock exceptions.
- Dispatch locks follow `dispatch_requests` -> `fleet_units` -> `hospital_capacity` -> `supply_inventory` -> `resource_holds`, with IDs (and inventory item codes) ordered within each table. Candidate fleet rows use `SELECT ... FOR UPDATE SKIP LOCKED`; capacity, inventory, and hold rows use ordered `FOR UPDATE` locks.
- Resource availability is changed with conditional SQL updates (`icu_beds > 0`, `general_beds > 0`, or `qty_available >= ?`). Each hold transition checks `hold_status = 'HELD'` before restoring its resource; the status transition and refund share a transaction. A second release/expiry therefore cannot refund that hold again.
- Bed and inventory holds have a 10-minute `expires_at`. The simulation periodically expires stale holds; successful arrival consumes them rather than returning them to availability.
- A unique `dispatch_requests.idempotency_key` makes repeated SOS submissions return the existing request rather than create a second dispatch.
- `RateLimitFilter` has in-memory per-IP sliding windows (120 requests/minute generally and 30 `POST /api/requests`/minute); it skips `OPTIONS`, `/api/health`, and `/ws/live`. This is process-local limiting, not a distributed gateway policy.

## Real-time frontend and map

- WebSocket messages are plain JSON envelopes `{type, timestamp, data}` at `/ws/live`; there is no STOMP/SockJS. `LiveWebSocketHandler` serializes writes inside `synchronized (session)` and removes closed or failing sessions. The home page falls back to REST state/health polling when the socket is disconnected; tracking also refreshes its read-only payload periodically.
- Changing the Daylight/ Night style calls MapLibre `setStyle`, which removes custom sources/layers. `CityMap` reattaches traffic, route, and ghost-route layers on `style.load`, then repopulates their GeoJSON sources.
- `frontend/scripts/copy-maplibre-worker.mjs` copies MapLibre v6's worker modules from `node_modules/maplibre-gl/dist` into `public/maplibre`; `CityMap` sets the local worker URL.
- `MapClientWrapper` is a client component that dynamically imports `CityMap` with `ssr: false`, keeping the browser-only WebGL/DOM map out of server rendering.
- The MapLibre attribution control remains enabled. OpenFreeMap provides the styles/tiles; OpenStreetMap data attribution must remain visible.
