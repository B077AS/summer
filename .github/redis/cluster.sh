#!/usr/bin/env bash
# A Redis Cluster of three primaries and three replicas in one container, for the tests of summer-redis:
#
#   bash .github/redis/cluster.sh                          # redis:8, the container summer-cluster
#   bash .github/redis/cluster.sh valkey/valkey:9.2
#   PASSWORD=pw bash .github/redis/cluster.sh
#   TLS=/dir/with/server.crt,server.key bash .github/redis/cluster.sh
#   NODE_TIMEOUT=15000 bash .github/redis/cluster.sh       # as long as Redis waits by default; here 2000
#   mvn -pl summer-redis -am test -Dsummer.test.redis=redis-cluster://127.0.0.1:7001,127.0.0.1:7002,127.0.0.1:7003
#   docker rm -f summer-cluster
#
# The servers are on the ports 7001 to 7006, primaries first. One that is shut down starts again after 6 seconds, with what the
# Cluster wrote into its settings, so failovers can be tried as often as wanted. Ports are the same inside and outside, because a
# Cluster tells clients the addresses it was given.
set -euo pipefail
export MSYS_NO_PATHCONV=1
image=${1:-redis:8}
name=${NAME:-summer-cluster}

docker rm -f "$name" >/dev/null 2>&1 || true
mounts=()
if [ -n "${TLS:-}" ]; then
  dir=$TLS
  command -v cygpath >/dev/null && dir=$(cygpath -m "$TLS")
  mounts=(-v "$dir:/tls:ro")
fi
ports=()
for p in 7001 7002 7003 7004 7005 7006; do ports+=(-p "127.0.0.1:$p:$p"); done

docker run -d --name "$name" "${ports[@]}" "${mounts[@]}" -e PASSWORD="${PASSWORD:-}" -e TLS="${TLS:+1}" \
  -e NODE_TIMEOUT="${NODE_TIMEOUT:-2000}" "$image" bash -c '
bin=$(command -v valkey-server || command -v redis-server)
cd /tmp
# newer servers want the word of who starts them that the bus between them, not published here, needs no certificates
guard=$(grep -q cluster-bus-port-protected-mode "$bin" && [ -z "$TLS" ] && echo "cluster-bus-port-protected-mode no" || true)
for p in 7001 7002 7003 7004 7005 7006; do
  mkdir $p
  { if [ -n "$TLS" ]; then
      printf "port 0\ntls-port %s\ntls-cert-file /tls/server.crt\ntls-key-file /tls/server.key\ntls-ca-cert-file /tls/server.crt\n" $p
      printf "tls-auth-clients no\ntls-replication yes\ntls-cluster yes\n"
    else
      printf "port %s\n" $p
    fi
    printf "protected-mode no\nbind 0.0.0.0\nsave \"\"\nrepl-diskless-sync yes\nrepl-diskless-sync-delay 0\n"
    printf "cluster-enabled yes\ncluster-node-timeout %s\ncluster-announce-ip 127.0.0.1\ndir /tmp/%s\n" "$NODE_TIMEOUT" $p
    printf "enable-debug-command yes\n"       # the tests make a server sleep; the ports are open to this machine only
    echo "$guard"
    if [ -n "$PASSWORD" ]; then printf "requirepass %s\nmasterauth %s\n" "$PASSWORD" "$PASSWORD"; fi
  } > $p.conf
  (while true; do $bin /tmp/$p.conf; sleep 6; done) &
done
wait
' >/dev/null

cli() {
  docker exec "$name" sh -c 'exec $(command -v valkey-cli || command -v redis-cli) "$@"' cli ${TLS:+--tls --insecure} \
    ${PASSWORD:+-a "$PASSWORD"} --no-auth-warning "$@"
}
for _ in $(seq 30); do
  [ "$(cli -p 7006 ping 2>/dev/null || true)" = PONG ] && break
  sleep 1
done
cli --cluster create 127.0.0.1:7001 127.0.0.1:7002 127.0.0.1:7003 127.0.0.1:7004 127.0.0.1:7005 127.0.0.1:7006 \
  --cluster-replicas 1 --cluster-yes >/dev/null
for _ in $(seq 60); do
  state=$(cli -p 7001 cluster info 2>/dev/null | tr -d '\r' | tr '\n' ' ' || true)
  # ready when the slots are served and every replica follows its primary
  if [[ $state == *cluster_state:ok* ]]; then
    up=0
    for p in 7001 7002 7003 7004 7005 7006; do
      [[ $(cli -p $p info replication 2>/dev/null | tr -d '\r') == *master_link_status:up* ]] && up=$((up + 1))
    done
    [ $up = 3 ] && { echo "ready: $name ($image)"; exit 0; }
  fi
  sleep 1
done
echo "the Cluster did not come up: $state" >&2
docker logs "$name" | tail -30 >&2
exit 1
