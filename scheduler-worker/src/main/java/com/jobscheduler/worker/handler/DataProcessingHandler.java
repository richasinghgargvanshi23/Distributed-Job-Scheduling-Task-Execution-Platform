package com.jobscheduler.worker.handler;

import com.jobscheduler.common.payload.DataProcessingPayload;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.SplittableRandom;
import java.util.stream.IntStream;
import org.springframework.stereotype.Component;

/**
 * CPU-bound work: generates sales records, totals them by category and computes a checksum over all of them. The same
 * seed always gives the same result, so that results can be compared between workers and attempts.
 */
@Component
class DataProcessingHandler implements JobHandler<DataProcessingPayload> {

    private static final int CATEGORIES = 5;
    private static final int MAX_AMOUNT = 10_000;
    private static final int INTERRUPT_CHECK_INTERVAL = 1024;

    record Category(int category, long records, long total) {
    }

    record Result(int records, long total, List<Category> categories, String sha256) {
    }

    @Override
    public Result execute(DataProcessingPayload payload, JobContext context) throws Exception {
        SplittableRandom random = new SplittableRandom(payload.seed());
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        ByteBuffer buffer = ByteBuffer.allocate(2 * Integer.BYTES);
        long[] counts = new long[CATEGORIES];
        long[] totals = new long[CATEGORIES];
        for (int i = 0; i < payload.records(); i++) {
            if (i % INTERRUPT_CHECK_INTERVAL == 0 && Thread.interrupted()) {
                throw new InterruptedException();
            }
            int category = random.nextInt(CATEGORIES);
            int amount = random.nextInt(1, MAX_AMOUNT + 1);
            counts[category]++;
            totals[category] += amount;
            digest.update(buffer.clear().putInt(category).putInt(amount).array());
        }
        List<Category> categories = IntStream.range(0, CATEGORIES)
                .mapToObj(category -> new Category(category, counts[category], totals[category])).toList();
        return new Result(payload.records(), IntStream.range(0, CATEGORIES).mapToLong(i -> totals[i]).sum(),
                categories, HexFormat.of().formatHex(digest.digest()));
    }
}
