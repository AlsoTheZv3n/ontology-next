# Generates patients with Synthea and puts them into the FHIR server of the profile "medical"
FROM eclipse-temurin:21-jre-alpine
RUN apk add --no-cache python3 && adduser -D -u 1000 synthea && mkdir /data && chown synthea /data
ADD --chmod=644 https://github.com/synthetichealth/synthea/releases/download/v4.0.0/synthea-with-dependencies.jar /opt/synthea.jar
COPY load.py /opt/load.py
USER synthea
WORKDIR /data
ENTRYPOINT ["python3", "/opt/load.py"]
