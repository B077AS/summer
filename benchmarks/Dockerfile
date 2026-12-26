# All servers in one image: the same Java, the same system
FROM eclipse-temurin:25-jdk
RUN mkdir /tls && openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 -nodes -days 365 -subj /CN=localhost -keyout /tls/key.pem -out /tls/cert.pem
COPY summer/target/bench-summer.jar /srv/summer.jar
COPY spring/target/bench-spring.jar /srv/spring.jar
COPY quarkus/target/quarkus-app /srv/quarkus
COPY tomcat/target/bench-tomcat.jar tomcat/target/dependency /srv/tomcat/
COPY netty/target/bench-netty.jar netty/target/dependency /srv/netty/
COPY go/bench-go /srv/go
COPY load/start.sh load/startup.sh /
RUN sed -i 's/\r$//' /*.sh && chmod +x /*.sh /srv/go
