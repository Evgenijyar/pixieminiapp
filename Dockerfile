FROM maven:3.9-eclipse-temurin-21-alpine AS build
WORKDIR /build
COPY pom.xml .
RUN MAVEN_OPTS="-Xmx512m" mvn -B -q dependency:go-offline
COPY src ./src
RUN MAVEN_OPTS="-Xmx512m" mvn -B -q package -DskipTests \
    && cp target/*.jar /build/app.jar

FROM eclipse-temurin:21-jre-alpine
WORKDIR /app
RUN addgroup -S app && adduser -S app -G app
COPY --from=build /build/app.jar /app/app.jar
USER app
ENV SERVER_PORT=8083 \
    SERVER_ADDRESS=0.0.0.0 \
    SERVER_CONTEXT_PATH=/miniapp \
    JAVA_OPTS="-Xms48m -Xmx192m -XX:MaxMetaspaceSize=112m"
EXPOSE 8083
HEALTHCHECK --interval=20s --timeout=5s --start-period=30s --retries=3 \
    CMD wget -qO- "http://127.0.0.1:${SERVER_PORT}${SERVER_CONTEXT_PATH}/index.html" >/dev/null 2>&1 || exit 1
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/app.jar"]
