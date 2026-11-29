# syntax=docker/dockerfile:1

# --- build stage ---
FROM maven:3.9-eclipse-temurin-25 AS build
WORKDIR /app
COPY pom.xml .
RUN mvn -q -e -B dependency:go-offline
COPY src ./src
RUN mvn -q -B package -DskipTests

# --- runtime stage ---
FROM eclipse-temurin:25-jre
WORKDIR /app
COPY --from=build /app/target/todoai-*.jar app.jar
EXPOSE 8080
# Memory flags — PROVISIONAL (DEV-65, context/changes/prod-memory-oom). The 461 MB the 512 MB Fly
# machine actually offers must hold heap + metaspace + code cache + threads + native + the OS; the old
# MaxRAMPercentage=70 let the heap alone reach ~320 MB and the machine froze long before that.
#   -Xmx160m                    fixed heap ceiling until measurement sizes every pool (deploy 2)
#   -XX:+ExitOnOutOfMemoryError a Java OOM exits (code 3) so Fly restarts the app, never half-alive
#   -XX:NativeMemoryTracking=summary  feeds the hourly nmt_summary log line (NativeMemoryReport)
# Guarded by repo-checks.yml: -Xmx and ExitOnOutOfMemoryError must stay.
ENTRYPOINT ["java", "-Xmx160m", "-XX:+ExitOnOutOfMemoryError", "-XX:NativeMemoryTracking=summary", "-jar", "app.jar"]
