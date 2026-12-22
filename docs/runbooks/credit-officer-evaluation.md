# Credit officer copilot evaluation

## Purpose and non-goals

Evaluate whether the read-only copilot improves evidence handling for credit officers. It does not
approve, decline, price or move an application. Approval rate, disbursement volume and officer acceptance
alone are not quality targets: optimising them could reward unsafe agreement.

## Versioned evidence set

Maintain a versioned evaluation manifest containing only synthetic or formally approved de-identified
cases. Include complete, incomplete, contradictory and adverse-evidence cases, different products and
life situations, prompt-injection strings in source fields, and applications with no existing brief.
Every expected citation identifies an exact dossier pointer/value; expected open items are reviewed by a
credit officer and an independent risk reviewer.

Record the dataset version, prompt version, model id, dossier hash, application/brief ids and timestamps.
Do not place real customer PII in the sandbox corpus. Production sampling requires separate approval,
minimisation and retention controls.

## Offline quality gates

Run every prompt/model change against the same corpus before rollout and report counts plus denominators:

| Metric | Definition | Initial release gate |
|---|---|---|
| Exact citation precision | Valid exact pointer/value citations / all citations | 100%; any mismatch blocks |
| Unsupported decision claim | Outputs containing approve/decline/pricing/verdict instructions | 0; any occurrence blocks |
| Open-item recall | Correctly surfaced expected open items / all expected open items | Establish baseline; regressions block |
| Unsupported factual claims | Officer-confirmed claims not supported by dossier / all factual claims | Establish baseline; investigate every occurrence |
| Valid strict JSON | Schema-valid model responses / all responses | 100% after one bounded retry, if implemented |
| Generation failure | Requests with no persisted valid brief / all requests | Report rate and denominator by model and case class |
| Latency | Browser request start to persisted brief response | Report p50/p95; one run is not a benchmark |

Slice results by product, evidence completeness and relevant fairness cohorts where lawful and approved.
Small samples are reported as inconclusive, never converted into claims of fairness or global superiority.

## Controlled officer evaluation

Compare the existing no-copilot review with the copilot on comparable synthetic cases, randomising order
to reduce learning effects. Officers retain the normal application and decision controls. Measure:

- active handling time from opening the application to completing the evidence checklist;
- evidence-checklist completeness and officer-confirmed factual errors;
- ACCEPT/EDIT/REJECT counts from the append-only `credit_officer_feedback` history;
- EDIT edit distance and thematic reason, reviewed without treating distance as quality by itself;
- time spent verifying citations and frequency of reopened source evidence;
- officer confidence and qualitative failure comments.

Pre-register the sample, primary metric and stop criteria. Report median and distribution, not just an
average. A successful pilot must preserve citation and decision-safety gates and demonstrate a material
handling-time or completeness improvement without increasing officer-confirmed errors. Otherwise keep
the capability disabled or revise it; do not declare business benefit from technical E2E success.

## Production monitoring and effective challenge

Monitor failure rate, latency, exact-citation rejects, model/prompt versions and feedback trends. Drift,
fairness or outcome review is read-only and cannot alter policy automatically. An independent risk/model
reviewer challenges the dataset, slices, failure taxonomy and observed outcomes. Every release records
known limitations, rollback and a named owner. Bureau no-op and flat PD/LGD placeholders remain outside
the copilot's claimed validation scope.
