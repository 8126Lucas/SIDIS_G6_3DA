FROM eclipse-temurin:21-jdk-alpine AS builder

WORKDIR /app
COPY target/*.jar app.jar

FROM eclipse-temurin:21-jre-alpine
WORKDIR /app
VOLUME /tmp
RUN addgroup -S appgroup && adduser -S appuser -G appgroup

COPY --from=builder --chown=appuser:appgroup /app/app.jar /app/app.jar
USER appuser
EXPOSE 8091
ENTRYPOINT ["java", "-Xmx256m", "-jar", "/app/app.jar"]
