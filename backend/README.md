# Backend

MedRoute's Spring Boot 4.1.4 backend uses Java 21, Spring JDBC (`JdbcTemplate` and `TransactionTemplate`), and MySQL. It does not use Hibernate or JPA.

## Run from the repository root

See the root [README](../README.md) for the Windows setup flow. Copy `backend\.env.example` to `backend\.env` and set your local database credentials before launching with `.\start.ps1`. The root `.\setup-db.ps1` applies `src\main\resources\schema.sql` and verifies the 11 tables.

## Run tests

From this directory, the graph tests run without MySQL:

```powershell
mvn test
```

The MySQL concurrency race test is skipped unless `RUN_MYSQL_TESTS` is `true`. Run it against a dedicated or disposable MySQL 8.4 database because it creates and removes fixture rows:

```powershell
$env:DB_URL = 'jdbc:mysql://localhost:3306/medroute?createDatabaseIfNotExist=true&allowPublicKeyRetrieval=true&useSSL=false&serverTimezone=UTC&allowMultiQueries=false'
$env:DB_USER = 'root'
$env:DB_PASS = ''
$env:RUN_MYSQL_TESTS = 'true'; mvn test -Dtest=ConcurrencyRaceTest
```

Set `DB_PASS` to the password for that test database when required. `CityDataSeeder` loads `backend\data\city_graph.json` on startup only when `junctions` is empty.
