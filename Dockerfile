# syntax=docker/dockerfile:1
# bust-cache: 2026-07-27-e2e-redeploy
FROM eclipse-temurin:21-jdk-alpine AS build
WORKDIR /src
COPY gradlew settings.gradle.kts build.gradle.kts ./
COPY gradle ./gradle
COPY src ./src
RUN chmod +x gradlew && ./gradlew --no-daemon installDist -x test

FROM eclipse-temurin:21-jre-alpine
WORKDIR /app
RUN apk add --no-cache curl
COPY --from=build /src/build/install/technologist-service/ /app/
ENV PORT=8095
EXPOSE 8095
CMD ["/app/bin/technologist-service"]
