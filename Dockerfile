# ===== Stage 1: Build file .jar bang Gradle =====
FROM eclipse-temurin:17-jdk AS build
WORKDIR /app

# Copy file cau hinh Gradle truoc -> tan dung cache layer, doi code khong phai tai lai dependency
COPY gradlew settings.gradle build.gradle ./
COPY gradle ./gradle
RUN chmod +x gradlew && ./gradlew dependencies --no-daemon -q > /dev/null

COPY src ./src
RUN ./gradlew bootJar --no-daemon -q -x test

# ===== Stage 2: Image chay that, chi co JRE (nhe hon, khong chua source code) =====
FROM eclipse-temurin:17-jre
WORKDIR /app

# Khong chay bang root (bao mat)
RUN groupadd --system spring && useradd --system --gid spring spring
USER spring

COPY --from=build /app/build/libs/*-SNAPSHOT.jar app.jar

EXPOSE 8080
# MaxRAMPercentage: JVM tu tinh Heap theo gioi han RAM cua container
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75.0", "-jar", "app.jar"]
