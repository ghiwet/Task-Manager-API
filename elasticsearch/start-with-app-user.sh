#!/bin/bash
# Elasticsearch entrypoint wrapper (threat #30): creates the app's file-realm user with the
# taskmanager_app role from roles.yml, then starts Elasticsearch as the image normally would. The
# file realm is reset first, so a changed ES_APP_PASSWORD takes effect on restart; the password is
# piped in (printf is a builtin), never passed on a command line.
set -euo pipefail
: "${ES_APP_PASSWORD:?ES_APP_PASSWORD is required}"
config=/usr/share/elasticsearch/config
: > "$config/users"
: > "$config/users_roles"
printf '%s\n%s\n' "$ES_APP_PASSWORD" "$ES_APP_PASSWORD" \
    | /usr/share/elasticsearch/bin/elasticsearch-users useradd taskmanager-app -r taskmanager_app >/dev/null
exec /usr/local/bin/docker-entrypoint.sh eswrapper
