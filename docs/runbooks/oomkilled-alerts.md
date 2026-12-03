# ContainerOOMKilled

`ContainerOOMKilled` (`prometheus-rules-workload-availability.yaml`) fires for 15 minutes after any
container was killed for exceeding its memory limit. It is a signal, not an outage: the pod has
usually already restarted.

1. Identify the container: `kubectl -n <ns> get pod <pod> -o jsonpath='{.status.containerStatuses[*].lastState}'`.
2. Measure before changing anything. Working-set maximum over 7d, against the limit:
   `max(max_over_time(container_memory_working_set_bytes{namespace="<ns>",pod=~"<workload>.*",container="<c>"}[7d]))`.
   The pod that was killed is one sample of the workload; take the maximum across its replicas.
3. Raise the limit in the manifest to about twice the measured maximum, and the request to about the
   p95. Put the measured numbers in the commit message.
4. A working set that grows without bound (restarts at a steady interval) is a leak, not a limit:
   raising the limit only delays it. Open an issue against the service instead.
