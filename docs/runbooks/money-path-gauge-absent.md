# Money-path gauge absent

These warnings mean that a critical alert has lost the series it reads. They report a blind
control, not a business breach. Check the underlying control by hand until the series is back.

## BalanceReconciliationDriftAbsent

1. Read the latest reconciliation report from balance-service and confirm it lists at least one currency.
2. If it lists none, check that the ledger deposit-control accounts and the balance sub-ledger hold data.
3. If it lists currencies, check the balance-service metrics endpoint for `openbank_balance_reconciliation_drift`.

The warning stays silent between a pod restart and the next successful daily run.

## TreasuryFundingBalanceGaugeAbsent

1. Check that the ledger accounting-class map returns the nostro accounts to treasury-service.
2. Check the treasury-service logs for `funding monitor` errors.
3. Verify each contra account balance in the ledger by hand.

## SubledgerTieOutBreakCounterAbsent

1. Check the ledger-service metrics endpoint for `openbank_subledger_tieout_break_total`.
2. If it is missing, check which image is deployed and whether the tie-out scheduler bean started.
3. Read the latest rows of `ledger_tieout_runs` for a recorded break.

## ServiceScrapeTargetAbsent

1. If the alert names a namespace and container, check that the pod carries the
   `app.kubernetes.io/name` label, exposes a port named `management`, and that its namespace is in
   the `openbank-services` PodMonitor.
2. If it names neither, the whole scrape job is gone: check the PodMonitor and the Prometheus targets page.
3. Until the target is back, watch the service through pod status and logs.
