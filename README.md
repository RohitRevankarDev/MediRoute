# MedRoute

**Every second, routed with care.**

MedRoute is a dual-mode emergency ambulance and medical-supply dispatch demo. Patient Mode finds care and submits a request; Control Room Mode operates a seeded city simulation with explainable routing, capacity holds, rerouting, replay, and benchmark tools.

## What it does

- **Patient Mode:** set a location by map pin, address search, or browser geolocation; compare road-aware emergency hospitals and non-emergency care/supply facilities; preview routes and turn instructions; request an ambulance; and follow a read-only request at `/track/[id]`.
- **Control Room Mode:** dispatch across three fleets (`ALS_AMB`, `BLS_AMB`, `MED_COURIER`); click roads to block them and observe targeted rerouting; hear the browser's spoken cabin-caution HUD; inspect the aging priority queue and TTL resource holds; create linked blood courier requests; trigger Chaos Mode; scrub the event log with the Replay Slider; and compare `NAIVE`, `DIJKSTRA`, and `ASTAR` in Algorithm Arena.

## Stack

| Area | Version or implementation |
|---|---|
| Java | 21 |
| Spring Boot | 4.1.4 |
| Persistence | Spring JDBC (`JdbcTemplate`, `TransactionTemplate`); no Hibernate/JPA |
| Database | MySQL 8.4 LTS target; InnoDB |
| JSON | Jackson 3 (`tools.jackson.*`) |
| Frontend | Next.js `^16.5.3`, React `^19.2.9`, TypeScript `^5.9.3` |
| Map | MapLibre GL `^6.23.0`, OpenFreeMap styles |
| UI and charts | Tailwind CSS `^4.3.0`, Recharts `^3.11.3`, Lucide React `^1.94.0` |

Frontend versions above are the ranges declared in `frontend/package.json`; the lockfile resolves exact packages. The backend POM manages Spring and connector versions through the Spring Boot parent.

## Windows PowerShell quick start

Requirements: Java 21 JDK, Maven, Node.js with `npm.cmd`, and MySQL 8.4. Run commands from the repository root.

1. Copy the backend environment template and edit local database settings:

   ```powershell
   Copy-Item backend\.env.example backend\.env
   notepad backend\.env
   ```

   Set `DB_URL`, `DB_USER`, and `DB_PASS` for your local MySQL. Defaults target `localhost:3306/medroute`; keep secrets out of source control.

2. Create the database and apply the schema. The script prompts for the MySQL password:

   ```powershell
   .\setup-db.ps1
   ```

3. Start the backend and frontend in separate PowerShell windows:

   ```powershell
   .\dev
   ```

   `.\dev` resolves to `dev.ps1`. It loads `backend\.env`, starts the local demo fleet, and passes the same configured demo staff credentials to the frontend demo sign-in buttons. Open `http://localhost:3000`; check backend/database health at `http://localhost:8000/api/health`. Existing MySQL request history is preserved.

   In the default `dev` profile, the demo-only staff logins are:

   | Portal | Email | Password |
   |---|---|---|
   | Hospital Desk | `desk.demo@medroute.local` | `MedRoute-Desk-Demo-2026!` |
   | Control Room | `control.demo@medroute.local` | `MedRoute-Control-Demo-2026!` |

   These are local-demo credentials, not production credentials. Demo staff are seeded only in the `dev` profile; never enable the public demo credential autofill on a production deployment.

4. Run the default, MySQL-independent tests from the repository root:

   ```powershell
   Push-Location backend
   mvn test
   Pop-Location
   ```

5. To run the MySQL concurrency race test, use a dedicated or disposable database. From `backend\`, first populate the current PowerShell process with the local `.env` values, then enable and run the test:

   ```powershell
   Get-Content .env | ForEach-Object {
       if ($_ -match '^\s*([^#=]+?)\s*=(.*)$') {
           [Environment]::SetEnvironmentVariable($matches[1].Trim(), $matches[2].Trim(), 'Process')
       }
   }
   $env:RUN_MYSQL_TESTS="true"; mvn test -Dtest=ConcurrencyRaceTest
   ```

   The test inserts temporary fixture rows and removes them after completion. Do not point it at a shared or production database.

## Live demo script (under 60 seconds)

1. In Patient Mode, click a location on the map and show the closest hospitals ranked by road ETA.
2. Submit an ambulance request and open its `/track/[id]` page.
3. Switch to Control Room, block a road used by the active route, and show the reroute line and spoken cabin caution.
4. Show the queue/scorecard and a live TTL hold; trigger Chaos Mode if time allows.
5. Open Algorithm Arena, start the seeded comparison, then show the event replay slider.

## Real places and traffic routing

Nearby care is queried from OpenStreetMap through a server-side Overpass proxy. Search expands around the selected pin through 5, 15, 35, then 75 km, stopping once enough local results are available. If Overpass is unavailable, Patient Mode uses only stored city facilities within 50 km; it does not substitute a distant city or Delhi facility. Road ETAs use the backend routing service: set `TOMTOM_API_KEY` in `backend/.env` for live traffic, otherwise the backend uses OSRM road geometry with an India time-of-day congestion profile. `DEMO_SIM_SPEED_MULTIPLIER` controls demo playback (default `12`); Hospital Desk can change an active dispatch to `1×`, `6×`, `12×`, or `25×`.

TomTom credentials stay on the backend. Traffic routing is cached for two minutes and route progress uses the configured demo multiplier; review your provider plan and request/tile quotas before enabling it outside local demos. Orbis traffic tiles remain disabled by default (`TOMTOM_TRAFFIC_TILES_ENABLED=false`) until an authorized tile request succeeds; unsupported or unauthorized tile responses disable the proxy cleanly.

## Data and map attribution

MapLibre renders street tiles and styles from OpenFreeMap, based on OpenStreetMap data; nearby facilities come from OpenStreetMap/Overpass. Keep attribution visible. City graph dispatch traffic, fleet availability, bed counts, blood inventory, and simulation outcomes remain seeded/simulated for repeatable demonstrations and benchmarks, not live hospital-capacity data.

## Troubleshooting

- **`mvn` not found:** install Apache Maven, add its `bin` directory to `PATH`, and reopen PowerShell. Confirm Java 21 with `java -version`.
- **PowerShell blocks `npm.ps1`:** use `npm.cmd` as the scripts do. If you prefer the PowerShell shim, review the security implications before changing policy; `Set-ExecutionPolicy -Scope CurrentUser RemoteSigned` is an optional machine policy change, not required by this project.
- **MySQL on port 3306 or password errors:** start MySQL, verify `backend\.env` `DB_URL`/`DB_USER`/`DB_PASS`, and check `http://localhost:8000/api/health`. `.\setup-db.ps1` asks for the MySQL CLI password separately.
- **Map tiles unavailable/offline:** the map needs network access to OpenFreeMap; address lookup uses Photon and falls back to Nominatim. There is no bundled offline tile cache. The map displays a tile warning while backend dispatch data and route calculations remain backed by the local city graph.

## Further reading

- [Architecture](docs/ARCHITECTURE.md)
- [Learning notes](docs/LEARNING_NOTES.md)
- [Resume and interview guide](docs/RESUME_AND_INTERVIEW_GUIDE.md)
- [Backend run and test notes](backend/README.md)
