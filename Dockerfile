# syntax=docker/dockerfile:1
# Builds both applications once. The last two stages are the images: control-plane and worker.

# The image contains Maven, because the wrapper script stops working if a checkout converts its line endings.
FROM maven:3.10.3-eclipse-temurin-21-alpine AS build
WORKDIR /build
# Enough for this build, and leaves memory for whatever else runs on the machine.
ENV MAVEN_OPTS=-Xmx768m
COPY . .
# The tests need Docker and run outside of this build.
RUN --mount=type=cache,id=job-scheduler-maven,target=/root/.m2 \
    mvn -B -ntp -q -DskipTests -pl scheduler-control-plane,scheduler-worker -am package
RUN for app in control-plane worker; do \
        java -Djarmode=tools -jar scheduler-$app/target/scheduler-$app-*-SNAPSHOT.jar \
            extract --layers --destination /layers/$app --application-filename app.jar || exit 1; \
    done

FROM eclipse-temurin:21.0.13.1_2-jre-alpine-3.24 AS runtime
RUN adduser -S -D -H -u 10001 app
WORKDIR /app
# The container has a memory limit, and the JVM needs room beside its heap.
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=60 -XX:+ExitOnOutOfMemoryError"
USER app
ENTRYPOINT ["java", "-jar", "app.jar"]

FROM runtime AS control-plane
COPY --from=build /layers/control-plane/dependencies/ ./
COPY --from=build /layers/control-plane/snapshot-dependencies/ ./
COPY --from=build /layers/control-plane/spring-boot-loader/ ./
COPY --from=build /layers/control-plane/application/ ./
EXPOSE 8080 8081

FROM runtime AS worker
COPY --from=build /layers/worker/dependencies/ ./
COPY --from=build /layers/worker/snapshot-dependencies/ ./
COPY --from=build /layers/worker/spring-boot-loader/ ./
COPY --from=build /layers/worker/application/ ./
EXPOSE 8082
