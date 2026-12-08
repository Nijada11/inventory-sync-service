# One Dockerfile for every service in this repo:  docker build --build-arg SERVICE=fake-3pl .
# Multi-stage build: stage 1 compiles with a full JDK, stage 2 only ships the JRE + the jar.
FROM eclipse-temurin:21-jdk AS build
ARG SERVICE
WORKDIR /workspace
# Copy build scripts first: Docker caches this layer, so dependencies are only downloaded again
# when build files change, not on every code change.
COPY gradlew settings.gradle.kts build.gradle.kts ./
COPY gradle gradle
COPY inventory-service/build.gradle.kts inventory-service/
COPY fake-3pl/build.gradle.kts fake-3pl/
RUN ./gradlew :${SERVICE}:dependencies --no-daemon -q > /dev/null
COPY ${SERVICE}/src ${SERVICE}/src
RUN ./gradlew :${SERVICE}:bootJar --no-daemon -q -x test && cp ${SERVICE}/build/libs/${SERVICE}-*.jar /workspace/app.jar

FROM eclipse-temurin:21-jre
WORKDIR /app
# Don't run as root inside the container.
RUN useradd --system --uid 1001 app
USER app
COPY --from=build /workspace/app.jar app.jar
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
