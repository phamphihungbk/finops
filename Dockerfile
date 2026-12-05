FROM eclipse-temurin:21-jre@sha256:6685f53f44eb3e4878625c6995e05384066e9d400df2eb18fcc7888740492ec7
ARG FINOPS_JAR
COPY --chown=10001:10001 ${FINOPS_JAR} /opt/finops/finops.jar
USER 10001:10001
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/opt/finops/finops.jar"]
