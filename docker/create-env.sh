#!/bin/sh
# Writes .env with random secrets. Does nothing if the file exists.
set -eu
cd "$(dirname "$0")/.."
if [ -e .env ]; then echo ".env exists already"; exit 0; fi
umask 077
sed -e "s|^POSTGRES_PASSWORD=.*|POSTGRES_PASSWORD=$(openssl rand -hex 24)|" \
    -e "s|^APP_DB_PASSWORD=.*|APP_DB_PASSWORD=$(openssl rand -hex 24)|" \
    -e "s|^REDIS_PASSWORD=.*|REDIS_PASSWORD=$(openssl rand -hex 24)|" \
    -e "s|^JWT_SECRET=.*|JWT_SECRET=$(openssl rand -base64 48 | tr -d '\n')|" \
    -e "s|^NEXO_ENCRYPTION_KEY=.*|NEXO_ENCRYPTION_KEY=$(openssl rand -base64 32)|" \
    -e "s|^PLATFORM_ADMIN_EMAIL=.*|PLATFORM_ADMIN_EMAIL=operator@example.com|" \
    -e "s|^PLATFORM_ADMIN_PASSWORD=.*|PLATFORM_ADMIN_PASSWORD=$(openssl rand -hex 12)|" .env.example > .env
echo "Wrote .env"
