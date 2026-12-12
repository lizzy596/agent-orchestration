# URL Shortener

A small Java 21 URL shortener built with Maven, the JDK HTTP server, Jackson, and SQLite. SQLite is the durable source of truth; an in-memory cache accelerates short-code lookups. This service is designed for a single instance using a local SQLite database file.

## Requirements and run

Requirements: Java 21 and Maven 3.9+.

```sh
mvn test
mvn package
export PUBLIC_BASE_URL="http://localhost:8080"
export DATABASE_PATH="./data/urls.db"
java -jar target/url-shortener-1.0.0.jar
```

`PUBLIC_BASE_URL` is required, externally reachable, and must not end in a slash. It is never derived from the request Host header. The service creates the parent directory if needed, initializes the schema at startup, and listens on `0.0.0.0` at port 8080 by default.

## Configuration

| Environment variable | Default | Purpose |
| --- | --- | --- |
| `PUBLIC_BASE_URL` | Required | Base URL used in created short links. |
| `DATABASE_PATH` | `./data/urls.db` | SQLite database file. |
| `PORT` | `8080` | HTTP port. |
| `CACHE_CAPACITY` | `10000` | Maximum cached mappings. |
| `CACHE_TTL_SECONDS` | `300` | Cache entry lifetime. |
| `RATE_LIMIT_WINDOW_SECONDS` | `60` | Rolling window duration. |
| `RATE_LIMIT_CREATE` | `30` | Create requests per IP per window. |
| `RATE_LIMIT_REDIRECT` | `300` | Redirect requests per IP per window. |
| `RATE_LIMIT_STATS` | `60` | Stats reads per IP per window. |
| `TRUSTED_PROXIES` | Empty | Comma-separated peer IPs allowed to provide `X-Forwarded-For`. |

The service ignores forwarding headers unless the socket peer exactly matches a configured trusted proxy. Forwarded addresses should only be accepted from proxies that overwrite or safely append that header.

## API

### Create

`POST /api/v1/urls` accepts `application/json` with a required `destinationUrl` string:

```sh
curl -i -X POST http://localhost:8080/api/v1/urls \
  -H 'Content-Type: application/json' \
  -d '{"destinationUrl":"https://example.com/articles/42"}'
```

Success is `201 Created`, with `Location` and a JSON body such as:

```json
{"shortCode":"Ab3dE9xQ","shortUrl":"http://localhost:8080/Ab3dE9xQ"}
```

Only absolute HTTP(S) URLs with a valid host and no user information are accepted. Control characters and URLs longer than 2048 characters are rejected. The service never fetches the destination. Invalid input returns 400, oversized request bodies return 413, and non-JSON content types return 415.

### Redirect

`GET /{shortCode}` responds with `302 Found`, a `Location` header, and `Cache-Control: no-store` when the code exists. The click increment must commit before the redirect is sent. Unknown codes return 404. A click represents an issued redirect, not confirmation that the client loaded the destination.

### Click stats

`GET /api/v1/urls/{shortCode}/stats` returns `200 OK` and `{"shortCode":"Ab3dE9xQ","totalClicks":7}`. Counts are read directly from SQLite. Unknown codes return 404; responses are not cacheable.

API errors use `{"error":{"code":"string","message":"string"}}`. All three API routes have independent per-IP rolling limits. Requests over quota return 429 with a whole-seconds `Retry-After` header. Temporary SQLite failures return 503; they are not reported as missing codes.

`GET /metrics` exposes low-cardinality Prometheus text metrics for request counts, errors, total request latency, cache hits and misses, and rate-limit rejections by route group. Destination URLs and client IPs are not metric labels or logged.

## Persistence and operations

SQLite persists URL mappings and click counts. WAL mode, a bounded busy timeout, prepared statements, and a database uniqueness constraint are used. A bounded TTL cache holds mappings only; misses and cache failures fall back to SQLite, and missing codes are not cached. SQLite remains the source of truth.

This design targets a single service instance with local SQLite storage. Cache and rate-limit state reset on restart and are not shared across instances. Back up the database using SQLite-safe procedures. Click increments are synchronous database writes, so redirects require SQLite availability. Stats are public to anyone who knows a code; authentication, custom aliases, expiration, deletion, passwords, and user accounts are out of scope.