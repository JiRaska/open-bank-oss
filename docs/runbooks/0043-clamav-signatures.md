# ClamAV signatures

**Scope:** `party/clamav`, the in-boundary scanner for party-service KYC documents, and
`party/clamav-mirror`, the signature mirror that feeds it.

The two pods are split by trust. `clamav` parses untrusted uploads and has no internet
egress: it reaches only DNS and `clamav-mirror:8080`, from which its freshclam pulls
signatures into an emptyDir. `clamav-mirror` never receives documents. Its freshclam
fetches full CVD files from the ClamAV CDN onto the `clamav-mirror-signatures` PVC, and
an nginx container serves only those CVD and `.cvd.sign` files to the scanner.

## Routine verification

```sh
kubectl -n party get pvc clamav-mirror-signatures
kubectl -n party get pods -l 'app.kubernetes.io/name in (clamav,clamav-mirror)'
kubectl -n party logs deploy/clamav-mirror -c freshclam | grep -E 'updated|ERROR'
kubectl -n party logs deploy/clamav -c clamav | grep -E 'freshclam|updated|ERROR'
kubectl -n party exec deploy/clamav -c clamav -- sh /health/signature-health.sh
```

The last command succeeds only when clamd answers `VERSION` and its database build time is between one hour in the future and 48 hours in the past. The one-hour tolerance is clock skew, not permission to serve future signatures. Liveness does not include database age: a stale database makes the pod NotReady while freshclam stays alive to recover.

## `ClamAVSignaturesStale`

Work from the CDN inward:

1. **Mirror fetch.** Inspect the `freshclam` container log of `clamav-mirror` for CDN or HTTP errors. Only this pod has external egress: DNS and TCP/443 to public addresses.
2. **Mirror volume.** Check that the 10 GiB `clamav-mirror-signatures` PVC is Bound and has free space, and that the mirror pod is Ready. It is Ready only once `daily.cvd` is published. Do not delete the PVC during ordinary recovery.
3. **Scanner pull.** Inspect the `clamav` container log for `PrivateMirror` errors. The scanner cannot reach the CDN by design, so a CDN error here means its freshclam configuration is wrong, not that egress is missing. Never widen the scanner's egress to fix it.
4. **Daemon.** Check clamd with `printf 'PING\n' | nc -w 3 localhost 3310` inside the `clamav` container. Restart the Deployment only when the daemon itself is wedged.
5. After recovery, require the health command to pass and verify a clean upload and a governed EICAR fixture. No document content belongs in logs or the ticket.

## `ClamAVSignatureMetricsAbsent`

Check the `signature-metrics` container, the fleet `openbank-services` PodMonitor target on port `management` (9101), and the generated ClamAV ingress rule admitting `observability`. Missing metrics are an unknown state, never a healthy one.

## Rollout and recovery

The scanner holds no volume, so it rolls with `RollingUpdate(maxSurge=1,maxUnavailable=0)`. The old pod keeps scanning until the new pod has pulled signatures from the mirror and is Ready.

The mirror's RWO PVC uses `RollingUpdate(maxSurge=0,maxUnavailable=1)`. During a mirror rollout the running scanner keeps its loaded database, and only its periodic update waits.

A lost or unrecoverable mirror PVC triggers a full CDN download before the mirror is Ready. A new scanner pod cannot become Ready until that completes. Signature backup is not a substitute for freshclam and is outside this PoC.
