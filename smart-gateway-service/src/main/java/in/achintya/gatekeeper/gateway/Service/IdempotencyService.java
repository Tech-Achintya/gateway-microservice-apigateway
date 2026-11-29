package in.achintya.gatekeeper.gateway.Service;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class IdempotencyService {

    private static final DefaultRedisScript<String> RESERVE =
            new DefaultRedisScript<>("""
                    local existing = redis.call('GET', KEYS[1])
                    if existing then return existing end
                    redis.call('SET', KEYS[1], ARGV[1], 'EX', ARGV[2])
                    return ARGV[1]
                    """, String.class);

    private static final DefaultRedisScript<Long> COMPLETE =
            new DefaultRedisScript<>("""
                    if redis.call('GET', KEYS[1]) ~= ARGV[1] then return 0 end
                    redis.call('SET', KEYS[1], ARGV[2], 'EX', ARGV[3])
                    return 1
                    """, Long.class);

    private final StringRedisTemplate redis;
    private final ObjectMapper mapper;

    public IdempotencyService(StringRedisTemplate redis, ObjectMapper mapper) {
        this.redis = redis;
        this.mapper = mapper;
    }

    public Claim claim(String scopedKey, String fingerprint, Duration retention) {
        String redisKey = "gateway:idem:" + scopedKey;
        String pending = mapper.writeValueAsString(
                new Entry(fingerprint, UUID.randomUUID().toString(), null));

        String current = redis.execute(
                RESERVE, List.of(redisKey), pending, ttlSeconds(retention));

        if (current == null) {
            throw new IllegalStateException("Redis returned no reservation result");
        }

        if (pending.equals(current)) {
            return new Claim(State.ACQUIRED, redisKey, pending, fingerprint, null);
        }

        Entry existing = mapper.readValue(current, Entry.class);
        if (!fingerprint.equals(existing.fingerprint())) {
            return new Claim(State.MISMATCH, redisKey, null, fingerprint, null);
        }

        if (existing.response() == null) {
            return new Claim(State.PENDING, redisKey, null, fingerprint, null);
        }

        return new Claim(State.REPLAY, redisKey, null, fingerprint, existing.response());
    }

    public boolean complete(Claim claim, SavedResponse response, Duration retention) {
        if (claim.state() != State.ACQUIRED) {
            throw new IllegalArgumentException("Only the reservation owner can complete it");
        }

        String completed = mapper.writeValueAsString(
                new Entry(claim.fingerprint(), null, response));

        Long updated = redis.execute(COMPLETE, List.of(claim.redisKey()),
                claim.pendingValue(), completed, ttlSeconds(retention));

        return Long.valueOf(1).equals(updated);
    }

    private static String ttlSeconds(Duration retention) {
        long seconds = retention.toSeconds();
        if (seconds < 1) {
            throw new IllegalArgumentException("Retention must be at least one second");
        }
        return Long.toString(seconds);
    }

    public enum State {
        ACQUIRED, PENDING, REPLAY, MISMATCH
    }

    public record Claim(State state, String redisKey, String pendingValue,
                        String fingerprint, SavedResponse response) {}

    public record Entry(String fingerprint, String reservationId, SavedResponse response) {}

    public record SavedResponse(int status, Map<String, List<String>> headers, byte[] body) {}
}