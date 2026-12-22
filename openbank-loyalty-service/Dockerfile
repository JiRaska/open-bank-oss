# SPDX-License-Identifier: Apache-2.0
# Runtime image only; the deploy workflow supplies quarkus-app/.
FROM openbank-golden-runtime:local

WORKDIR /app
USER 100:101
COPY quarkus-app/lib/ /app/lib/
COPY quarkus-app/*.jar /app/
COPY quarkus-app/app/ /app/app/
COPY quarkus-app/quarkus/ /app/quarkus/
EXPOSE 8157
ENTRYPOINT ["java","-XX:+UseZGC","-Djava.util.logging.manager=org.jboss.logmanager.LogManager","-jar","/app/quarkus-run.jar"]
