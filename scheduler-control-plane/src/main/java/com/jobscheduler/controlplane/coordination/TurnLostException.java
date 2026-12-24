package com.jobscheduler.controlplane.coordination;

/** The lock of a housekeeping pass has expired or another instance has begun its own pass. */
public class TurnLostException extends RuntimeException {

    TurnLostException(String task) {
        super("Another instance may have taken over the task " + task);
    }
}
