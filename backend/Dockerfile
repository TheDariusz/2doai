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
# Memory flags (DEV-65). Source: the "Revised budget (512 MB)" section of
# context/changes/prod-memory-oom/measurements.md. The 461 MB that the 512 MB Fly machine really offers
# has to hold the heap, metaspace, code cache, threads, native memory and the OS. The budget counts
# measured use. The values below that are not the heap are CEILINGS set above those budget rows, so a
# pool cannot grow without limit. They are not budget rows and are not added to the sum.
#   -Xms96m -Xmx96m -XX:+AlwaysPreTouch  fixed heap claimed at boot, so the footprint is flat from the
#                                       start (peak live heap 45 MB, which is 47 % of 96)
#   -XX:MaxMetaspaceSize=160m           first-soak peak of metaspace_used_mb, 123 (non-class 106 + class
#                                       space 19 in NMT terms; the flag caps both) x 1.25, rounded up to 8;
#                                       an OOM here exits 3
#   -XX:ReservedCodeCacheSize=48m       peak 33 plus room for first-use compilation; a full code cache
#                                       only stops the JIT and logs a warning
#   -XX:MaxDirectMemorySize=32m         measured 0; generous because a "Direct buffer memory" OOM is
#                                       thrown from Java code and bypasses ExitOnOutOfMemoryError
#   -XX:+ExitOnOutOfMemoryError         a Java OOM exits (code 3) so Fly restarts the app, never half-alive
#   -XX:NativeMemoryTracking=summary    feeds the hourly nmt_summary line (NativeMemoryReport); stays on
#                                       until the 7-day verification closes, then switching it off is a
#                                       follow-up (about 8 MB)
# -Xss and the JIT mode stay at their defaults (owner decision, 2026-12-01). glibc arenas are capped in
# fly.toml (MALLOC_ARENA_MAX). Guarded by repo-checks.yml.
ENTRYPOINT ["java", "-Xms96m", "-Xmx96m", "-XX:+AlwaysPreTouch", "-XX:MaxMetaspaceSize=160m", "-XX:ReservedCodeCacheSize=48m", "-XX:MaxDirectMemorySize=32m", "-XX:+ExitOnOutOfMemoryError", "-XX:NativeMemoryTracking=summary", "-jar", "app.jar"]
