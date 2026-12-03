package in.achintya.gatekeeper.gateway.Service;

import in.achintya.gatekeeper.gateway.DTO.GatewayRoute;
import in.achintya.gatekeeper.gateway.Exception.GatewayPolicyException;
import in.achintya.gatekeeper.gateway.Model.CompiledRoute;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

@Component
public class ProxyClient {

    private static final Set<String> TRANSPORT_HEADERS = Set.of(
            "connection", "keep-alive", "proxy-authenticate",
            "proxy-authorization", "proxy-connection", "te", "trailer",
            "transfer-encoding", "upgrade", "host", "content-length", "expect"
    );

    private final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    public ResponseEntity<byte[]> forward(
            CompiledRoute compiledRoute,
            HttpServletRequest request,
            byte[] body) {

        GatewayRoute route = compiledRoute.getGatewayRoute();

        try {
            HttpHeaders outbound = new HttpHeaders();
            for (String name : Collections.list(request.getHeaderNames())) {
                outbound.put(name, Collections.list(request.getHeaders(name)));
            }
            applyHeaderRules(route, "REQUEST", outbound);

            Duration timeout = route.getResponseTimeoutMs() == null
                    ? Duration.ofSeconds(5)
                    : Duration.ofMillis(route.getResponseTimeoutMs());

            HttpRequest.BodyPublisher publisher = body.length == 0
                    ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofByteArray(body);

            HttpRequest.Builder builder = HttpRequest.newBuilder(targetUri(compiledRoute, request))
                    .timeout(timeout)
                    .method(request.getMethod(), publisher);

            outbound.forEach((name, values) ->
                    values.forEach(value -> builder.header(name, value)));

            HttpResponse<byte[]> upstream = client.send(
                    builder.build(), HttpResponse.BodyHandlers.ofByteArray());

            HttpHeaders inbound = new HttpHeaders();
            upstream.headers().map().forEach((name, values) -> {
                // HTTP/2 pseudo-headers cannot be sent as HTTP/1.1 headers.
                if (!name.startsWith(":")) {
                    inbound.put(name, new ArrayList<>(values));
                }
            });
            applyHeaderRules(route, "RESPONSE", inbound);

            int status = upstream.statusCode();
            boolean noBody = "HEAD".equals(request.getMethod())
                    || status == 204 || status == 205 || status == 304;

            return ResponseEntity.status(status)
                    .headers(inbound)
                    .body(noBody ? null : upstream.body());

        } catch (HttpTimeoutException exception) {
            throw new GatewayPolicyException(HttpStatus.GATEWAY_TIMEOUT,
                    "Target server timed out", "TARGET_TIMEOUT");
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new GatewayPolicyException(HttpStatus.SERVICE_UNAVAILABLE,
                    "Target request was interrupted", "TARGET_INTERRUPTED");
        } catch (IOException | IllegalArgumentException exception) {
            throw new GatewayPolicyException(HttpStatus.BAD_GATEWAY,
                    "Unable to forward request to target", "TARGET_ERROR");
        }
    }

    private static URI targetUri(
            CompiledRoute compiledRoute, HttpServletRequest request) {

        GatewayRoute route = compiledRoute.getGatewayRoute();
        URI base = URI.create(route.getTargetBaseUrl());

        if (base.getHost() == null || base.getRawUserInfo() != null
                || base.getRawQuery() != null || base.getRawFragment() != null
                || !("http".equalsIgnoreCase(base.getScheme())
                || "https".equalsIgnoreCase(base.getScheme()))) {
            throw new IllegalArgumentException("Invalid target base URL");
        }

        String path = request.getRequestURI();
        String sourcePrefix = compiledRoute.getSourcePathPrefix();
        String targetPrefix = route.getTargetPathPrefix();

        if (!(path.equals(sourcePrefix) || path.startsWith(sourcePrefix + "/"))
                || targetPrefix == null || !targetPrefix.startsWith("/")
                || targetPrefix.contains("?") || targetPrefix.contains("#")) {
            throw new IllegalArgumentException("Invalid route path mapping");
        }

        String suffix = path.substring(sourcePrefix.length());
        String targetPath = base.getRawPath().replaceFirst("/+$", "")
                + targetPrefix.replaceFirst("/+$", "")
                + suffix;

        if (targetPath.isEmpty()) {
            targetPath = "/";
        }

        String query = request.getQueryString();
        return URI.create(base.getScheme() + "://" + base.getRawAuthority()
                + targetPath + (query == null ? "" : "?" + query));
    }

    private static void applyHeaderRules(
            GatewayRoute route, String direction, HttpHeaders headers) {

        Set<String> blocked = new HashSet<>(TRANSPORT_HEADERS);
        for (String value : headers.getOrEmpty(HttpHeaders.CONNECTION)) {
            for (String name : value.split(",")) {
                blocked.add(name.trim().toLowerCase(Locale.ROOT));
            }
        }
        blocked.forEach(headers::remove);

        for (var rule : route.getHeaderRules()) {
            String name = rule.getHeaderName();

            if (!direction.equals(rule.getDirection())
                    || blocked.contains(name.toLowerCase(Locale.ROOT))) {
                continue;
            }

            switch (rule.getAction()) {
                case "ADD" -> headers.add(name, rule.getHeaderValue());
                case "REMOVE" -> headers.remove(name);
                default -> throw new IllegalArgumentException("Unsupported header action");
            }
        }
    }
}