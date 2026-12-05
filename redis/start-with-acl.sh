#!/bin/sh
# Redis entrypoint (threat #28), shared by docker-compose, the kind cluster and the tests: writes an ACL
# config that disables the default user and gives the app's user (taskmanager-app) every command except
# the @dangerous ones, then hands over to the image's own entrypoint, which drops root to the redis
# user before starting redis-server. printf is a shell builtin, so the password never appears on a
# command line, and the file is readable only by its owner.
#
# INFO is re-allowed because Spring Boot's Redis health check runs a plain INFO; it also exposes the
# other sections (clients, keyspace), which is an accepted residual.
set -eu
: "${REDIS_PASSWORD:?REDIS_PASSWORD is required}"
umask 077
printf 'user default off\nuser taskmanager-app on >%s ~* &* +@all -@dangerous +info\n' "$REDIS_PASSWORD" > /tmp/redis.conf
# Under a container memory limit (kind), cap Redis below it: noeviction refuses writes instead of
# dropping keys, so rate-limit buckets and password-change counters are never silently reset (the app
# falls back to its local limiter / fails password changes closed) -- also when the task cache fills it,
# an accepted trade-off. No RDB snapshots there (the pod keeps no data): a BGSAVE fork's copied pages
# would count against the same limit.
if [ -n "${REDIS_MAXMEMORY:-}" ]; then
    printf 'maxmemory %s\nmaxmemory-policy noeviction\nsave ""\n' "$REDIS_MAXMEMORY" >> /tmp/redis.conf
fi
if [ "$(id -u)" = 0 ]; then
    chown redis:redis /tmp/redis.conf
fi
exec /usr/local/bin/docker-entrypoint.sh redis-server /tmp/redis.conf
