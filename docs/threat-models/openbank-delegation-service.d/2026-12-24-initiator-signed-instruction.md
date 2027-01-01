- **2026-12-24: the initiator's signature is compared with the held instruction (#15759).**
  delegation-service reads what the consumed challenge signed and compares amount, currency and
  creditor with the instruction it holds. An APPROVAL counts only for a verified payee on a SEPA
  rail. The rail request must state the same debit account, amount, currency and creditor as the
  held instruction, and a rail belongs to exactly one kind.
  - *Tampering:* a missing or unknown form is refused, amounts are bounded before arithmetic. A
    masked account is accepted only for a domestic payment from the verified customer-edge workload
    that states it resolved the account from its own payment session.
  - *Availability:* customer-edge (with `creditorFromPaymentSession`) and sca-service (with `linking`)
    are live before this delegation-service. Without `linking` a new request gets a 503 and nothing is
    held. The challenge is spent by then, so the customer authenticates again. Without the mark from
    customer-edge a held payment to a payment-session payee is refused. The check runs only when a request is created: one
    that is already held is signed, released and expires as before.
