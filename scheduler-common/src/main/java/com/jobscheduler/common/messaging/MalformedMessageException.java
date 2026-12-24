package com.jobscheduler.common.messaging;

/** A message that does not name a job and a dispatch, and so can never be processed. */
public class MalformedMessageException extends Exception {

    private static final long serialVersionUID = 1L;

    MalformedMessageException(String message, Throwable cause) {
        super(message, cause);
    }
}
