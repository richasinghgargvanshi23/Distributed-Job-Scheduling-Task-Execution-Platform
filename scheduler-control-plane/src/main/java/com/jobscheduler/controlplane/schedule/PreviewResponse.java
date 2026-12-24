package com.jobscheduler.controlplane.schedule;

import java.time.Instant;
import java.util.List;

record PreviewResponse(List<Instant> fireTimes) {
}
