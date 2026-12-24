package com.jobscheduler.worker.handler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.jobscheduler.common.payload.DataProcessingPayload;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class DataProcessingHandlerTest {

    private static final JobContext CONTEXT =
            new JobContext(UUID.randomUUID(), UUID.randomUUID(), 1, Duration.ofSeconds(1));

    private final DataProcessingHandler handler = new DataProcessingHandler();

    @Test
    void sameSeedGivesTheSameResult() throws Exception {
        DataProcessingHandler.Result result = handler.execute(new DataProcessingPayload(5000, 42L), CONTEXT);

        assertThat(handler.execute(new DataProcessingPayload(5000, 42L), CONTEXT)).isEqualTo(result);
        assertThat(handler.execute(new DataProcessingPayload(5000, 43L), CONTEXT).sha256())
                .isNotEqualTo(result.sha256());
    }

    @Test
    void totalsCoverEveryRecord() throws Exception {
        DataProcessingHandler.Result result = handler.execute(new DataProcessingPayload(5000, 1L), CONTEXT);

        assertThat(result.categories()).hasSize(5);
        assertThat(result.categories().stream().mapToLong(DataProcessingHandler.Category::records).sum())
                .isEqualTo(5000);
        assertThat(result.categories().stream().mapToLong(DataProcessingHandler.Category::total).sum())
                .isEqualTo(result.total()).isBetween(5000L, 50_000_000L);
    }

    @Test
    void stopsWhenInterrupted() {
        Thread.currentThread().interrupt();

        assertThatThrownBy(() -> handler.execute(new DataProcessingPayload(1_000_000, 1L), CONTEXT))
                .isInstanceOf(InterruptedException.class);
    }
}
