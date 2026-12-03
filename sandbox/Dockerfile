# Static-analysis sandbox for F-07: JDK 21 + Maven + pinned SpotBugs/Checkstyle.
#
# Build:  docker build -t ai-code-review/sandbox:maven-jdk21 sandbox/
#
# The sandbox mounts only the disposable source workspace, runs with --read-only
# (writable /tmp tmpfs plus /workspace), --network none by default, and no secrets.
# The warm local repository lives at /opt/m2repo so the runner can pass
# -Dmaven.repo.local=/opt/m2repo while the container filesystem stays read-only.
#
# shortcut: the base image tag is pinned to a minor release, not a digest; CI should
# pin the digest once the image is published.
FROM maven:3.9.9-eclipse-temurin-21

# Same versions as MavenStaticAnalysisRunner.SPOTBUGS_PLUGIN / CHECKSTYLE_PLUGIN.
ARG SPOTBUGS_PLUGIN=org.codehaus.mojo:spotbugs-maven-plugin:4.8.6.4
ARG CHECKSTYLE_PLUGIN=org.apache.maven.plugins:maven-checkstyle-plugin:3.6.0
ARG DEPENDENCY_PLUGIN=org.apache.maven.plugins:maven-dependency-plugin:3.8.1

# Warm the repository: the pinned tools plus the default lifecycle plugins a
# plain `mvn compile` resolves from the Maven super POM.
RUN mvn -B -ntp -q -Dmaven.repo.local=/opt/m2repo ${DEPENDENCY_PLUGIN}:get -Dartifact=${SPOTBUGS_PLUGIN} \
 && mvn -B -ntp -q -Dmaven.repo.local=/opt/m2repo ${DEPENDENCY_PLUGIN}:get -Dartifact=${CHECKSTYLE_PLUGIN} \
 && mvn -B -ntp -q -Dmaven.repo.local=/opt/m2repo ${DEPENDENCY_PLUGIN}:get -Dartifact=org.apache.maven.plugins:maven-resources-plugin:3.3.1 \
 && mvn -B -ntp -q -Dmaven.repo.local=/opt/m2repo ${DEPENDENCY_PLUGIN}:get -Dartifact=org.apache.maven.plugins:maven-compiler-plugin:3.13.0 \
 && mvn -B -ntp -q -Dmaven.repo.local=/opt/m2repo ${DEPENDENCY_PLUGIN}:get -Dartifact=org.apache.maven.plugins:maven-surefire-plugin:3.2.5 \
 && chmod -R a+rX /opt/m2repo

# Non-root account for the image. DockerSandbox runs the container as the host
# workspace owner's uid:gid (see its shortcut note) so the bind mount stays
# writable; this account documents the non-root default and is usable when the
# workspace owner uid matches it.
RUN groupadd --gid 10001 sandbox \
 && useradd --uid 10001 --gid 10001 --create-home --shell /usr/sbin/nologin sandbox

ENV HOME=/tmp \
    MAVEN_CONFIG=/tmp/.m2 \
    MAVEN_OPTS="-Xmx768m"

WORKDIR /workspace
USER 10001:10001
