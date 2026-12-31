# syntax=docker/dockerfile:1.7

FROM maven:3.10.2-eclipse-temurin-27 AS build
WORKDIR /build
# Dependencies change rarely: this layer is reused as long as pom.xml stays the same
COPY pom.xml .
RUN --mount=type=cache,target=/root/.m2 mvn -B -ntp dependency:go-offline -DskipTests
COPY src ./src
RUN --mount=type=cache,target=/root/.m2 mvn -B -ntp package -Dmaven.test.skip=true \
 && java -Djarmode=tools -jar target/*.jar extract --layers --launcher --destination /layers

# The embedding model, from the revision that EmbeddingModelFiles names
FROM alpine:3.25 AS model
ARG MODEL_URL=https://huggingface.co/sentence-transformers/all-MiniLM-L6-v2/resolve/1110a243fdf4706b3f48f1d95db1a4f5529b4d41
WORKDIR /model
RUN wget -q -O model.onnx "$MODEL_URL/onnx/model.onnx" \
 && wget -q -O tokenizer.json "$MODEL_URL/tokenizer.json" \
 && printf '%s\n' \
      '6fd5d72fe4589f189f8ebc006442dbb529bb7ce38f8082112682524616046452  model.onnx' \
      'be50c3628f2bf5bb5e3a7f17b1f74611b2561a3a27eeab05e5aa30f411572037  tokenizer.json' | sha256sum -c -

# glibc is required: the native libraries of the tokenizer and of ONNX Runtime do not load on Alpine
FROM eclipse-temurin:21.0.13.1_2-jre-jammy
RUN useradd --system --uid 10001 --create-home nexo
WORKDIR /app
COPY --from=model /model /app/model
COPY --from=build /layers/dependencies/ ./
COPY --from=build /layers/spring-boot-loader/ ./
COPY --from=build /layers/snapshot-dependencies/ ./
COPY --from=build /layers/application/ ./
ENV NEXO_ML_MODEL_PATH=/app/model \
    JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=70 -XX:+ExitOnOutOfMemoryError"
USER nexo
EXPOSE 8081
HEALTHCHECK --interval=10s --timeout=5s --start-period=90s --retries=6 \
  CMD curl -fsS "http://localhost:${SERVER_PORT:-8081}/actuator/health" > /dev/null || exit 1
ENTRYPOINT ["java", "org.springframework.boot.loader.launch.JarLauncher"]
