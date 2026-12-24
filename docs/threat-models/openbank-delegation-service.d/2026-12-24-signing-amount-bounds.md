- **2026-12-24: amounts in business-signing requests are bounded (#10281).** An amount in an evaluation,
  a policy proposal or an approval request has at most 30 digits, 30 decimal places and 18 integer
  digits. It is checked before anything is computed with it; anything else is a 400. Policies and
  approvals already stored load as before.
  - *Tampering:* unchanged. The bounds narrow what a caller may send; who may send it is the same.
