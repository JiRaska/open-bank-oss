# Changelog

## [3.2.0](https://github.com/JiRaska/open-bank-oss/compare/pension-service-v3.1.9...pension-service-v3.2.0) (2026-12-30)


### Features

* **gdpr:** prepare document and pension retention inventories for tests ([#20345](https://github.com/JiRaska/open-bank-oss/issues/20345)) ([2935c55](https://github.com/JiRaska/open-bank-oss/commit/2935c5578a93638f7fc4ed80ef790e1f177268fa))

## [3.1.9](https://github.com/JiRaska/open-bank-oss/compare/pension-service-v3.1.8...pension-service-v3.1.9) (2026-12-23)


### Bug Fixes

* **pension:** claim a transfer-out payment before paying the receiving provider ([#20217](https://github.com/JiRaska/open-bank-oss/issues/20217)) ([a9cf682](https://github.com/JiRaska/open-bank-oss/commit/a9cf68287536d021d6917b90194481f08e8c7e9d))

## [3.1.8](https://github.com/JiRaska/open-bank-oss/compare/pension-service-v3.1.7...pension-service-v3.1.8) (2026-12-23)


### Bug Fixes

* **pension:** restart an annuity purchase left APPLIED ([#20218](https://github.com/JiRaska/open-bank-oss/issues/20218)) ([165fa4d](https://github.com/JiRaska/open-bank-oss/commit/165fa4d0ffc86050937e4de99c2c40221e6efddd))

## [3.1.7](https://github.com/JiRaska/open-bank-oss/compare/pension-service-v3.1.6...pension-service-v3.1.7) (2026-12-19)


### Bug Fixes

* **pension:** never compensate an annuity premium that was already paid ([#19422](https://github.com/JiRaska/open-bank-oss/issues/19422)) ([da29382](https://github.com/JiRaska/open-bank-oss/commit/da29382468f422f6d41eeda5dd3cd6cc36d04fa5))

## [3.1.6](https://github.com/JiRaska/open-bank-oss/compare/pension-service-v3.1.5...pension-service-v3.1.6) (2026-12-19)


### Bug Fixes

* **pension:** keep activity continuations on the safe Vert.x context ([#19376](https://github.com/JiRaska/open-bank-oss/issues/19376)) ([204680b](https://github.com/JiRaska/open-bank-oss/commit/204680bd2d9c0b448e35ebfb067866dbe1e800d9))

## [3.1.5](https://github.com/JiRaska/open-bank-oss/compare/pension-service-v3.1.4...pension-service-v3.1.5) (2026-12-12)


### Bug Fixes

* **pension:** persist contribution allocation provenance ([#18603](https://github.com/JiRaska/open-bank-oss/issues/18603)) ([9da8254](https://github.com/JiRaska/open-bank-oss/commit/9da825401f8e09aa3e3e126e168adf5935287520))

## [3.1.4](https://github.com/JiRaska/open-bank-oss/compare/pension-service-v3.1.3...pension-service-v3.1.4) (2026-11-16)


### Bug Fixes

* **pension,risk-engine,sca:** reload outbound mTLS client certificates ([#16416](https://github.com/JiRaska/open-bank-oss/issues/16416)) ([9f9c926](https://github.com/JiRaska/open-bank-oss/commit/9f9c926541a8af2e84dcad9e9d5a4059048f3d31))

## [3.1.3](https://github.com/JiRaska/open-bank-oss/compare/pension-service-v3.1.2...pension-service-v3.1.3) (2026-11-09)


### Bug Fixes

* **pension:** migrate retained fund clients to pension-fund v2 ([#15300](https://github.com/JiRaska/open-bank-oss/issues/15300)) ([db1dfdc](https://github.com/JiRaska/open-bank-oss/commit/db1dfdc1ba8cb1c5c5a08845eb3702c6f59c198d))

## [3.1.2](https://github.com/JiRaska/open-bank-oss/compare/pension-service-v3.1.1...pension-service-v3.1.2) (2026-11-02)


### Bug Fixes

* **pension:** let quarkusDev boot on Kafka dev services ([#14407](https://github.com/JiRaska/open-bank-oss/issues/14407)) ([b487492](https://github.com/JiRaska/open-bank-oss/commit/b487492dbaaec882fce804a0efaeb755345b0d90))

## [3.1.1](https://github.com/JiRaska/open-bank-oss/compare/pension-service-v3.1.0...pension-service-v3.1.1) (2026-10-29)


### Bug Fixes

* **pension:** bound rejected partner response lifecycles ([#14126](https://github.com/JiRaska/open-bank-oss/issues/14126)) ([167e270](https://github.com/JiRaska/open-bank-oss/commit/167e270e861dd1698f91643627fb0eb1a4193e2e))

## [3.1.0](https://github.com/JiRaska/open-bank-oss/compare/pension-service-v3.0.0...pension-service-v3.1.0) (2026-10-21)


### Features

* **product-catalog:** expose schema approval policy; move consumers off pension-approval aliases ([#13496](https://github.com/JiRaska/open-bank-oss/issues/13496)) ([6174564](https://github.com/JiRaska/open-bank-oss/commit/61745645e041c190e49bfe9d01d384a80bc7bce9))

## [3.0.0](https://github.com/JiRaska/open-bank-oss/compare/pension-service-v2.0.3...pension-service-v3.0.0) (2026-10-17)


### ⚠ BREAKING CHANGES

* **pension:** pension-service API moves to /api/v2; POST /api/v1/pension/contracts/{id}/activate and /early-termination are removed, and PUT .../strategy requires SCA.

### Features

* **pension:** observability as code — metrics, dashboards, alerts ([#12430](https://github.com/JiRaska/open-bank-oss/issues/12430)) ([273100f](https://github.com/JiRaska/open-bank-oss/commit/273100f3370809ca0eba5e55979cc118e1758b10))

## [2.0.3](https://github.com/JiRaska/open-bank-oss/compare/pension-service-v2.0.2...pension-service-v2.0.3) (2026-10-16)


### Bug Fixes

* **pension:** staff contract search and state-contribution deadlines NPE ([#12943](https://github.com/JiRaska/open-bank-oss/issues/12943)) ([a012019](https://github.com/JiRaska/open-bank-oss/commit/a012019c14d530e454bc1c4aa3a323294a31e7e0))

## [2.0.2](https://github.com/JiRaska/open-bank-oss/compare/pension-service-v2.0.1...pension-service-v2.0.2) (2026-10-16)


### Bug Fixes

* **pension,customer-edge:** replace deprecated JSON and query APIs ([#12947](https://github.com/JiRaska/open-bank-oss/issues/12947)) ([88dfa4f](https://github.com/JiRaska/open-bank-oss/commit/88dfa4f3d5e50111877c901ead84f48006692d27))

## [2.0.1](https://github.com/JiRaska/open-bank-oss/compare/pension-service-v2.0.0...pension-service-v2.0.1) (2026-10-14)


### Bug Fixes

* audit follow-ups 4-12 — live rules.yaml reads, timeout/pool gates, ADR staleness gate, coverage floors ([#12773](https://github.com/JiRaska/open-bank-oss/issues/12773)) ([09377e6](https://github.com/JiRaska/open-bank-oss/commit/09377e6fe51a06df94b5ad8040c5cc1478c3d416))

## [2.0.0](https://github.com/JiRaska/open-bank-oss/compare/pension-service-v1.0.0...pension-service-v2.0.0) (2026-10-14)


### ⚠ BREAKING CHANGES

* **customer-edge,admin-ui:** pension-service API moves to /api/v2; POST /api/v1/pension/contracts/{id}/activate and /early-termination are removed, and PUT .../strategy requires SCA.

### Features

* **customer-edge,admin-ui:** pension lifecycle UI and BFF (ADR-0334 S6) ([#12359](https://github.com/JiRaska/open-bank-oss/issues/12359)) ([542d3aa](https://github.com/JiRaska/open-bank-oss/commit/542d3aa3d8b6daef4da9f254dda257231e0bdbf2))

## [1.0.0](https://github.com/JiRaska/open-bank-oss/compare/pension-service-v0.2.1...pension-service-v1.0.0) (2026-10-14)


### ⚠ BREAKING CHANGES

* **pension:** pension-service API moves to /api/v2; POST /api/v1/pension/contracts/{id}/activate and /early-termination are removed, and PUT .../strategy requires SCA.

### Features

* **pension:** final integration of follow-ups F1-F7 (ADR-0334 final integration) ([#12435](https://github.com/JiRaska/open-bank-oss/issues/12435)) ([1a7bd7e](https://github.com/JiRaska/open-bank-oss/commit/1a7bd7e31b28ed2c938abbb95cf4a73757c26eed))

## [0.2.1](https://github.com/JiRaska/open-bank-oss/compare/pension-service-v0.2.0...pension-service-v0.2.1) (2026-10-11)


### Security

* **pension:** bind trusted relay to client identity, not principal name ([#12447](https://github.com/JiRaska/open-bank-oss/issues/12447)) ([385d90b](https://github.com/JiRaska/open-bank-oss/commit/385d90b82029b470413f636f7b1dde280359efbb))

## [0.2.0](https://github.com/JiRaska/open-bank-oss/compare/pension-service-v0.1.0...pension-service-v0.2.0) (2026-10-10)


### Features

* **pension:** bootstrap pension-service — contract lifecycle and jurisdiction packs (ADR-0334 S1) ([#12353](https://github.com/JiRaska/open-bank-oss/issues/12353)) ([83f77db](https://github.com/JiRaska/open-bank-oss/commit/83f77dbdee977990f878bde07bf24c182b538bfb))
