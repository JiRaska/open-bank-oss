# ClamAV signatures

**Scope:** `party/clamav`, the in-boundary scanner for party-service KYC documents.

## Routine verification

```sh
kubectl -n party get pvc clamav-signatures
kubectl -n party get pods -l app.kubernetes.io/name=clamav
kubectl -n party logs deploy/clamav -c clamav | grep -E 'freshclam|updated|ERROR'
kubectl -n party exec deploy/clamav -c clamav -- sh /health/signature-health.sh
```

The last command succeeds only when clamd answers `VERSION` and its database build time is between one hour in the future and 48 hours in the past. The one-hour tolerance is clock skew, not permission to serve future signatures. Liveness does not include database age: a stale database makes the pod NotReady while freshclam stays alive to recover.

## `ClamAVSignaturesStale`

1. Inspect freshclam connectivity and HTTP/CDN responses in the `clamav` container log. Its only external egress is DNS and TCP/443 to the signature CDN.
2. Check that the 10 GiB `clamav-signatures` PVC is Bound and has free space. Do not delete the PVC during ordinary recovery.
3. Check clamd with `printf 'PING\n' | nc -w 3 localhost 3310` inside that container. Restart the Deployment only when the daemon itself is wedged.
4. After recovery, require the health command to pass and verify a clean upload and a governed EICAR fixture. No document content belongs in logs or the ticket.

## `ClamAVSignatureMetricsAbsent`

Check the `signature-metrics` container, the fleet `openbank-services` PodMonitor target on port `management` (9101), and the generated ClamAV ingress rule admitting `observability`. Missing metrics are an unknown state, never a healthy one.

## Rollout and recovery

The RWO PVC uses `RollingUpdate(maxSurge=0,maxUnavailable=1)`, so a rollout temporarily has no ready scanner. Party upload and legacy-download scans intentionally fail closed during that window. A lost or unrecoverable PVC triggers an initial freshclam download before readiness; it cannot reuse an earlier database unless a separately managed backup exists. Signature backup is not a substitute for freshclam and is outside this PoC.
