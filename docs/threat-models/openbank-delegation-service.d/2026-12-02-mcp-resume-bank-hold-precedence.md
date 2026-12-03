- **2026-12-02** — **A bank hold always outranks the customer's resume of an auto-pause** (#16605,
  review follow-up). **Elevation:** pause provenance is a column of its own (`pause_provenance`,
  V56: `AUTO_ANOMALY` | `BANK`), guarded by a trigger: only an ACTIVE -> SUSPENDED pause may set
  `AUTO_ANOMALY`, a bank takeover of an auto-paused grant sets `BANK` and bumps the lifecycle
  revision (so an approval bound to the earlier revision cannot match), and `BANK` is lifted only by
  reinstatement. No writer sets `BANK` today (operator revocation moves grants to REVOKED; the client
  kill switch does not touch grants, ADR-0384), so it is a reserved, guarded state. The client
  kill switch becomes a bank hold for resume once #17995 is on main (merge order: #17995 first). Resume requires `AUTO_ANOMALY` provenance in the compare-and-set and refuses when
  any bank hold exists on the connection (a revoked connection, or any grant SUSPENDED without
  auto-pause provenance — a reason that merely looks like an auto-pause does not qualify); the CAS
  re-checks revocation in the same statement. No fraud-service output (verdict or
  reason code) is a pause input; every signal is delegation-measured. The
  client-level kill switch from #17995 joins that check when it lands. The SCA side is request-linked
  and device-age gated (sca-service threat model).
