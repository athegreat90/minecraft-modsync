#!/bin/sh
set -eu
if [ -n "${MODSYNC_DB_PASSWORD_FILE:-}" ]; then
  MODSYNC_DB_PASSWORD=$(cat "$MODSYNC_DB_PASSWORD_FILE")
  export MODSYNC_DB_PASSWORD
fi
# Optional single sign-on client secrets are read from files so they never appear in `docker inspect`.
if [ -n "${GOOGLE_CLIENT_SECRET_FILE:-}" ] && [ -s "$GOOGLE_CLIENT_SECRET_FILE" ]; then
  GOOGLE_CLIENT_SECRET=$(cat "$GOOGLE_CLIENT_SECRET_FILE")
  export GOOGLE_CLIENT_SECRET
fi
if [ -n "${GITHUB_CLIENT_SECRET_FILE:-}" ] && [ -s "$GITHUB_CLIENT_SECRET_FILE" ]; then
  GITHUB_CLIENT_SECRET=$(cat "$GITHUB_CLIENT_SECRET_FILE")
  export GITHUB_CLIENT_SECRET
fi
if [ -n "${MODSYNC_ANTHROPIC_API_KEY_FILE:-}" ] && [ -s "$MODSYNC_ANTHROPIC_API_KEY_FILE" ]; then
  MODSYNC_ANTHROPIC_API_KEY=$(cat "$MODSYNC_ANTHROPIC_API_KEY_FILE")
  export MODSYNC_ANTHROPIC_API_KEY
fi
if [ -n "${CURSEFORGE_API_KEY_FILE:-}" ] && [ -s "$CURSEFORGE_API_KEY_FILE" ]; then
  CURSEFORGE_API_KEY=$(cat "$CURSEFORGE_API_KEY_FILE")
  export CURSEFORGE_API_KEY
fi
# The native image ships this binary and no JVM; the JVM image has no /app/modsync-server, so it is unaffected.
if [ -x /app/modsync-server ]; then exec /app/modsync-server "$@"; fi
exec java -jar /app/server.jar "$@"
