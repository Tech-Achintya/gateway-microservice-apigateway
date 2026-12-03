# GateKeeper Smart Gateway

GateKeeper is a multi-tenant API gateway built with Java 21 and Spring Boot. Tenants can map public API paths to their own backends, configure traffic policies, and inspect request activity.

## Repositories

| Service | Responsibility |
| --- | --- |
| [Smart Gateway](https://github.com/Tech-Achintya/gateway-microservice-apigateway) | Matches routes, enforces traffic policies, and forwards requests. |
| [API Management](https://github.com/Tech-Achintya/api-mangement-microservice-apigateway) | Manages organizations, tenant admins, and versioned route configurations in PostgreSQL. |
| [Analytics](https://github.com/Tech-Achintya/analytics-microservice-apigateway) | Consumes Kafka request events, stores them in MongoDB, and reports traffic and latency. |

## How it works

![GateKeeper architecture showing API Management, Smart Gateway, Redis, Kafka, Analytics, and tenant backends](docs/api-gateway-architecture.png)

The diagram shows the original design with MySQL. The current API Management service uses PostgreSQL.

1. A platform admin creates an organization and assigns a tenant admin. That admin configures routes under the organization's URL prefix.
2. Smart Gateway fetches active routes from Management at startup. Kafka configuration notifications trigger a refresh without a gateway restart.
3. For each request, the gateway selects the most specific path, checks the allowed method and rate limit, and forwards the request to the configured backend.
4. The gateway publishes request events to Kafka. Analytics stores them in MongoDB and reports status codes, latency, errors, and traffic by route and region.

## Configure a route

| Tenant Admin field | Music store example |
| --- | --- |
| Route ID | `music-store-api` |
| Display name | `Octave Room API` |
| Public path pattern | `/music-store/api/**` |
| Target base URL | `https://instruments-e-commerce-gatekeeper-backend.onrender.com` |
| Target path prefix | `/api` |
| Allowed methods | `GET, POST` |
| Timeout (ms) | `15000` |
| Requests per minute | Leave blank to disable |
| Enable idempotency | Unchecked |
| Active | Checked |
| Header rules | Leave empty |

The gateway forwards `GET /music-store/api/products?limit=4` as `GET /api/products?limit=4` to the configured backend. It supports exact paths and trailing `/**` patterns. A more specific health route can take priority over the catch-all.

### Traffic policies

- **Route and method checks** return `404` for an unmatched path and `405` for a disallowed method. Upstream forwarding failures return `502`, and timeouts return `504`.
- **Rate limiting** uses Redis to track a 60-second window per tenant, route, and client IP. Requests over the limit receive `429` with `Retry-After`.
- **Header rules** add or remove headers on upstream requests or responses. The gateway also filters HTTP/2 pseudo-headers before sending the response downstream.
- **Idempotency** can replay completed keyed `POST` requests for up to 15 hours. Replay requires an authenticated gateway caller. The current public gateway configuration returns `401` when a keyed request on an enabled route lacks an authenticated principal.
- **Request tracing** uses `X-Correlation-ID` to connect responses to Analytics events. The gateway rejects request bodies larger than 1 MiB with `413`.

## Run locally

Use Java 21 and a running Management service, Kafka broker, and Redis instance. Set the following variables in your environment or in an untracked `.env` in the `smart-gateway-service` module directory.

| Variable | Purpose |
| --- | --- |
| `GATEKEEPER_MANAGEMENT_URL` | Management base URL. Defaults to `http://localhost:8081`. |
| `GATEKEEPER_GATEWAY_USERNAME`, `GATEKEEPER_GATEWAY_PASSWORD` | Gateway service account credentials. |
| `GATEKEEPER_KAFKA_SERVERS` | Kafka bootstrap servers. |
| `GATEKEEPER_KAFKA_USERNAME`, `GATEKEEPER_KAFKA_PASSWORD` | Kafka SASL credentials. |
| `GATEKEEPER_KAFKA_CA_CERT_PATH` | Kafka CA certificate location inside the runtime. |
| `GATEKEEPER_CONFIGURATION_TOPIC`, `GATEKEEPER_CONFIGURATION_GROUP` | Configuration notification topic and consumer group. |
| `GATEKEEPER_REDIS_URL` | Redis connection URL. |
| `GATEKEEPER_TRUST_FORWARDED_HEADERS` | Enable forwarded client IP headers behind a trusted reverse proxy. |

From the repository root on Windows:

```powershell
cd smart-gateway-service
.\mvnw.cmd spring-boot:run
```

On Linux or macOS, run `./mvnw spring-boot:run` from the module directory. To build the Docker image from the repository root:

```bash
docker build -t gatekeeper-smart-gateway:local ./smart-gateway-service
```

At runtime, supply the same environment variables, publish port `8080`, and mount the Kafka CA certificate if needed. The container must be able to resolve and reach Management, Kafka, Redis, and the tenant backend.

## Try the deployed example

- [Instrument store](https://instruments-e-commerce-gatekeeper-f.vercel.app/)
- [Tenant Admin dashboard](https://tenent-admin-ui.vercel.app/)

The local health endpoint checks Smart Gateway. The public music store health route also exercises forwarding to Render.

```bash
curl -i http://localhost:8080/health
curl -i https://gatekeeper-gateway.duckdns.org/music-store/api/health
```
