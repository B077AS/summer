---
title: Build and run
group: Going live
position: 610
description: Live reload while you write, one jar to run anywhere, your own Maven parent, Docker, and a native program.
---

## While you write

```sh
mvn summer:dev
```

This starts the application. When you save a file in `src/main`, it is built and started again, and open pages reload. If your change does not compile, the old one keeps running, and you see
why.

It is a real restart: what was only in memory is gone, logins too.

| Option | Does |
|---|---|
| `-Dsummer.args="--server.port=9000"` | passes this to the application |
| `-Dsummer.jvmArgs="-Xmx512m"` | passes this to Java |

After a change in the `pom.xml`, start it again.

## One jar

```sh
mvn package
java -jar target/my-app.jar
```

The jar has everything in it, and needs only Java 25. A file `application.properties` next to it, or in a folder `config`, changes settings without a new build.

| In the `pom.xml` | Or in the terminal | Does |
|---|---|---|
| `<name>` | `-Dsummer.name=shop` | another name for the jar |
| `<mainClass>` | `-Dsummer.mainClass=com.example.Main` | which class to start, if there is more than one with `@App` |
| `<libFolder>` | `-Dsummer.libFolder=true` | the libraries in a folder `lib` beside a small jar |
| `<keepFirst>` | | files that two libraries have, and where the first one is right |
| `<manifest>` | | more lines for the manifest |
| | `-Dsummer.jar.skip=true` | no such jar |

If two libraries bring different files with the same name, the build stops and names both. Leave one of them out, or list the file in `<keepFirst>`:

```xml
<plugin>
    <groupId>io.github.b077as.summer</groupId>
    <artifactId>summer-maven-plugin</artifactId>
    <configuration>
        <keepFirst>
            <file>some/file.txt</file>
        </keepFirst>
    </configuration>
</plugin>
```

> [!NOTE]
> Some libraries are signed, such as BouncyCastle as a security provider. In one jar they lose the signature, and Java may refuse them. The build warns you: use `libFolder` then.

## The parent

Your `pom.xml` has `summer-app` as its parent. It sets Java 25, the versions of Summer, Lombok and JUnit, and the plugin. To change a version, set a property: `lombok.version`,
`junit.version` or `maven.compiler.release`.

For a new version of Summer, change the version of the parent.

> [!NOTE]
> If you publish your project on Maven Central, write your own `<url>`, `<licenses>`, `<developers>` and `<scm>` into its `pom.xml`. Without them it takes those of Summer from the parent.

If you have a parent of your own, take these three parts:

```xml
<dependencyManagement>
    <dependencies>
        <dependency>
            <groupId>io.github.b077as.summer</groupId>
            <artifactId>summer-bom</artifactId>
            <version>0.1.0</version>
            <type>pom</type>
            <scope>import</scope>
        </dependency>
    </dependencies>
</dependencyManagement>

<build>
    <plugins>
        <plugin>
            <artifactId>maven-compiler-plugin</artifactId>
            <configuration>
                <release>25</release>
                <parameters>true</parameters>
                <annotationProcessorPaths>
                    <!-- Lombok first -->
                    <path>
                        <groupId>org.projectlombok</groupId>
                        <artifactId>lombok</artifactId>
                        <version>1.18.48</version>
                    </path>
                    <path>
                        <groupId>io.github.b077as.summer</groupId>
                        <artifactId>summer-processor</artifactId>
                        <version>0.1.0</version>
                    </path>
                </annotationProcessorPaths>
            </configuration>
        </plugin>
        <plugin>
            <groupId>io.github.b077as.summer</groupId>
            <artifactId>summer-maven-plugin</artifactId>
            <version>0.1.0</version>
            <executions>
                <execution>
                    <goals>
                        <goal>prepare</goal>
                        <goal>jar</goal>
                    </goals>
                </execution>
            </executions>
        </plugin>
    </plugins>
</build>
```

## Docker

```text Dockerfile
FROM eclipse-temurin:25-jre
WORKDIR /app
COPY target/my-app.jar app.jar
USER 1000
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "app.jar"]
```

```sh
docker build -t my-app .
docker run -p 8080:8080 -e DB_PASSWORD=secret my-app
```

Settings come in as [environment variables](../start/configuration.md#which-value-wins). `docker stop` ends it in order: requests may finish first, jobs too.

## A native program

With GraalVM you get a program that needs no Java. Summer uses no reflection for your classes, so there is little to set up:

```sh
mvn package -Dsummer.libFolder=true
native-image -cp "target/my-app/my-app.jar:target/my-app/lib/*" com.example.Main
```

On Windows, write `;` instead of `:`. Try it out well: other libraries may need more settings, and you only see that when it runs.
