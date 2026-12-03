package in.achintya.gatekeeper.gateway.Service;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class ClientAddressResolver {

    private final boolean trustForwardedHeaders;

    public ClientAddressResolver(
            @Value("${gateway.client-ip.trust-forwarded-headers:false}")
            boolean trustForwardedHeaders) {
        this.trustForwardedHeaders = trustForwardedHeaders;
    }

    public String resolve(HttpServletRequest request) {
        if (trustForwardedHeaders) {
            String forwardedFor = request.getHeader("X-Forwarded-For");
            if (forwardedFor != null) {
                for (String part : forwardedFor.split(",")) {
                    String candidate = normalize(part);
                    if (!candidate.isEmpty() && !"unknown".equalsIgnoreCase(candidate)) {
                        return candidate;
                    }
                }
            }

            String realIp = normalize(request.getHeader("X-Real-IP"));
            if (!realIp.isEmpty() && !"unknown".equalsIgnoreCase(realIp)) {
                return realIp;
            }

            String cloudflareIp = normalize(request.getHeader("CF-Connecting-IP"));
            if (!cloudflareIp.isEmpty() && !"unknown".equalsIgnoreCase(cloudflareIp)) {
                return cloudflareIp;
            }
        }

        return normalize(request.getRemoteAddr());
    }

    private String normalize(String value) {
        if (value == null) {
            return "";
        }

        String candidate = value.trim();
        if (candidate.isEmpty()) {
            return "";
        }

        if (candidate.startsWith("[")) {
            int end = candidate.indexOf(']');
            return end > 0 ? candidate.substring(1, end) : candidate;
        }

        int colon = candidate.indexOf(':');
        if (colon > 0 && colon == candidate.lastIndexOf(':')) {
            return candidate.substring(0, colon);
        }

        return candidate;
    }
}