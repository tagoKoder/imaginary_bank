
# syntax=docker/dockerfile:1

########################################
# Build stage (Maven + Java 25)
########################################
FROM maven:3.9-eclipse-temurin-25 AS build

WORKDIR /workspace

# Copiar pom.xml primero para aprovechar cache
COPY pom.xml .

# Descargar dependencias desde Maven y GitHub Packages
RUN --mount=type=cache,target=/root/.m2/repository \
    --mount=type=secret,id=maven_settings,required=true \
    --mount=type=secret,id=github_packages_token,env=GITHUB_PACKAGES_TOKEN,required=true \
    mvn -s /run/secrets/maven_settings -B -DskipTests dependency:go-offline

# Copiar codigo fuente
COPY src ./src

# Compilar y generar el JAR de Identity
RUN --mount=type=cache,target=/root/.m2/repository \
    --mount=type=secret,id=maven_settings,required=true \
    --mount=type=secret,id=github_packages_token,env=GITHUB_PACKAGES_TOKEN,required=true \
    mvn -s /run/secrets/maven_settings -B -DskipTests -DskipProtos=true package

########################################
# Runtime stage
########################################
FROM eclipse-temurin:25-jre

WORKDIR /app

# Instalar gRPC health probe
ADD https://github.com/grpc-ecosystem/grpc-health-probe/releases/download/v0.4.28/grpc_health_probe-linux-amd64 /usr/local/bin/grpc_health_probe

RUN chmod +x /usr/local/bin/grpc_health_probe

# Crear usuario sin privilegios
RUN useradd -m -d /home/appuser -u 10001 appuser

ENV HOME=/home/appuser

# Copiar JAR compilado
COPY --from=build /workspace/target/*.jar /app/app.jar

# Permisos para usuario no root
USER 10001

# Puerto gRPC Identity
EXPOSE 9091

ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75 -Djava.security.egd=file:/dev/./urandom"

ENTRYPOINT ["java", "-jar", "/app/app.jar"]
