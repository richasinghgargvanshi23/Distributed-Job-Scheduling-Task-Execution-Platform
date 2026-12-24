ALTER TABLE dead_letters
    DROP CONSTRAINT dead_letters_resolution_check,
    ADD CONSTRAINT dead_letters_resolution_check
        CHECK (resolution IN ('REQUEUED', 'DISMISSED', 'JOB_DELETED'));
