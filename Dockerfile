# Multi-stage Dockerfile for OpsPilot public/cloud deployment (BYOK safe mode by default)
FROM maven:3.9-eclipse-temurin-21 AS builder
WORKDIR /build
COPY pom.xml .
COPY opspilot-common/pom.xml opspilot-common/
COPY opspilot-mcp-server/pom.xml opspilot-mcp-server/
COPY opspilot-sandbox/pom.xml opspilot-sandbox/
COPY opspilot-core/pom.xml opspilot-core/
COPY opspilot-eval/pom.xml opspilot-eval/
COPY opspilot-app/pom.xml opspilot-app/
COPY opspilot-common/src opspilot-common/src
COPY opspilot-mcp-server/src opspilot-mcp-server/src
COPY opspilot-sandbox/src opspilot-sandbox/src
COPY opspilot-core/src opspilot-core/src
COPY opspilot-eval/src opspilot-eval/src
COPY opspilot-app/src opspilot-app/src
RUN mvn -pl opspilot-app -am package -DskipTests -B

FROM eclipse-temurin:21-jre-alpine
WORKDIR /app
RUN addgroup -S opspilot && adduser -S opspilot -G opspilot
COPY --from=builder /build/opspilot-app/target/opspilot-app-*.jar app.jar
USER opspilot
EXPOSE 8080
ENV SPRING_PROFILES_ACTIVE=public
ENV JAVA_OPTS="-Xms256m -Xmx512m"
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/app.jar"]
