# One image recipe for every Spring Boot service. Build the jar first:
#   ./gradlew :services:<service>:bootJar
#   docker build -f deploy/docker/service.Dockerfile --build-arg SERVICE=<service> -t payguard/<service> .
# Layered extraction keeps dependencies in their own (rarely changing) image layer.
FROM eclipse-temurin:21-jre-alpine AS layers
ARG SERVICE
WORKDIR /build
COPY services/${SERVICE}/build/libs/${SERVICE}.jar app.jar
RUN java -Djarmode=tools -jar app.jar extract --layers --launcher --destination extracted

FROM eclipse-temurin:21-jre-alpine
ARG SERVICE
LABEL org.opencontainers.image.title="payguard-${SERVICE}" org.opencontainers.image.source="https://github.com/payguard/payguard"
RUN addgroup -S -g 10001 app && adduser -S -u 10001 -G app app
WORKDIR /app
COPY --from=layers /build/extracted/dependencies/ ./
COPY --from=layers /build/extracted/spring-boot-loader/ ./
COPY --from=layers /build/extracted/snapshot-dependencies/ ./
COPY --from=layers /build/extracted/application/ ./
USER 10001:10001
# Container-aware heap; fail fast on OOM so the orchestrator restarts the pod.
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=70 -XX:+ExitOnOutOfMemoryError -XX:+UseZGC -XX:+ZGenerational -Djava.security.egd=file:/dev/urandom"
EXPOSE 8080
ENTRYPOINT ["java", "org.springframework.boot.loader.launch.JarLauncher"]
