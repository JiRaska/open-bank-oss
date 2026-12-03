# CronJobSuccessStaleEscalated

A CronJob has not succeeded for more than three of its own budgets (`openbank.tech/max-success-age-seconds`)
and for at least three days. `CronJobSuccessStale` (warning, Slack) fired first and was not acted on.

1. Identify it: the alert labels carry `namespace` and `cronjob`.
2. Latest run: `kubectl -n <ns> get jobs --sort-by=.status.startTime` then `kubectl -n <ns> describe job <latest>`.
3. The pod is usually garbage-collected by the next run: read the logs from Loki
   (`{namespace="<ns>",pod=~"<cronjob>.*"}`).
4. Typical causes seen so far: an egress NetworkPolicy dropping a dependency (Pod Identity agent,
   Kubernetes API Service IP), a datastore rejecting the credential, a checker judging an app against
   the wrong ref.
5. If the CronJob is a control (verifier, digest), nothing it guards has been checked for that long:
   treat the gap as an incident, not as a flaky job.
6. Resolves itself on the next successful run. Do not silence it without an owner and an expiry.
