- **2026-12-26: an unknown party or SCA challenge is an answer, not a failure (#19337).** A 404 from
  pid-service now makes the party ineligible; every other failure still throws. A 404 from sca-service
  is no longer retried and no longer counts as a failure in the circuit breaker.
  - *Denial of service:* reduced. Four lookups of made-up challenge ids could open the breaker and
    refuse every customer's ceremony for five seconds.
  - *Elevation:* none. An unknown party is inactive with KYC `NONE`, which every caller that
    decides on it refuses.
  - *Availability:* a `null` in `capabilities` or `listedPayeeIbans` is refused with 400 while the body
    is read, before any downstream call.
