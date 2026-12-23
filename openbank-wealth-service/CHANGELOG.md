# Changelog

## [0.3.3](https://github.com/JiRaska/open-bank-oss/compare/wealth-service-v0.3.2...wealth-service-v0.3.3) (2026-12-23)


### Bug Fixes

* **wealth:** refuse a customer-edge call that does not own the holding ([#20251](https://github.com/JiRaska/open-bank-oss/issues/20251)) ([302d3e6](https://github.com/JiRaska/open-bank-oss/commit/302d3e6dd7f18f567013e1782a4312d39ee2bb41)), refs [#17843](https://github.com/JiRaska/open-bank-oss/issues/17843)

## [0.3.2](https://github.com/JiRaska/open-bank-oss/compare/wealth-service-v0.3.1...wealth-service-v0.3.2) (2026-10-14)


### Bug Fixes

* audit follow-ups 4-12 — live rules.yaml reads, timeout/pool gates, ADR staleness gate, coverage floors ([#12773](https://github.com/JiRaska/open-bank-oss/issues/12773)) ([09377e6](https://github.com/JiRaska/open-bank-oss/commit/09377e6fe51a06df94b5ad8040c5cc1478c3d416))

## [0.3.1](https://github.com/JiRaska/open-bank-oss/compare/wealth-service-v0.3.0...wealth-service-v0.3.1) (2026-10-14)


### Security

* **libs-runtime:** send OPA a verified service_account flag (phase 1 of 2) ([#12538](https://github.com/JiRaska/open-bank-oss/issues/12538)) ([3a8493a](https://github.com/JiRaska/open-bank-oss/commit/3a8493a7d8640b0baf252a879c1a908bd19587e2))

## [0.3.0](https://github.com/JiRaska/open-bank-oss/compare/wealth-service-v0.2.2...wealth-service-v0.3.0) (2026-10-04)


### Features

* **wealth:** keep a canary's holding synthetic in state and on every event ([#12052](https://github.com/JiRaska/open-bank-oss/issues/12052)) ([ee4047d](https://github.com/JiRaska/open-bank-oss/commit/ee4047d491009cfc3beb8d88363c8acebc8559a4)), closes [#4348](https://github.com/JiRaska/open-bank-oss/issues/4348) [#9829](https://github.com/JiRaska/open-bank-oss/issues/9829)


### Bug Fixes

* **docs:** keep every runnable service documentation current ([#11989](https://github.com/JiRaska/open-bank-oss/issues/11989)) ([88b6e08](https://github.com/JiRaska/open-bank-oss/commit/88b6e087386cd885badf22f75cc4694faa0f30bd))

## [0.2.2](https://github.com/JiRaska/open-bank-oss/compare/wealth-service-v0.2.1...wealth-service-v0.2.2) (2026-10-02)


### Performance

* **case-coordinator,kyb,wealth,referral:** kernel outbox v2 repository (ADR-0327 phase 2) ([#11755](https://github.com/JiRaska/open-bank-oss/issues/11755)) ([20e52ee](https://github.com/JiRaska/open-bank-oss/commit/20e52ee64073aa8519596283ae6ede81c681aea8))

## [0.2.1](https://github.com/JiRaska/open-bank-oss/compare/wealth-service-v0.2.0...wealth-service-v0.2.1) (2026-09-29)


### Security

* **fleet:** scope OIDC TLS verification=none to %dev and gate it ([#10870](https://github.com/JiRaska/open-bank-oss/issues/10870)) ([cf7aa55](https://github.com/JiRaska/open-bank-oss/commit/cf7aa5528809917ccb7e4a94d80f25b2d136c7b4))

## [0.2.0](https://github.com/JiRaska/open-bank-oss/compare/wealth-service-v0.1.0...wealth-service-v0.2.0) (2026-09-13)


### Features

* **wealth:** bootstrap wealth-service with the DeclaredHolding aggregate (ADR-0301 D1) ([#9812](https://github.com/JiRaska/open-bank-oss/issues/9812)) ([253523c](https://github.com/JiRaska/open-bank-oss/commit/253523c6d0167c36f6e8009dc10d28616760f925))
