# MedRoute architecture rules

- Keep the product name in one constant: `APP_NAME = "MedRoute"`; use the configured brand property where runtime display text is needed.
- Do not add Hibernate/JPA, STOMP/SockJS, login/auth walls, food/restaurant logic, paid APIs, or fake AI chatbots.
- Use snake_case for MySQL columns and camelCase for JSON API/WebSocket bodies.
- Future dispatch transactions lock rows in this order: `dispatch_requests` -> `fleet_units` -> `hospital_capacity` -> `supply_inventory` -> `resource_holds`; use ascending IDs within each table and `SELECT ... FOR UPDATE SKIP LOCKED`.
- Spring Boot 4 uses modular starters (`spring-boot-starter-webmvc`, `spring-boot-starter-websocket`, `spring-boot-starter-jdbc`, `spring-boot-starter-validation`) and Jackson 3 (`tools.jackson.*`, never `com.fasterxml.jackson.databind.*`).
