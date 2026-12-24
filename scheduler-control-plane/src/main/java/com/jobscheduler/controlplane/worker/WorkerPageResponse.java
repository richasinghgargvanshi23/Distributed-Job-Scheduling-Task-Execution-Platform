package com.jobscheduler.controlplane.worker;

import java.util.List;

record WorkerPageResponse(List<WorkerResponse> items, int page, int size, long totalItems) {
}
