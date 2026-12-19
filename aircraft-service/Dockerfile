FROM eclipse-temurin:21-jre-alpine

WORKDIR /app
VOLUME /tmp

RUN addgroup -S appgroup && adduser -S appuser -G appgroup

COPY --chown=appuser:appgroup target/*.jar /app/app.jar
USER appuser

EXPOSE 8081

ENTRYPOINT ["java", "-Xmx256m", "-jar", "/app/app.jar"]