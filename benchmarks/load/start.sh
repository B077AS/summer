#!/bin/bash
# start.sh <server> [tls]: becomes the server. No Java options: the JVM sees 2 CPUs and 1 GB, and decides for itself.
tls=${2:-}
case $1 in
    summer) exec java -jar /srv/summer.jar ${tls:+--server.tls.certificate=/tls/cert.pem --server.tls.private-key=/tls/key.pem} ;;
    spring) exec java -jar /srv/spring.jar ${tls:+--server.ssl.certificate=/tls/cert.pem --server.ssl.certificate-private-key=/tls/key.pem} ;;
    spring-virtual) exec java -jar /srv/spring.jar --spring.threads.virtual.enabled=true ;;
    quarkus) exec java ${tls:+-Dquarkus.http.ssl.certificate.files=/tls/cert.pem -Dquarkus.http.ssl.certificate.key-files=/tls/key.pem -Dquarkus.http.ssl-port=8080 -Dquarkus.http.port=8081} -jar /srv/quarkus/quarkus-run.jar ;;
    tomcat) exec java -cp '/srv/tomcat/*' bench.BenchApp ;;
    netty) exec java -cp '/srv/netty/*' bench.BenchApp ;;
    go) [ -n "$tls" ] && export TLS_CERT=/tls/cert.pem TLS_KEY=/tls/key.pem; exec /srv/go ;;
esac
