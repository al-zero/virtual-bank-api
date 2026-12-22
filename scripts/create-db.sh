#!/usr/bin/env bash
# Waits until SQL Server in Docker accepts logins, then creates the vbank database. Safe to run again.
set -euo pipefail
cd "$(dirname "$0")/.."
PASSWORD="${DB_PASSWORD:-Vbank_Dev_Passw0rd!}"
sqlcmd() { docker compose exec -T sqlserver /opt/mssql-tools18/bin/sqlcmd -S localhost -U sa -P "$PASSWORD" -C "$@"; }

printf "Waiting for SQL Server to start"
for _ in $(seq 1 60); do
  if sqlcmd -Q "SELECT 1" >/dev/null 2>&1; then
    sqlcmd -Q "$(cat scripts/create-db.sql)"
    printf "\nDatabase vbank is ready.\n"
    exit 0
  fi
  printf "."
  sleep 3
done
printf "\nSQL Server did not start within 3 minutes. Check it with: docker compose logs sqlserver\n" >&2
exit 1
