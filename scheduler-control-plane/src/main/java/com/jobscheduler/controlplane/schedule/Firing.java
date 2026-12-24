package com.jobscheduler.controlplane.schedule;

/** What happened when a schedule was due. */
enum Firing {
    /** It created a job. */
    FIRED,
    /** It was too late, and its misfire policy skips such firings. */
    MISSED,
    /** An earlier job was unfinished, and its overlap policy skips such firings. */
    OVERLAPPED
}
