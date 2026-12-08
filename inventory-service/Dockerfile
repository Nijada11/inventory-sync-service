# Multi-stage build: stage 1 compiles with a full JDK, stage 2 only ships the JRE + the jar.
# The final image is smaller and contains no build tools or source code.
FROM eclipse-temurin:21-jdk AS build
WORKDIR /workspace
# Copy build scripts first: Docker caches this layer, so dependencies are only re-downloaded
# when the build files change, not on every code change.
COPY gradlew settings.gradle.kts build.gradle.kts ./
COPY gradle gradle
COPY inventory-service/build.gradle.kts inventory-service/
RUN ./gradlew :inventory-service:dependencies --no-daemon -q > /dev/null
COPY inventory-service/src inventory-service/src
RUN ./gradlew :inventory-service:bootJar --no-daemon -q -x test

FROM eclipse-temurin:21-jre
WORKDIR /app
# Don't run as root inside the container.
RUN useradd --system --uid 1001 app
USER app
COPY --from=build /workspace/inventory-service/build/libs/inventory-service-*.jar app.jar
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
