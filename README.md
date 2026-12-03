# GateKeeper Smart Gateway

GateKeeper is a multi-tenant API gateway built with Java 21 and Spring Boot. A tenant can map a public path to its own backend, set traffic policies, and inspect what happened to each request. This repository contains the service that receives and forwards API traffic.

## Repositories

| Service | Responsibility |
| --- | --- |
| [Smart Gateway](https://github.com/Tech-Achintya/gateway-microservice-apigateway) | Matches routes, enforces traffic policies, proxies requests, and publishes request events. |
| [API Management](https://github.com/Tech-Achintya/api-mangement-microservice-apigateway) | Manages organizations, tenant administrators, and versioned route configurations in PostgreSQL. Records administrative changes and exposes active routes to the gateway. |
| [Analytics](https://github.com/Tech-Achintya/analytics-microservice-apigateway) | Consumes request events from Kafka, stores them in MongoDB, and provides tenant-scoped reporting. |

## How it works

```mermaid
flowchart LR
    Client["Client or storefront"] --> Nginx["nginx / HTTPS"]
    Nginx --> Gateway["Smart Gateway"]
    Gateway --> Backend["Tenant backend"]
    Gateway --> Redis["Redis"]
    Admin["Tenant Admin UI"] --> Management["API Management"]
    Admin --> Analytics["Analytics"]
    Management --> Postgres["PostgreSQL"]
    Gateway -->|"Fetch active routes"| Management
    Management -->|"Configuration changes"| Kafka["Kafka"]
    Kafka -->|"Refresh notification"| Gateway
    Gateway -->|"Request events"| Kafka
    Kafka --> Analytics
    Analytics --> Mongo["MongoDB"]
```

1. A platform administrator creates a tenant and assigns a tenant administrator. The tenant admin creates and activates routes under the tenant's URL prefix.
2. At startup, the gateway authenticates to Management and fetches active routes for active organizations. Kafka configuration notifications trigger a refresh of the in-memory route table without a gateway restart.
3. When a request arrives, the gateway selects the most specific matching path, checks the HTTP method and any configured rate limit, and forwards the request to the upstream. It preserves the remaining path and query string.
4. The gateway publishes a request event with the correlation ID, route, status, duration, and outcome. The Analytics dashboard shows request counts, errors, and latency, with filters for route, status, time range, and country. Geographic breakdowns depend on GeoIP configuration.

## Route configuration

This example sends music store traffic to the deployed Render backend.

| Tenant Admin field | Example value |
| --- | --- |
| Route ID | `music-store-api` |
| Display name | `Octave Room API` |
| Public path pattern | `/music-store/api/**` |
| Target base URL | `https://instruments-e-commerce-gatekeeper-backend.onrender.com` |
| Target path prefix | `/api` |
| Allowed methods | `GET, POST` |
| Timeout (ms) | `15000` |
| Requests per minute | Leave blank for this example |
| Enable idempotency | Unchecked |
| Active | Checked |
| Header rules | Leave empty |

For example, `GET /music-store/api/products?limit=4` becomes `GET /api/products?limit=4` on the configured backend. Public patterns support exact paths and a trailing `/**`. An exact health route can override the catch-all for that path. Check an existing route's settings before adding an overlapping one.

### Traffic policies

- **Methods and timeouts** control which requests can reach the upstream and how long the gateway waits for a response. An unmatched route returns `404`, a disallowed method returns `405`, a forwarding failure returns `502`, and an upstream timeout returns `504`.
- **Rate limits** use a Redis-backed 60-second window per tenant, route, and client IP. Excess requests return `429` with `Retry-After`. The gateway uses the connection address by default and can be configured to use forwarded IP headers behind a trusted reverse proxy.
- **Header rules** add or remove headers on forwarded requests or upstream responses. A rule has a direction (`REQUEST` or `RESPONSE`), an action (`ADD` or `REMOVE`), a header name, and a value for `ADD`. Upstream HTTP/2 pseudo-headers such as `:status` are filtered before the response is sent to clients.
- **Idempotency** uses Redis to replay completed keyed `POST` requests for up to 15 hours and reject conflicting or pending duplicate requests. This requires an authenticated gateway caller. The current public gateway does not authenticate clients, so enabling the flag alone leaves keyed requests without a principal returning `401`.
- **Request bodies and tracing** are handled centrally. Bodies above 1 MiB return `413`. Responses carry an `X-Correlation-ID` that can be used to identify the corresponding analytics event.

Browser clients also need valid CORS responses from the backend and a working preflight path when their requests require one. Route-level response header rules apply to upstream responses.

## Run the gateway locally

You need Java 21, a running Management service with a gateway service account, Kafka, and Redis for Redis-backed policies. Use the companion repositories to set up Management and Analytics.

From the repository root in PowerShell:

```powershell
cd smart-gateway-service
.\mvnw.cmd spring-boot:run
```

On Linux or macOS, run `./mvnw spring-boot:run` from the same module directory. Set the environment variables below before starting, or provide them in an untracked `.env` file in that directory.

| Variable | Purpose |
| --- | --- |
| `GATEKEEPER_MANAGEMENT_URL` | Management base URL. Defaults to `http://localhost:8081`. |
| `GATEKEEPER_GATEWAY_USERNAME`, `GATEKEEPER_GATEWAY_PASSWORD` | Management credentials for the gateway service account. |
| `GATEKEEPER_KAFKA_SERVERS` | Kafka bootstrap brokers. |
| `GATEKEEPER_KAFKA_USERNAME`, `GATEKEEPER_KAFKA_PASSWORD` | Kafka credentials. The checked-in client configuration uses SASL_SSL and SCRAM-SHA-256. |
| `GATEKEEPER_KAFKA_CA_CERT_PATH` | Kafka CA certificate location as visible to the gateway runtime. |
| `GATEKEEPER_CONFIGURATION_TOPIC`, `GATEKEEPER_CONFIGURATION_GROUP` | Kafka topic and consumer group for route refresh notifications. Align the topic with Management. |
| `GATEKEEPER_REDIS_URL` | Redis connection URL for rate limiting and idempotency. |
| `GATEKEEPER_TRUST_FORWARDED_HEADERS` | Enables forwarded client IP headers. Use this only behind a trusted reverse proxy that controls those headers. |

Keep credentials in your local environment or deployment secret store.

To build and run the Docker image from the repository root:

```bash
docker build -t gatekeeper-smart-gateway:local ./smart-gateway-service
docker run --rm --name gatekeeper-smart-gateway \
  -p 127.0.0.1:8080:8080 --env-file ./smart-gateway-service/.env \
  gatekeeper-smart-gateway:local
```

When using Docker, set Management and Redis addresses that resolve from inside the container. If your Kafka CA is a file on the host, mount it read-only and set the certificate location to match the container path.

## Try the deployed example

- [Instrument store](https://instruments-e-commerce-gatekeeper-f.vercel.app/)
- [Tenant Admin dashboard](https://tenent-admin-ui.vercel.app/)

The gateway's own health endpoint and the store's proxied health endpoint check different parts of the system:

```bash
curl -i http://localhost:8080/health
curl -i https://gatekeeper-gateway.duckdns.org/music-store/api/health
```

The second request goes through the deployed gateway to the Render backend. Use the response's `X-Correlation-ID` to identify that request in Analytics.
