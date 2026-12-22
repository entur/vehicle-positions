FROM gcr.io/distroless/java25-debian13:nonroot@sha256:1824306a43ade0e23658a606e8b6bd4422778a5e5d437cfc7c4035dce32396ca
WORKDIR /deployments
COPY target/vehicle-positions-*-SNAPSHOT.jar vehicle-positions.jar

EXPOSE 8080 3000

# -Xmx6G: on 2026-11-26 a pod's live heap reached 5 GB of 5 GiB at the morning peak and it spent
# 12 minutes in back-to-back full GCs, ten minutes behind on Pub/Sub. Most of it was a
# graphql-java leak per subscription event; this is headroom until that fix is deployed.
# Keep it in step with resources.memLimit and memRequest in helm/vehicle-positions-2/values.yaml.
ENTRYPOINT [ "java", "-Xmx6G", "-XX:+UseG1GC", "-XX:MaxGCPauseMillis=750", "-XX:ConcGCThreads=2", "-XX:ParallelGCThreads=5", "-XX:-G1UseAdaptiveIHOP", "-XX:InitiatingHeapOccupancyPercent=75", "-Dspring.config.location=/etc/application-config/application.properties", "-Dfile.encoding=UTF-8", "-jar", "vehicle-positions.jar" ]
