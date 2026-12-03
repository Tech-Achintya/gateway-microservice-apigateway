package in.achintya.gatekeeper.gateway.Service;

import in.achintya.gatekeeper.gateway.Event.GatewayAnalyticsPublisher;
import in.achintya.gatekeeper.gateway.Exception.GatewayPolicyException;
import in.achintya.gatekeeper.gateway.Model.CompiledRoute;
import in.achintya.gatekeeper.gateway.DTO.GatewayRoute;
import in.achintya.gatekeeper.gateway.DTO.ResponseDTO.GatewayErrorResponse;
import in.achintya.gatekeeper.gateway.Model.RateLimitResult;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.TimeUnit;


@Service
public class GatewayService {
    private final IdempotencyService idempotencyService;
    private final RouteRegistry routeRegistry;
    private final ObjectMapper objectMapper;
    private final RateLimitService rateLimitService;
    private static final Duration IDEMPOTENCY_RETENTION = Duration.ofHours(15);
    private final ProxyClient proxyClient;
    private final GatewayAnalyticsPublisher analyticsPublisher;
    private final ClientAddressResolver clientAddressResolver;

    public GatewayService(IdempotencyService idempotencyService,
                          RouteRegistry routeRegistry,
                          ObjectMapper objectMapper,
                          RateLimitService rateLimitService,
                          ProxyClient proxyClient,
                          GatewayAnalyticsPublisher analyticsPublisher,
                          ClientAddressResolver clientAddressResolver) {
        this.idempotencyService = idempotencyService;
        this.routeRegistry = routeRegistry;
        this.objectMapper = objectMapper;
        this.rateLimitService = rateLimitService;
        this.proxyClient = proxyClient;
        this.analyticsPublisher = analyticsPublisher;
        this.clientAddressResolver = clientAddressResolver;
    }
    private static void setAnalyticsOutcome(HttpServletRequest request, String outcome) {
        request.setAttribute("gateway.analytics.outcome", outcome);
    }
    public ResponseEntity<byte[]> handle(HttpServletRequest request) {
        long started = System.nanoTime();
        String correlationId = getCorrelationId(request);
        ResponseEntity<byte[]> response;

        try {
            response = handleRequest(request, correlationId);
        } catch (GatewayPolicyException exception) {
            request.setAttribute("gateway.analytics.outcome", exception.getOutcome());
            response = error(exception.getHttpStatus(), exception.getMessage(),
                    correlationId, null);
        } catch (RuntimeException exception) {
            request.setAttribute("gateway.analytics.outcome", "GATEWAY_INTERNAL_ERROR");
            response = error(HttpStatus.INTERNAL_SERVER_ERROR,
                    "Gateway internal error", correlationId, null);
        }

        publishAnalytics(request, correlationId, response, started);
        return response;
    }

    private void publishAnalytics(HttpServletRequest request,
                                  String correlationId,
                                  ResponseEntity<byte[]> response,
                                  long started) {
        int status = response.getStatusCode().value();
        GatewayRoute route = (GatewayRoute) request.getAttribute("gateway.analytics.route");
        String outcome = (String) request.getAttribute("gateway.analytics.outcome");

        if (outcome == null) {
            outcome = switch (status) {
                case 404 -> "ROUTE_NOT_FOUND";
                case 405 -> "METHOD_NOT_ALLOWED";
                case 413 -> "REQUEST_TOO_LARGE";
                case 429 -> "RATE_LIMITED";
                default -> status >= 500 ? "GATEWAY_ERROR" : "GATEWAY_RESPONSE";
            };
        }

        analyticsPublisher.publish(new GatewayAnalyticsPublisher.RequestEvent(
                UUID.randomUUID().toString(),
                correlationId,
                route == null ? null : route.getOrganizationId(),
                route == null ? null : route.getRouteId(),
                request.getMethod(),
                request.getRequestURI(),
                request.getServerName(),
                request.getHeader(HttpHeaders.USER_AGENT),
                clientAddressResolver.resolve(request),
                status,
                outcome,
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started),
                Instant.now()
        ));
    }
    private ResponseEntity<byte[]> handleRequest(
            HttpServletRequest request, String coorelationId) {
        long start = System.nanoTime();

        String outcome = "TARGET_ERROR";
        int statuscode = HttpStatus.INTERNAL_SERVER_ERROR.value();
        boolean rateLimited = false;
        HttpHeaders policyHeaders = new HttpHeaders();
        Optional<CompiledRoute> matchesRoute = routeRegistry.find(request.getRequestURI());
        if(!matchesRoute.isPresent()){
            outcome = "ROUTE_NOT_FOUND";
            statuscode = HttpStatus.NOT_FOUND.value();
            return error(HttpStatus.NOT_FOUND,"No active route matches ",
                    coorelationId,null);
        }
        CompiledRoute compiledRoute = matchesRoute.get();

        GatewayRoute route = compiledRoute.getGatewayRoute();
        request.setAttribute("gateway.analytics.route", route);

        if(!route.getAllowedMethods().contains(request.getMethod())){
            outcome = "METHOD_NOT_ALLOWED";
            statuscode = HttpStatus.METHOD_NOT_ALLOWED.value();
            HttpHeaders headers = new HttpHeaders();
            headers.set(HttpHeaders.ALLOW,String.join(",",route.getAllowedMethods()));

            return error(HttpStatus.METHOD_NOT_ALLOWED,"This HTTP method is not allowed on route",
                    coorelationId,headers);
        }

        //checking rate limmiting
        RateLimitResult rateLimit = rateLimitService.check(route, request.getRemoteAddr());

        policyHeaders = rateLimitHeaders(rateLimit);

        if(!rateLimit.isAllowed()) {
            rateLimited = true;
            outcome = "RATE_LIMITED";
            statuscode = HttpStatus.TOO_MANY_REQUESTS.value();

            policyHeaders.set(HttpHeaders.RETRY_AFTER,
                    String.valueOf(rateLimit.getRetryAfterSeconds()));
            return error(HttpStatus.TOO_MANY_REQUESTS,"Rate Limit Exceeded ",
                    coorelationId,policyHeaders);
        }
        // Idempotency check
        String idempotencyKey = request.getHeader("Idempotency-Key");

        boolean useIdempotency = route.isIdempotencyEnabled()
                && "POST".equals(request.getMethod())
                && idempotencyKey != null
                && !idempotencyKey.isBlank();

        byte[] body;
        try {
            body = request.getInputStream().readNBytes(1_048_577);
        } catch (IOException exception) {
            return error(HttpStatus.BAD_REQUEST, "Unable to read the request body",
                    coorelationId, policyHeaders);
        }

        if (body.length > 1_048_576) {
            return error(HttpStatus.PAYLOAD_TOO_LARGE, "Request body exceeds 1 MiB",
                    coorelationId, policyHeaders);
        }

        try {
            IdempotencyService.Claim claim = null;

            if (useIdempotency) {
                var principal = request.getUserPrincipal();
                if (principal == null) {
                    return error(HttpStatus.UNAUTHORIZED,
                            "An authenticated client is required to use an idempotency key",
                            coorelationId, policyHeaders);
                }

                claim = claimRequest(route, request, principal.getName(), idempotencyKey, body);

                switch (claim.state()) {
                    case REPLAY -> {
                        setAnalyticsOutcome(request, "IDEMPOTENCY_REPLAY");
                        return replayResponse(claim.response(), policyHeaders, coorelationId);
                    }
                    case MISMATCH -> {
                        setAnalyticsOutcome(request, "IDEMPOTENCY_MISMATCH");
                        return error(HttpStatus.CONFLICT,
                                "This idempotency key was used for a different request",
                                coorelationId, policyHeaders);
                    }
                    case PENDING -> {
                        setAnalyticsOutcome(request, "IDEMPOTENCY_PENDING");
                        return error(HttpStatus.CONFLICT,
                                "The original request is pending or its result is unknown",
                                coorelationId, policyHeaders);
                    }
                    case ACQUIRED -> {
                        // Continue to the upstream call.
                    }
                }
            }

            ResponseEntity<byte[]> upstream = proxyClient.forward(compiledRoute, request, body);

            Map<String, List<String>> responseHeaders = new LinkedHashMap<>();
            upstream.getHeaders().forEach((name, values) ->
                    responseHeaders.put(name, List.copyOf(values)));

            var result = new IdempotencyService.SavedResponse(
                    upstream.getStatusCode().value(), responseHeaders, upstream.getBody());

            if (claim != null
                    && !idempotencyService.complete(claim, result, IDEMPOTENCY_RETENTION)) {
                setAnalyticsOutcome(request, "IDEMPOTENCY_SAVE_FAILED");
                return error(HttpStatus.SERVICE_UNAVAILABLE,
                        "The target responded, but the gateway could not save the result for replay",
                        coorelationId, policyHeaders);
            }
            setAnalyticsOutcome(request, "UPSTREAM_RESPONSE");
            return replayResponse(result, policyHeaders, coorelationId);

        } catch (GatewayPolicyException exception) {
            setAnalyticsOutcome(request, exception.getOutcome());
            return error(exception.getHttpStatus(), exception.getMessage(),
                    coorelationId, policyHeaders);
        } catch (DataAccessException exception) {
            setAnalyticsOutcome(request, "POLICY_UNAVAILABLE");
            return error(HttpStatus.SERVICE_UNAVAILABLE,
                    "Idempotency storage is temporarily unavailable",
                    coorelationId, policyHeaders);
        }
    }

    String getCorrelationId(HttpServletRequest request){
         String correlationId = request.getHeader("X-Correlation-ID");

         if(correlationId==null || correlationId.trim().isEmpty()){
             return UUID.randomUUID().toString();
         }
         return correlationId;
    }

    private ResponseEntity<byte[]> error(HttpStatus status,
                                         String message,
                                         String correlationId,
                                         HttpHeaders additionalHeaders){
        GatewayErrorResponse response = new GatewayErrorResponse(status.value(),message,correlationId, LocalDateTime.now());

        HttpHeaders headers = additionalHeaders == null ? new HttpHeaders() : additionalHeaders;

        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-Correlation-ID",correlationId);


        return ResponseEntity.status(status).headers(headers)
                .body(objectMapper.writeValueAsString(response).getBytes(StandardCharsets.UTF_8));

    }
    private HttpHeaders rateLimitHeaders(RateLimitResult result) {
        HttpHeaders headers = new HttpHeaders();
        if(result.getLimit() > 0) {
            headers.set("X-Ratelimit-Limit", String.valueOf(result.getLimit()));
            headers.set("X-Ratelimit-Remaining", String.valueOf(result.getRemaining()));
        }
            return headers;
    }
    private ResponseEntity<byte[]> replayResponse(
            IdempotencyService.SavedResponse saved,
            HttpHeaders policyHeaders,
            String correlationId) {

        HttpHeaders headers = new HttpHeaders();

        saved.headers().forEach((name, values) ->
                headers.put(name, new java.util.ArrayList<>(values)));

        policyHeaders.forEach((name, values) ->
                headers.put(name, new java.util.ArrayList<>(values)));

        headers.set("X-Correlation-ID", correlationId);

        return ResponseEntity.status(saved.status())
                .headers(headers)
                .body(saved.body());
    }
    private IdempotencyService.Claim claimRequest(
            GatewayRoute route,
            HttpServletRequest request,
            String clientId,
            String idempotencyKey,
            byte[] body) {

        String scopedKey = sha256(objectMapper.writeValueAsBytes(List.of(
                route.getOrganizationId(),
                route.getRouteId(),
                clientId,
                idempotencyKey
        )));

        String fingerprint = sha256(objectMapper.writeValueAsBytes(Arrays.asList(
                request.getMethod(),
                request.getRequestURI(),
                request.getQueryString(),
                request.getContentType(),
                request.getHeader(HttpHeaders.CONTENT_ENCODING),
                request.getHeader(HttpHeaders.ACCEPT),
                sha256(body)
        )));

        return idempotencyService.claim(scopedKey, fingerprint, IDEMPOTENCY_RETENTION);
    }

    private static String sha256(byte[] input) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(input);
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
    }
}
