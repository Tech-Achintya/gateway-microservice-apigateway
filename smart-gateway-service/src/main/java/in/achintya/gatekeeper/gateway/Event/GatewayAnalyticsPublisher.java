package in.achintya.gatekeeper.gateway.Event;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

@Component
public class GatewayAnalyticsPublisher {

    private static final Logger log =
            LoggerFactory.getLogger(GatewayAnalyticsPublisher.class);

    private static final String TOPIC = "gateway.request.completed.v1";

    private final KafkaTemplate<String, String> kafka;
    private final ObjectMapper mapper;
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(
            1, 1, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(10_000),
            task -> new Thread(task, "gateway-analytics"),
            new ThreadPoolExecutor.AbortPolicy());

    public GatewayAnalyticsPublisher(
            KafkaTemplate<String, String> kafka, ObjectMapper mapper) {
        this.kafka = kafka;
        this.mapper = mapper;
    }

    public void publish(RequestEvent event) {
        try {
            worker.execute(() -> send(event));
        } catch (RejectedExecutionException exception) {
            log.debug("Analytics event {} dropped because the worker is unavailable",
                    event.eventId());
        }
    }

    private void send(RequestEvent event) {
        try {
            String json = mapper.writeValueAsString(event);
            kafka.send(TOPIC, event.eventId(), json)
                    .whenComplete((result, failure) -> {
                        if (failure != null) {
                            log.warn("Kafka delivery failed for event {}", event.eventId(), failure);
                        }
                    });
        } catch (RuntimeException exception) {
            log.warn("Unable to publish event {}", event.eventId(), exception);
        }
    }

    @PreDestroy
    void shutdown() {
        worker.shutdown();
    }

    public record RequestEvent(
            String eventId,
            String correlationId,
            Long organizationId,
            String routeId,
            String method,
            String path,
            String host,
            String userAgent,
            String ipAddress,
            int status,
            String outcome,
            long durationMs,
            Instant occurredAt) {}
}