# Built from the root of the repository, because it contains the Python SDK:
#   docker build -f ingest/Dockerfile .
FROM python:3.13-slim
ENV PYTHONUNBUFFERED=1 PYTHONDONTWRITEBYTECODE=1
WORKDIR /app
COPY sdks/python ./sdk
COPY ingest/pyproject.toml ./ingest/
COPY ingest/nexo_ingest ./ingest/nexo_ingest
RUN pip install --no-cache-dir ./sdk ./ingest && rm -rf ./sdk ./ingest \
    && useradd --uid 10001 --no-create-home ingest
USER 10001
ENTRYPOINT ["nexo-ingest"]
