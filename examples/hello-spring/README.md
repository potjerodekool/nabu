# Hello world with Spring Boot, in Nabu

A small web application (one endpoint) to measure how fast a native executable starts.

```bash
# from the root of the repository
mvn -B -DskipTests -Dmaven.javadoc.skip=true install -pl maven-plugin -am
mvn -B -DskipTests -Dmaven.javadoc.skip=true package -pl native-image -am
bash examples/hello-spring/ci/build.sh
cd examples/hello-spring/target/nabu-native && python3 ../../ci/start.py ./hello
```

The workflow *Hello world start (Linux)* does the same on a GitHub runner.
