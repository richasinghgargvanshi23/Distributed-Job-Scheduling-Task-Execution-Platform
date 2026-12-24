package com.jobscheduler.controlplane.schedule;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.MeterRegistry;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

class ScheduleMetricsIT extends ScheduleTest {

    @Autowired
    private MeterRegistry metrics;

    @Test
    void countsWhatBecameOfEachFiring() throws Exception {
        double fired = firings("fired");
        double overlapped = firings("overlapped");
        double missed = firings("missed");

        UUID overlapping = created(interval("overlapPolicy", "SKIP"));
        makeDue(overlapping, 5);
        poller.poll();
        assertThat(firings("fired") - fired).isEqualTo(1);

        poller.poll();
        assertThat(firings("fired") - fired).as("not due, so nothing happened").isEqualTo(1);

        makeDue(overlapping, 4);
        poller.poll();
        assertThat(firings("overlapped") - overlapped).isEqualTo(1);

        makeDue(created(interval("name", "late", "misfirePolicy", "SKIP")), 3000);
        poller.poll();
        assertThat(firings("missed") - missed).isEqualTo(1);
        assertThat(firings("fired") - fired).isEqualTo(1);
    }

    @Test
    void severalInstancesCountAFiringOnce() throws Exception {
        double before = firings("fired");
        makeDue(created(interval()), 5);
        pollConcurrently();
        assertThat(firings("fired") - before).isEqualTo(1);
    }

    private double firings(String result) {
        return metrics.get("jobscheduler.schedule.firings").tag("result", result).counter().count();
    }
}
