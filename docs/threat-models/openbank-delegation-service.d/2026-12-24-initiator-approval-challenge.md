- **2026-12-24: an initiator may have signed an APPROVAL challenge (#15759).** A held company payment takes
  the initiator's consumed payment authentication as its first signature. With payee verification enabled in
  customer-edge that authentication is an APPROVAL challenge over the verified instruction, so
  `RestApprovalScaVerifier` accepts purpose APPROVAL besides PAYMENT_INITIATION.
  - *Tampering:* the other conditions are unchanged. The challenge must exist, be consumed and belong to the
    initiator. customer-edge compares what was signed with the payment when it spends the challenge.
  - *Elevation:* who may create an approval request is still decided by the
    `delegation.signing.approval.create` policy. The other signers' own challenges are consumed as before.
