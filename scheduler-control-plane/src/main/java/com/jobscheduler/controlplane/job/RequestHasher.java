package com.jobscheduler.controlplane.job;

import com.jobscheduler.common.domain.RetryPolicy;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.TreeMap;
import org.springframework.stereotype.Component;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * Identifies the content of a submission, so that an idempotency key reused for something else is detected. Field
 * order, whitespace and explicitly stated defaults make no difference.
 */
@Component
class RequestHasher {

    private final JsonMapper mapper =
            JsonMapper.builder().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS).build();

    String hash(SubmitJobRequest request, int priority, int timeoutSeconds, RetryPolicy retry) {
        TreeMap<String, Object> content = new TreeMap<>();
        content.put("name", request.name());
        content.put("type", request.type());
        // Maps are written with sorted keys at every level; tree nodes are not.
        content.put("payload", mapper.treeToValue(request.payload(), Object.class));
        content.put("priority", priority);
        content.put("runAt", String.valueOf(request.runAt()));
        content.put("delaySeconds", request.delaySeconds());
        content.put("timeoutSeconds", timeoutSeconds);
        content.put("maxAttempts", retry.maxAttempts());
        content.put("initialDelayMs", retry.initialDelayMs());
        content.put("multiplier", retry.multiplier().toPlainString());
        content.put("maxDelayMs", retry.maxDelayMs());
        content.put("concurrencyKey", request.concurrencyKey());
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(mapper.writeValueAsString(content).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("Every Java platform provides SHA-256", e);
        }
    }
}
