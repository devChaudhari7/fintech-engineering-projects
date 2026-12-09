# syntax=docker/dockerfile:1
#
# Multi-stage image for the payments services. Build it from the repository root, because the Maven
# build needs Project 1 (p01-ledger-core) as well:
#
#   docker build -f p02-payments-api/Dockerfile --target payments-service  -t payments-service:local  .
#   docker build -f p02-payments-api/Dockerfile --target core-banking-fake -t core-banking-fake:local .
#
# WHY multi-stage: the JDK, Maven, the sources and the ~200 MB local Maven repository are needed to BUILD
# the jar, not to RUN it. Only the last stage becomes the image, so none of that ships: a smaller image
# to push and pull, and fewer packages an attacker could use.
#
# WHY "tag@sha256:digest" for the base images: a tag such as 21-jre is moved to a new build every few
# weeks, so the same Dockerfile could produce a different image tomorrow. The digest pins the exact bytes;
# the tag next to it says, for a human, which version that is. Updating the base is a deliberate change.

# ---------- Stage 1: build the jars with the full JDK and Maven ----------
FROM maven:3.10.2-eclipse-temurin-21-resolute@sha256:cb4a3b073836d89b4d9d5589abac7d3d4bf1fc68fb748a8aae5c5b31ae877f9c AS build
WORKDIR /src/p02-payments-api

# The POMs first, on their own: dependencies change far less often than code, so this download layer
# stays cached and a code-only change does not fetch the internet again.
COPY p01-ledger-core/pom.xml                    /src/p01-ledger-core/pom.xml
COPY p02-payments-api/pom.xml                   ./pom.xml
COPY p02-payments-api/core-banking-fake/pom.xml ./core-banking-fake/pom.xml
COPY p02-payments-api/payments-service/pom.xml  ./payments-service/pom.xml
# ledger-core is built in this same reactor, not downloaded, so it is left out of the download list.
RUN mvn -B -ntp -q dependency:go-offline -DexcludeGroupIds=com.example

# Then the code. -Dmaven.test.skip=true: the tests run in the pipeline's verify job, on real PostgreSQL and
# Kafka; running them here would need Docker inside Docker.
COPY p01-ledger-core/src                    /src/p01-ledger-core/src
COPY p02-payments-api/core-banking-fake/src ./core-banking-fake/src
COPY p02-payments-api/payments-service/src  ./payments-service/src
RUN mvn -B -ntp -q -Dmaven.test.skip=true package

# ---------- The payments-service jar, on its own ----------
# A local build (and Compose) takes it from the build stage above. The pipeline replaces this whole stage
# with the jar its verify job built and tested:
#   docker build --build-context payments-service-jar=<folder holding payments-service.jar> ...
# When a build context and a stage have the same name, the context wins; nothing then needs the build
# stage, so it does not run. Two reasons: the image holds exactly the jar that passed the tests (build
# once, promote the same artifact), and the pipeline's image job downloads nothing from Maven Central,
# which rate-limits GitHub's shared runners (HTTP 429 in the dependency download above, 2026-12-09).
FROM scratch AS payments-service-jar
COPY --from=build /src/p02-payments-api/payments-service/target/payments-service.jar /payments-service.jar

# ---------- Stage 2: the runtime base, shared by both services ----------
FROM eclipse-temurin:21.0.13.1_2-jre-resolute@sha256:894c3a4a5504a844f6b51d2c6c4b15cff27b5a87641cb8d2d89c810a82782be2 AS runtime
# A security patch the base image does not contain yet. Ubuntu fixed CVE-2026-136270 (glibc, HIGH) in
# 2.43-2ubuntu2.8 after this base image was built (2026-12-02, still the newest build on 2026-12-09); the
# CI image scan found it. Exact versions rather than "apt-get upgrade": the image content is explicit, and
# Docker's layer cache cannot quietly keep an older result. Ubuntu keeps only the newest version in its
# archive, so this line fails once a newer glibc is published: that is the moment to move the base image
# digest above to a newer build and delete this RUN.
RUN apt-get update \
 && apt-get install -y --no-install-recommends \
      libc6=2.43-2ubuntu2.8 libc-bin=2.43-2ubuntu2.8 \
      libc-gconv-modules-extra=2.43-2ubuntu2.8 locales=2.43-2ubuntu2.8 \
 && rm -rf /var/lib/apt/lists/*
# Never run as root: if someone breaks into the process, they get an account that owns nothing.
# A fixed numeric id lets Kubernetes check "runAsNonRoot" without looking inside the image.
RUN groupadd --system --gid 10001 app \
 && useradd --system --uid 10001 --gid 10001 --no-create-home --shell /usr/sbin/nologin app
WORKDIR /app
USER 10001:10001
# The JVM reads the container's memory limit and the heap may use 60 % of it. WHY not the usual 75 %:
# measured under load, the payments service needs about 300 MiB OUTSIDE the heap (189 MiB metaspace and
# code cache, plus 59 threads, GC bookkeeping and native buffers), while its live heap after a GC is only
# 48 MiB. In a 1 GiB container, 75 % would allow 768 MiB of heap + ~300 MiB = more than the limit, and
# the kernel kills the container (OOMKilled). 60 % leaves ~400 MiB.
# ExitOnOutOfMemoryError: a JVM out of memory is in an unknown state, so it stops and the platform
# restarts it, rather than limping on. Exec form: java is PID 1 and gets SIGTERM directly, so Spring's
# graceful shutdown runs.
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=60", "-XX:+ExitOnOutOfMemoryError", "-jar", "/app/app.jar"]

# ---------- Final stage: the fake core banking system (a test double, used by Compose and kind) ----------
FROM runtime AS core-banking-fake
# Copied as root-owned and read-only for the app user: the process cannot replace its own code.
COPY --from=build /src/p02-payments-api/core-banking-fake/target/core-banking-fake.jar /app/app.jar
EXPOSE 8099
HEALTHCHECK --interval=10s --timeout=3s --start-period=60s --retries=3 \
  CMD curl -fsS -o /dev/null http://localhost:8099/actuator/health || exit 1

# ---------- Final stage: the payments service (last, so it is the default target) ----------
FROM runtime AS payments-service
COPY --from=payments-service-jar /payments-service.jar /app/app.jar
# 8080: the API. 9091: Actuator (health, metrics) on its own port and threads.
EXPOSE 8080 9091
# Docker's own health status (docker ps, Compose "service_healthy"). It asks the readiness group on the
# management port: that port has its own threads, so it still answers when the API threads are all busy.
# Kubernetes ignores HEALTHCHECK and uses the probes in the Deployment instead.
HEALTHCHECK --interval=10s --timeout=3s --start-period=90s --retries=3 \
  CMD curl -fsS -o /dev/null http://localhost:9091/actuator/health/readiness || exit 1
