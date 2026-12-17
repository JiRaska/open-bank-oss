# ADR-0356 soak schedule artifact

`perf/scripts/adr_0356_soak_schedule.py` converts the proposed `soak` counts in
`cz-current-account-5m-v1.yaml` into a deterministic JSONL artifact: the first line is a manifest,
followed by one bucket record per elapsed second. Each bucket gives the integer number of intended
instruction arrivals in that second. It does not
send requests or model read arrivals.

Peak times are deliberately required inputs because ADR-0356 does not approve their placement.
Supply three start offsets in seconds from each UTC day boundary after the owners approve them:

```sh
python3 perf/scripts/adr_0356_soak_schedule.py \
  --peak-start-second <approved-offset-1> \
  --peak-start-second <approved-offset-2> \
  --peak-start-second <approved-offset-3> \
  --output /private/tmp/adr-0356-soak.jsonl
```

The output path must not already exist. The manifest binds the profile ID and SHA-256, explicitly
records the proposed-schedule-only evidence class, sets `qualification_claim` to false, and records
the exact peak offsets and arithmetic. The generator validates the three 900-second windows,
distributes the 3,749,500 background instructions across the other 83,700 seconds as 44 or
45 arrivals per second, and gives each of three peaks exactly 2,083,500 arrivals. This yields
exactly 10,000,000 instructions per day and 30,000,000 over 259,200 seconds.

No transaction mix or request content is selected by this schedule; the ADR's 40/40/20 mix,
deterministic synthetic identities, and financial oracle remain separate profile requirements.

This is a schedule artifact, not a request driver, an approval of peak times, an executable
full-path test, or capacity qualification evidence. A future runner must spread each row's
arrivals over its one-second interval, include intended-arrival latency and generator-headroom
measurements, exercise required concurrent reads and daily jobs, and satisfy the ADR's financial,
queue, dependency, data, and failure criteria. The current generator does not establish those.

Run the arithmetic and boundary tests with:

```sh
python3 -m unittest perf.tests.test_adr_0356_soak_schedule
```
