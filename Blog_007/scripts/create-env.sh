#!/usr/bin/env bash
# Creates the two git-ignored settings files a fresh clone needs, with random passwords:
#   .env            read by Docker Compose and by the Spring services
#   web/.env.local  read by the website (shares REVALIDATE_SECRET with .env)
# Existing files are never overwritten: the databases keep the passwords they were first started with.
set -euo pipefail
cd "$(dirname "$0")/.."
umask 077
if [ -f .env ]; then
  echo ".env already exists: left as it is"
else
  r() { openssl rand -hex 16; }
  cat > .env <<VARS
POSTGRES_SUPERUSER=postgres
POSTGRES_SUPERUSER_PASSWORD=$(r)
CONTENT_DB_USER=content
CONTENT_DB_PASSWORD=$(r)
INGESTION_DB_PASSWORD=$(r)
ASSISTANT_DB_PASSWORD=$(r)
RABBITMQ_USER=pulse
RABBITMQ_PASSWORD=$(r)
REVALIDATE_SECRET=$(r)
PULSE_NEWSLETTER_SECRET=$(r)
PULSE_IP_HASH_SECRET=$(r)
ADMIN_USERNAME=admin
VARS
  echo "Created .env with random passwords"
fi
if [ -f web/.env.local ]; then
  echo "web/.env.local already exists: left as it is"
else
  secret=$(grep '^REVALIDATE_SECRET=' .env | cut -d= -f2-)
  sed "s|^REVALIDATE_SECRET=.*|REVALIDATE_SECRET=$secret|" web/.env.example > web/.env.local
  echo "Created web/.env.local"
fi
echo "Next: ./scripts/gen-jwt-keys.sh   then   ./scripts/hash-password.sh"
