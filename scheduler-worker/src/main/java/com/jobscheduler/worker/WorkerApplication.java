package com.jobscheduler.worker;

import com.jobscheduler.common.repository.PersistenceConfiguration;
import java.util.TimeZone;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Import;

@SpringBootApplication
@Import(PersistenceConfiguration.class)
public class WorkerApplication {

    public static void main(String[] args) {
        // The driver sends the JVM time zone to PostgreSQL, which rejects legacy names such as Asia/Calcutta.
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
        SpringApplication.run(WorkerApplication.class, args);
    }
}
