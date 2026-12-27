#!/usr/bin/env bash
# Builds summer-sample and .github/native/app as GraalVM native images in Docker and calls them. A missing hint shows up
# only here: the build succeeds without it. From the repository root (Git Bash on Windows), after `mvn install`:
#
#   bash .github/native/check.sh
#
# The class path, not the module path: native-image did not apply the hint files of jars on the module path (25.0.2).
set -euo pipefail
cd "$(dirname "$0")/../.."
root="$(pwd -W 2>/dev/null || pwd)"
out=target/native-check
rm -rf "$out" && mkdir -p "$out/lib" "$out/processor"

mvn -B -ntp -q -pl summer-sample dependency:copy-dependencies -DincludeScope=runtime "-DoutputDirectory=$root/$out/lib"
for m in summer-sample summer-security summer-scheduler summer-mail summer-client summer-monitor summer-redis; do
    cp "$m"/target/"$m"-*.jar "$out/lib/"
done
cp summer-processor/target/summer-processor-*.jar "$out/processor/"
# the processor runs on the same jars the application is compiled against
cp -r .github/native/app .github/native/SampleCheck.java "$out/"

cat > "$out/inside.sh" <<'EOF'
set -euo pipefail
cd /n
# the sample's jar stays out of the check application: its wiring and configuration are its own
others=$(ls lib/*.jar | grep -v summer-sample | tr '\n' ':')
javac -proc:full -cp "$others" -processorpath "$others$(ls processor/*.jar)" -d classes app/check/*.java
cp -r app/resources/* classes/
keytool -genkeypair -alias localhost -keyalg EC -groupname secp256r1 -dname CN=localhost -ext SAN=dns:localhost,ip:127.0.0.1 \
    -validity 2 -keystore tls.p12 -storetype PKCS12 -storepass changeit 2>/dev/null

echo "== building the sample";      native-image --no-fallback -cp "lib/*" sample.NotesApp -o sample > sample.build.log
echo "== building the check app";   native-image --no-fallback -cp "classes:$others" check.Main -o check > check.build.log

echo "== sample"
./sample > sample.log 2>&1 & app=$!
failed=0
java SampleCheck.java || failed=1
kill $app 2>/dev/null || true; wait $app 2>/dev/null || true
grep -q 'listening' sample.log || { echo "FAIL  the sample logged nothing"; failed=1; }
[ $failed = 0 ] || tail -40 sample.log

echo "== check app"
./check tls.p12 changeit redis://summer-check-redis > check.out 2>&1 || { failed=1; }
grep -E '^(ok|FAIL)|checks' check.out || true
if grep -q PARSER_ERROR check.out; then echo "FAIL  logback.xml could not use LogColors"; failed=1; fi
[ $failed = 0 ] || tail -60 check.out
exit $failed
EOF
docker network create summer-check > /dev/null
trap 'docker rm -f summer-check-redis > /dev/null 2>&1; docker network rm summer-check > /dev/null' EXIT
docker run -d --rm --name summer-check-redis --network summer-check redis:8 > /dev/null
MSYS_NO_PATHCONV=1 docker run --rm --network summer-check -v "$root/$out:/n" --entrypoint bash ghcr.io/graalvm/native-image-community:25 /n/inside.sh
