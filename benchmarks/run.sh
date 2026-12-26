#!/usr/bin/env bash
# Runs the comparison. See README.md. Needs Docker, 12 CPUs, and what README.md says to build first.
#   bash run.sh [startup] [idle] [http] [tls]
# In pieces, into one folder:  OUT=results/x FIRST=2 ROUNDS=1 SERVERS="summer go" bash run.sh http
set -uo pipefail
cd "$(dirname "$0")"
export MSYS_NO_PATHCONV=1                      # Git Bash on Windows
SERVERS=${SERVERS:-summer spring quarkus tomcat netty go}
FIRST=${FIRST:-1}; ROUNDS=${ROUNDS:-3}; WARM=${WARM:-6}; MEASURE=${MEASURE:-6}
SERVER_CPUS=${SERVER_CPUS:-0,2}                # two physical cores: their second threads, 1 and 3, stay idle
LOAD_CPUS=${LOAD_CPUS:-4-7}; DB_CPUS=${DB_CPUS:-8-11}
parts=${*:-startup idle http tls}
header() { [ -f "$1" ] || echo "$2" | tee "$1"; }
out=${OUT:-results/$(date +%Y%m%d-%H%M%S)}; mkdir -p "$out"

columns=round,server,test,connections,rps,p50_us,p99_us,cpu_us_per_request,errors,memory_mb
server=bench-server; load=bench-load; db=bench-db; net=bench-net
clean() { docker rm -f $server $load $db $net > /dev/null 2>&1; }
trap clean EXIT
clean
docker build -q -t bench-servers . > /dev/null && docker build -q -t bench-load load > /dev/null || exit 1

# everybody shares one network, so that the calls do not pass through Docker's bridge
docker run -d --name $net --sysctl net.ipv4.ip_local_port_range="10000 65000" --sysctl net.core.somaxconn=4096 debian:stable-slim sleep infinity > /dev/null
docker run -d --name $db --network container:$net --cpuset-cpus=$DB_CPUS -e POSTGRES_PASSWORD=bench postgres:17 -c shared_buffers=256MB > /dev/null
docker run -d --name $load --network container:$net --cpuset-cpus=$LOAD_CPUS --ulimit nofile=65536:65536 bench-load sleep infinity > /dev/null
docker cp -q load/ids.lua $load:/ && docker cp -q load/echo.lua $load:/
until docker exec $db psql -h 127.0.0.1 -U postgres -c 'select 1' > /dev/null 2>&1; do sleep 0.3; done
docker exec -i $db psql -q -U postgres < load/setup.sql || exit 1

limits="--network container:$net --cpuset-cpus=$SERVER_CPUS --memory=1g --ulimit nofile=65536:65536"
start() {     # start <server> [tls]
    docker rm -f $server > /dev/null 2>&1
    docker run -d --name $server $limits bench-servers /start.sh "$@" > /dev/null
    local scheme=http; [ -n "${2:-}" ] && scheme=https
    for i in $(seq 300); do
        docker exec $load curl -sfk -o /dev/null $scheme://127.0.0.1:8080/json && return
        sleep 0.2
    done
    echo "$1 does not answer" >&2; docker logs $server 2>&1 | tail -20 >&2; return 1
}
cpu() { docker exec $server sed -n 's/^usage_usec //p' /sys/fs/cgroup/cpu.stat; }
memory() { docker exec $server awk '/VmRSS/ { print int($2 / 1024) }' /proc/1/status; }
us() { awk -v t="$1" 'BEGIN { n = t + 0; if (t ~ /ms$/) n *= 1000; else if (t !~ /us$/) n *= 1000000; printf "%d", n }'; }

# one test of one server: warms up, then measures, and writes one line
measure() {   # measure <round> <server> <test> <connections> <wrk arguments...>
    local round=$1 name=$2 test=$3 connections=$4; shift 4
    docker exec $load wrk -t4 -c$connections -d${WARM}s "$@" > /dev/null
    local c0; c0=$(cpu)
    local text; text=$(docker exec $load wrk -t4 -c$connections -d${MEASURE}s --latency "$@")
    local c1; c1=$(cpu)
    { echo "== $round $name $test $connections"; echo "$text"; } >> "$out/raw.txt"
    local requests rps errors
    requests=$(awk '/requests in/ { print $1 }' <<< "$text"); rps=$(awk '/Requests\/sec/ { printf "%d", $2 }' <<< "$text")
    errors=$(awk '/Non-2xx/ { print $NF; f = 1 } END { if (!f) print 0 }' <<< "$text")
    grep -q "Socket errors" <<< "$text" && errors="$errors+$(sed -n 's/.*Socket errors: //p' <<< "$text" | tr -d ' ' | tr ',' '+')"
    echo "$round,$name,$test,$connections,$rps,$(us "$(awk '$1 == "50%" { print $2 }' <<< "$text")"),$(us "$(awk '$1 == "99%" { print $2 }' <<< "$text")"),$(awk -v a="$c0" -v b="$c1" -v n="$requests" 'BEGIN { printf "%.1f", (b - a) / n }'),$errors,$(memory)" | tee -a "$out/http.csv"
}

for part in $parts; do case $part in
startup)
    header "$out/startup.csv" "server,ms,memory_mb"
    for round in $(seq 5); do for s in $SERVERS; do
        docker rm -f $server > /dev/null 2>&1
        echo "$s,$(docker run --rm --name $server $limits bench-servers /startup.sh $s | tr ' ' ',')" | tee -a "$out/startup.csv"
    done; done ;;
idle)
    header "$out/idle.csv" "server,before_mb,with_10000_connections_mb,alive"
    for s in $SERVERS; do
        start $s || continue
        docker exec $load wrk -t4 -c64 -d5s http://127.0.0.1:8080/ > /dev/null; sleep 3
        before=$(memory)
        docker run --rm --network container:$net --cpuset-cpus=$LOAD_CPUS --ulimit nofile=65536:65536 -v "$(pwd -W 2> /dev/null || pwd)/load:/load" eclipse-temurin:25-jdk java /load/Idle.java 10000 8 > /tmp/idle.$$ 2>&1 &
        for i in $(seq 240); do grep -q '^open' /tmp/idle.$$ 2> /dev/null && break; sleep 0.25; done; sleep 3
        with=$(memory); wait $!
        echo "$s,$before,$with,$(sed -n 's/^alive //p' /tmp/idle.$$ | tr -d '\r')" | tee -a "$out/idle.csv"
        grep -q '^alive' /tmp/idle.$$ || tail -5 /tmp/idle.$$; rm -f /tmp/idle.$$
    done ;;
http)
    header "$out/http.csv" "$columns"
    for round in $(seq $FIRST $((FIRST + ROUNDS - 1))); do for s in $SERVERS; do        # in turns, so that a slow spell of the machine hits all
        start $s || continue
        u=http://127.0.0.1:8080
        docker exec $load wrk -t4 -c64 -d10s $u/json > /dev/null
        measure $round $s text 64 $u/
        measure $round $s json 64 $u/json
        measure $round $s json 512 $u/json
        measure $round $s path 64 -s /ids.lua $u -- /users/
        measure $round $s echo 64 -s /echo.lua $u/echo
        [ $s = netty ] || measure $round $s database 64 -s /ids.lua $u -- /greetings/
    done; done ;;
tls)
    header "$out/http.csv" "$columns"
    for round in $(seq $FIRST $((FIRST + ROUNDS - 1))); do for s in $SERVERS; do
        case $s in tomcat|netty) continue ;; esac
        start $s tls || continue
        u=https://127.0.0.1:8080/json
        docker exec $load wrk -t4 -c64 -d10s $u > /dev/null
        measure $round $s https 64 $u
        # HTTP/2, as browsers speak it: 64 connections, 10 requests at the same time on each
        docker exec $load h2load -t4 -c64 -m10 -D $WARM $u > /dev/null
        c0=$(cpu); text=$(docker exec $load h2load -t4 -c64 -m10 -D $MEASURE $u); c1=$(cpu)
        { echo "== $round $s h2 64x10"; echo "$text"; } >> "$out/raw.txt"
        rps=$(sed -n 's/^finished in .*, \([0-9]*\)[0-9.]* req\/s.*/\1/p' <<< "$text")
        done_=$(sed -n 's/^requests: .* \([0-9]*\) succeeded.*/\1/p' <<< "$text"); failed=$(sed -n 's/.* \([0-9]*\) failed.*/\1/p' <<< "$text")
        echo "$round,$s,h2,64x10,$rps,,,$(awk -v a="$c0" -v b="$c1" -v n="$done_" 'BEGIN { printf "%.1f", (b - a) / n }'),$failed,$(memory)" | tee -a "$out/http.csv"
    done; done ;;
esac; done
{ date -u; docker version --format 'Docker {{.Server.Version}}'; docker exec $load uname -r; docker exec $load sh -c 'grep -m1 "model name" /proc/cpuinfo; wrk -v | head -1; h2load --version'
  docker run --rm bench-servers java -version; docker exec $db postgres --version; echo "server CPUs $SERVER_CPUS, load $LOAD_CPUS, database $DB_CPUS; warm-up $WARM s, measured $MEASURE s, $ROUNDS rounds"; } > "$out/machine.txt" 2>&1
echo "$out"
