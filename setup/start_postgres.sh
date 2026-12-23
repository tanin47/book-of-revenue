#!/usr/bin/env bash
set -euo pipefail

DIR="$( cd "$( dirname "${BASH_SOURCE[0]}" )" && pwd )"

if ! docker info >/dev/null 2>&1; then
  echo "Docker isn't running. Start Docker and try again." >&2
  exit 1
fi

other="$(docker ps --filter publish=5432 --format '{{.Names}} {{.Label "com.docker.compose.project"}}' | awk '$2 != "bor-dev" { print $1 }')"
if [ -n "${other}" ]; then
  echo "Port 5432 is already used by the container: ${other}" >&2
  echo "Stop it first: docker stop ${other}" >&2
  exit 1
fi

echo "Starting Postgres. Press Ctrl+C to stop."
echo "  dev:  postgres://bor_dev_user:dev@localhost:5432/bor_dev"
echo "  test: postgres://bor_dev_user:dev@localhost:5432/bor_test"

exec docker compose -f "${DIR}/compose.dev.yaml" up
