#!/usr/bin/env bash
# A primary, two replicas and three Sentinels in one container, for the tests of summer-redis:
#
#   bash .github/redis/sentinel.sh                          # redis:8, the container summer-sentinel
#   bash .github/redis/sentinel.sh valkey/valkey:9.2
#   PASSWORD=pw SENTINEL_PASSWORD=spw bash .github/redis/sentinel.sh
#   TLS=/dir/with/server.crt,server.key bash .github/redis/sentinel.sh
#   mvn -pl summer-redis -am test -Dsummer.test.redis=redis-sentinel://127.0.0.1:26390,127.0.0.1:26391,127.0.0.1:26392/mymaster
#   docker rm -f summer-sentinel
#
# The primary is on port 6390 and the replicas on 6391 and 6392. A server that is shut down starts again after 6 seconds, with what
# Sentinel last wrote into its settings, so failovers can be tried as often as wanted. Ports are the same inside and outside, because
# Sentinel tells the addresses it sees from inside.
set -euo pipefail
export MSYS_NO_PATHCONV=1
image=${1:-redis:8}
name=${NAME:-summer-sentinel}

docker rm -f "$name" >/dev/null 2>&1 || true
mounts=()
if [ -n "${TLS:-}" ]; then
  dir=$TLS
  command -v cygpath >/dev/null && dir=$(cygpath -m "$TLS")
  mounts=(-v "$dir:/tls:ro")
fi
ports=()
for p in 6390 6391 6392 26390 26391 26392; do ports+=(-p "127.0.0.1:$p:$p"); done

docker run -d --name "$name" "${ports[@]}" "${mounts[@]}" -e PASSWORD="${PASSWORD:-}" -e SENTINEL_PASSWORD="${SENTINEL_PASSWORD:-}" \
  -e TLS="${TLS:+1}" "$image" bash -c '
bin=$(command -v valkey-server || command -v redis-server)
cd /tmp
listen() {   # port
  if [ -n "$TLS" ]; then
    printf "port 0\ntls-port %s\ntls-cert-file /tls/server.crt\ntls-key-file /tls/server.key\ntls-ca-cert-file /tls/server.crt\n" "$1"
    printf "tls-auth-clients no\ntls-replication yes\n"
  else
    printf "port %s\n" "$1"
  fi
  printf "protected-mode no\nbind 0.0.0.0\n"
}
for p in 6390 6391 6392; do
  { listen $p
    printf "save \"\"\nrepl-diskless-sync yes\nrepl-diskless-sync-delay 0\nreplica-announce-ip 127.0.0.1\nreplica-announce-port %s\n" $p
    [ $p = 6390 ] || echo "replicaof 127.0.0.1 6390"
    if [ -n "$PASSWORD" ]; then printf "requirepass %s\nmasterauth %s\n" "$PASSWORD" "$PASSWORD"; fi
  } > $p.conf
  (while true; do $bin /tmp/$p.conf; sleep 6; done) &
done
sleep 1
for p in 26390 26391 26392; do
  { listen $p
    printf "sentinel monitor mymaster 127.0.0.1 6390 2\nsentinel down-after-milliseconds mymaster 1000\nsentinel failover-timeout mymaster 3000\n"
    printf "sentinel announce-ip 127.0.0.1\nsentinel announce-port %s\n" $p
    [ -n "$PASSWORD" ] && printf "sentinel auth-pass mymaster %s\n" "$PASSWORD"
    [ -n "$SENTINEL_PASSWORD" ] && printf "requirepass %s\n" "$SENTINEL_PASSWORD"
  } > $p.conf
  (while true; do $bin /tmp/$p.conf --sentinel; sleep 6; done) &
done
wait
' >/dev/null

cli() {
  docker exec "$name" sh -c 'exec $(command -v valkey-cli || command -v redis-cli) "$@"' cli ${TLS:+--tls --insecure} -p "$@" 2>/dev/null
}
for _ in $(seq 60); do
  known=$(cli 26390 ${SENTINEL_PASSWORD:+-a "$SENTINEL_PASSWORD"} --no-auth-warning sentinel master mymaster | tr '\n' ' ' || true)
  case "$known" in
    *"num-slaves 2 "*"num-other-sentinels 2 "*) echo "ready: $name ($image)"; exit 0 ;;
    *"num-other-sentinels 2 "*"num-slaves 2 "*) echo "ready: $name ($image)"; exit 0 ;;
  esac
  sleep 1
done
echo "the replicas and Sentinels did not find each other: $known" >&2
docker logs "$name" | tail -30 >&2
exit 1
