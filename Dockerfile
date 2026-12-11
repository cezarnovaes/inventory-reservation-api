# Imagens fixadas por digest: uma tag pode apontar para outra imagem amanhã
FROM eclipse-temurin:25-jdk@sha256:52caa0722fa695e3a66e032aaae9d3aac46662fdb8b63dfa81456050226eed75 AS build
WORKDIR /src
COPY .mvn .mvn
COPY mvnw pom.xml ./
# Com unzip o wrapper baixa o .zip, que é o arquivo do checksum em maven-wrapper.properties
RUN apt-get update && apt-get install -y --no-install-recommends unzip && rm -rf /var/lib/apt/lists/*
# Dependências primeiro: mudam pouco, então essa camada quase sempre vem do cache
RUN chmod +x mvnw && ./mvnw -q -B dependency:go-offline
COPY src src
RUN ./mvnw -q -B -DskipTests package \
    && java -Djarmode=tools -jar target/inventory-reservation-api-*.jar extract --layers --destination /layers --launcher

FROM eclipse-temurin:25-jre-alpine@sha256:69c2a26e9894016e274c880fa542956d005b3755f84db765145185e87405bd89
RUN apk upgrade --no-cache && adduser -D -H app
USER app
WORKDIR /app
COPY --from=build /layers/dependencies/ ./
COPY --from=build /layers/spring-boot-loader/ ./
COPY --from=build /layers/snapshot-dependencies/ ./
COPY --from=build /layers/application/ ./
EXPOSE 8080
HEALTHCHECK --interval=5s --timeout=3s --start-period=60s --retries=12 \
    CMD wget -qO- http://localhost:8080/actuator/health/readiness || exit 1
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "org.springframework.boot.loader.launch.JarLauncher"]
