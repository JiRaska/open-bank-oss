# LivenessSentinelBlind — the control-liveness sentinel could not read its signals

Alert: `LivenessSentinelBlind` (`openbank-infra/gitops/components/observability/prometheus-rules-workflow-liveness.yaml`). Issue: #18155.


The daily check finished INCONCLUSIVE: at least one mechanism's signal queries still failed
after the workflow's bounded retries. That run says nothing about stale controls, and it
records no sentinel success. A query that failed once and then succeeded on retry does not
make the run INCONCLUSIVE and does not fire this alert.

1. **Read the exception.** Look in the pod log for `Prometheus vector query failed`. The
   adapter logs the exception class and stack, not just the message:
   `kubectl logs -n control-liveness-sentinel deploy/control-liveness-sentinel | grep -A30 "query failed"`.
2. **See which signals failed.** Query
   `sum by (query) (increase(openbank_sentinel_query_failures_total[2d]))`. The `query` tag
   is the series name, or `other` for a query that is not a bare series name. If every
   series failed, suspect the client or the network path. If only one failed, suspect that
   query.
3. **Check Prometheus is reachable from the pod.** Use the configured `PROMETHEUS_URL`:
   `kubectl exec -n control-liveness-sentinel deploy/control-liveness-sentinel -- sh -c 'curl -sS -m 5 "$PROMETHEUS_URL/api/v1/query?query=up" | head -c 200'`.
   A timeout or refusal points at a NetworkPolicy or Prometheus itself, not the sentinel.
4. **After the fix, confirm a conclusive run.** Trigger a check, or wait for the next
   03:15 UTC run, then check that
   `openbank_sentinel_run_outcome_total{outcome=~"clean|findings"}` advanced.
   **The alert can keep firing for up to 2 days after the fix.** Its window is `[2d]`,
   because the subject runs daily, and the window stays non-zero until the inconclusive
   run has aged out. Silence it once a conclusive run is confirmed.

