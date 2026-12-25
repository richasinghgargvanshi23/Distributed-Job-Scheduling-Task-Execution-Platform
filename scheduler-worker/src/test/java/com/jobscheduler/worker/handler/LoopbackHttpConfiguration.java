package com.jobscheduler.worker.handler;

import com.jobscheduler.common.payload.HttpRequestPayload;
import java.net.InetAddress;
import java.util.Set;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

/** Sends the HTTP_REQUEST jobs for example.com to a server on this computer, whose address no payload may contain. */
@TestConfiguration
public class LoopbackHttpConfiguration {

    @Bean
    @Primary
    JobHandler<HttpRequestPayload> loopbackHttpRequestHandler() {
        HttpRequestHandler handler = new HttpRequestHandler(Set.of(), InetAddress::getAllByName, address -> true);
        return (payload, context) -> handler.execute(new HttpRequestPayload(payload.method(),
                payload.url().replace("example.com", "127.0.0.1"), payload.headers(), payload.body()), context);
    }
}
