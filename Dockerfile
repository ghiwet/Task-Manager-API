# Temurin JRE base (no compiler or JDK tools at runtime), pinned by digest (threat #48); Dependabot bumps
# tag and digest together.
FROM eclipse-temurin:25.0.5.1_2-jre@sha256:daac5882d913911e9e6a8636545b89fa774963a97a2f18f57825d288246ff15a

WORKDIR /app

# Build the jar first (./mvnw clean package). Owned by root and read-only to the app user.
COPY target/*.jar app.jar

# Run as the base image's unprivileged user (ubuntu, uid 1000, the uid Helm's securityContext sets), not
# root, under plain docker/compose too. Numeric, so Kubernetes' runAsNonRoot can verify it. No RUN steps:
# the multi-arch release builds arm64 without emulation.
USER 1000:1000

EXPOSE 8080

ENTRYPOINT ["java","-jar","app.jar"]
