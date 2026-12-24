package com.jobscheduler.controlplane.deadletter;

import java.util.List;

record DeadLetterPageResponse(List<DeadLetterResponse> items, int page, int size, long totalItems) {
}
