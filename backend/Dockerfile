FROM maven:3.9-eclipse-temurin-21 AS build

WORKDIR /workspace

COPY pom.xml .

COPY src ./src

RUN mvn -B -DskipTests package


FROM eclipse-temurin:21-jre

WORKDIR /app

RUN useradd --system --uid 10001 --create-home medroute

COPY --from=build /workspace/target/medroute-backend-*.jar /app/medroute.jar

COPY --chown=10001:10001 data /app/data

USER 10001:10001

EXPOSE 8080

ENTRYPOINT ["java", "-Xms128m", "-Xmx512m", "-XX:+UseG1GC", "-jar", "/app/medroute.jar"]
