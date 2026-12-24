# Resume and Interview Guide

## Resume bullets

Replace bracketed fields only with measurements you ran and recorded from Algorithm Arena. Do not estimate benchmark results.

- Built a dual-mode ambulance and medical-supply dispatch platform with Spring Boot 4, Java 21, Spring JDBC, MySQL, and a Next.js/MapLibre frontend.
- Implemented Dijkstra and A* routing with edge-load herd penalties; measured **[X%]** change in **[named metric]** on the seeded 250-event Algorithm Arena run.
- Designed transactional unit/capacity/inventory reservations, idempotent request creation, TTL holds, and safe pre-pickup preemption; race-test setup targets 20 concurrent requests against two ICU beds.
- Delivered live route rerouting, explainable dispatch scorecards, event replay, and patient tracking; recorded **[Y min]** P95 ETA and **[Z nodes]** average explored nodes for **[engine/run ID]**.

The race test is environment-gated; describe it as an implemented test unless you have personally run it against a dedicated MySQL instance.

## 30-second HR/recruiter pitch

“I built MedRoute, a full-stack emergency dispatch simulation. Patients can find nearby care and follow a request, while an operations room assigns three types of units, responds to road closures, and tracks capacity. I focused on explainable routing and safe concurrent reservations, then made the comparison reproducible with a seeded benchmark. It is an interview/demo project with simulated hospital data, not a live emergency service.”

## 60-second technical whiteboard pitch

“The city is a directed weighted graph loaded into an immutable in-memory snapshot. Dijkstra gives the shortest modeled travel time; A* adds a haversine lower-bound heuristic. Edge weight includes traffic and active-unit load. A request is ranked against eligible units and hospitals, then each candidate is revalidated in a `TransactionTemplate`: lock the request, lock the unit, lock capacity/inventory, and create a TTL hold and assignment with conditional updates. An idempotency key protects repeated POSTs. If a road is blocked, active assignments using it are recalculated and a JSON WebSocket reroute event updates the map, with REST polling as fallback. The benchmark clones graph/capacity state and runs the same seeded events through all engines.”

## Real setup/testing bugs I encountered

Record only issues you personally observed and fixed. Keep logs free of credentials and patient data.

| Date and environment | Observed symptom and exact error | Root cause | Fix and verification |
|---|---|---|---|
| [Date, OS, Java/Node versions] | [Paste a sanitized real error or diagnostic] | [Explain the verified cause] | [Describe the change and command/test that passed] |
| [Date, OS, Java/Node versions] | [Paste a sanitized real error or diagnostic] | [Explain the verified cause] | [Describe the change and command/test that passed] |

## Do this before your interview

- [ ] Start MySQL and the app; verify `http://localhost:8080/api/health`.
- [ ] Run Algorithm Arena for `NAIVE`, `DIJKSTRA`, and `ASTAR`; record the benchmark run ID and real displayed measurements.
- [ ] Fill the resume placeholders with values from that run and explain which events are included in each denominator.
- [ ] Capture two clean screenshots or a short GIF: patient lookup/tracking and a roadblock-triggered reroute.
- [ ] Trace one Dijkstra route by hand, summing `base_mins × traffic_multiplier` and the herd penalty.
- [ ] Trace one dispatch row-lock sequence by hand: request → unit → capacity → inventory → hold; identify each conditional update.
- [ ] Be ready to state the limits: simulated capacity/traffic, network-dependent tiles/geocoding, in-memory rate limiting, and no general deadlock retry loop.
