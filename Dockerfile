# syntax=docker/dockerfile:1
# Multi-stage build usado pela pipeline (todos os módulos).
# Os Dockerfiles de cada módulo continuam a ser usados pelo docker compose.
# Uso (na raiz): docker build --build-arg MODULE=flight-service -t flight-service .

FROM maven:3.9-eclipse-temurin-21 AS build
ARG MODULE
WORKDIR /src
COPY . .
RUN --mount=type=cache,target=/root/.m2 \
    mvn -B -ntp -pl "${MODULE}" -am package -DskipTests \
 && cp "${MODULE}"/target/*.jar /app.jar

FROM eclipse-temurin:21-jre-alpine
WORKDIR /app
VOLUME /tmp
RUN addgroup -S appgroup && adduser -S appuser -G appgroup
COPY --from=build --chown=appuser:appgroup /app.jar /app/app.jar
USER appuser
ENTRYPOINT ["java", "-Xmx256m", "-jar", "/app/app.jar"]
