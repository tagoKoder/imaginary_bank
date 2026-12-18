
# syntax=docker/dockerfile:1

########################################
# Build stage (Maven + Java 25)
########################################
FROM maven:3.9-eclipse-temurin-25 AS build

WORKDIR /workspace

# Copiar primero pom.xml para aprovechar cache
COPY pom.xml .

# Descargar dependencias usando GitHub Packages
RUN --mount=type=cache,target=/root/.m2/repository \
    --mount=type=secret,id=maven_settings,target=/run/secrets/maven_settings,required=true \
    --mount=type=secret,id=github_packages_token,env=GITHUB_PACKAGES_TOKEN,required=true \
    mvn -s /run/secrets/maven_settings \
        -B -DskipTests dependency:go-offline

# Copiar codigo fuente
COPY src ./src

# Compilar la aplicacion
RUN --mount=type=cache,target=/root/.m2/repository \
    --mount=type=secret,id=maven_settings,target=/run/secrets/maven_settings,required=true \
    --mount=type=secret,id=github_packages_token,env=GITHUB_PACKAGES_TOKEN,required=true \
    mvn -s /run/secrets/maven_settings \
        -B -DskipTests -DskipProtos=true package

########################################
# Runtime stage
########################################
FROM eclipse-temurin:25-jre

WORKDIR /app

# gRPC health probe
ADD https://github.com/grpc-ecosystem/grpc-health-probe/releases/download/v0.4.28/grpc_health_probe-linux-amd64 /usr/local/bin/grpc_health_probe

RUN chmod +x /usr/local/bin/grpc_health_probe

# Usuario sin privilegios
RUN useradd -m -d /home/appuser -u 10001 appuser

ENV HOME=/home/appuser

USER 10001

# Copiar JAR generado
COPY --from=build /workspace/target/*.jar /app/app.jar

EXPOSE 9092

ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75 -Djava.security.egd=file:/dev/./urandom"

ENTRYPOINT ["java", "-jar", "/app/app.jar"]
