#!/usr/bin/env bash
# Loads the supplied files. Safe to run again.
# Usage: BASE_URL=https://... API_TOKEN=... scripts/load.sh   (asks for the token if it is not set)
set -euo pipefail
: "${BASE_URL:=http://localhost:8080}"
if [ -z "${API_TOKEN:-}" ]; then
  read -rsp "Admin token: " API_TOKEN; echo
fi
cd "$(dirname "$0")/../data"

send() {
  printf '%s: ' "$2"
  # The header comes from stdin so the token never shows in the process list.
  printf 'Authorization: Bearer %s\n' "$API_TOKEN" |
    curl -sS --fail-with-body --max-time 120 -H @- -H 'Content-Type: application/json' \
      --data-binary "@$2" "${BASE_URL%/}/v1/ingest/$1"
  echo
}

for page in members_page_*.json; do send members "$page"; done
send claims recent_claims.json
send members members_v2_delta.json
