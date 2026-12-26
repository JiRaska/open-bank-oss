# Runbook: KubePodNotReady

The pod has not been ready for more than 15 minutes. A pod name ending in `-*` stands for all pods
of one CI runner scale set.

1. `kubectl -n <namespace> get pods` and `kubectl -n <namespace> describe pod <pod>`: read the
   scheduler events and container states.
2. `Pending`: check `KarpenterNodePoolAtLimit` (capacity cap), then taints and tolerations, then
   the image pull.
3. `Running` but not ready: read the readiness probe result and the container logs.
4. CI runner pods (`-*`): check the runner scale set's node pool capacity and the queue of waiting
   jobs; one stuck pod and a pool-wide shortage look the same in the alert.
