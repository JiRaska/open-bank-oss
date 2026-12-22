# NOT a build recipe. The deploy pipeline supplies the prepared quarkus-app/ context.
# Keep this runtime recipe aligned with .github/workflows/Dockerfile.deploy (#3016).
FROM openbank-golden-runtime:local

WORKDIR /app
USER 100:101
COPY quarkus-app/lib/ /app/lib/
COPY quarkus-app/*.jar /app/
COPY quarkus-app/app/ /app/app/
COPY quarkus-app/quarkus/ /app/quarkus/

EXPOSE 8156
ENTRYPOINT ["java","-XX:+UseZGC","-Djava.util.logging.manager=org.jboss.logmanager.LogManager","-jar","/app/quarkus-run.jar"]
