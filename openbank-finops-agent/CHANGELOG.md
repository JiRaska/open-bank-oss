# Changelog

## [0.6.7](https://github.com/JiRaska/open-bank-oss/compare/finops-agent-v0.6.6...finops-agent-v0.6.7) (2026-12-19)


### Bug Fixes

* **agents:** keep finops, flaky-test-hunter and release-steward continuations on the safe Vert.x context ([#19340](https://github.com/JiRaska/open-bank-oss/issues/19340)) ([44dede7](https://github.com/JiRaska/open-bank-oss/commit/44dede776dbd043b0d2753c5e4fb50e54940376f)), closes [#18759](https://github.com/JiRaska/open-bank-oss/issues/18759)

## [0.6.6](https://github.com/JiRaska/open-bank-oss/compare/finops-agent-v0.6.5...finops-agent-v0.6.6) (2026-12-12)


### Bug Fixes

* **devops-agent:** CompletionStage Prometheus clients + gate against CompletableFuture REST clients ([#18615](https://github.com/JiRaska/open-bank-oss/issues/18615)) ([bead831](https://github.com/JiRaska/open-bank-oss/commit/bead831ee3dc4ab3ac3fa67f7f95d0dc080306cb))

## [0.6.5](https://github.com/JiRaska/open-bank-oss/compare/finops-agent-v0.6.4...finops-agent-v0.6.5) (2026-10-14)


### Bug Fixes

* audit follow-ups 4-12 — live rules.yaml reads, timeout/pool gates, ADR staleness gate, coverage floors ([#12773](https://github.com/JiRaska/open-bank-oss/issues/12773)) ([09377e6](https://github.com/JiRaska/open-bank-oss/commit/09377e6fe51a06df94b5ad8040c5cc1478c3d416))

## [0.6.4](https://github.com/JiRaska/open-bank-oss/compare/finops-agent-v0.6.3...finops-agent-v0.6.4) (2026-10-04)


### Bug Fixes

* **docs:** keep every runnable service documentation current ([#11989](https://github.com/JiRaska/open-bank-oss/issues/11989)) ([88b6e08](https://github.com/JiRaska/open-bank-oss/commit/88b6e087386cd885badf22f75cc4694faa0f30bd))

## [0.6.3](https://github.com/JiRaska/open-bank-oss/compare/finops-agent-v0.6.2...finops-agent-v0.6.3) (2026-09-29)


### Security

* **fleet:** scope OIDC TLS verification=none to %dev and gate it ([#10870](https://github.com/JiRaska/open-bank-oss/issues/10870)) ([cf7aa55](https://github.com/JiRaska/open-bank-oss/commit/cf7aa5528809917ccb7e4a94d80f25b2d136c7b4))

## [0.6.2](https://github.com/JiRaska/open-bank-oss/compare/finops-agent-v0.6.1...finops-agent-v0.6.2) (2026-08-30)


### Bug Fixes

* **agents:** refuse instead of returning a fabricated proposal URL ([#7596](https://github.com/JiRaska/open-bank-oss/issues/7596)) ([f180c2b](https://github.com/JiRaska/open-bank-oss/commit/f180c2bce5ea27e7d38ec277de26b81551cffbf3)), closes [#5897](https://github.com/JiRaska/open-bank-oss/issues/5897)

## [0.6.1](https://github.com/JiRaska/open-bank-oss/compare/finops-agent-v0.6.0...finops-agent-v0.6.1) (2026-08-27)


### Performance

* **flaky-test-hunter:** add read-path smoke coverage ([#7374](https://github.com/JiRaska/open-bank-oss/issues/7374)) ([b93d00d](https://github.com/JiRaska/open-bank-oss/commit/b93d00d3ab19f3705b87212ab0ce60cfd1119f6f))

## [0.6.0](https://github.com/JiRaska/open-bank-oss/compare/finops-agent-v0.5.0...finops-agent-v0.6.0) (2026-08-07)


### Features

* **scheduler:** register workflow liveness for five non-money-path jobs (ADR-0237) ([#3735](https://github.com/JiRaska/open-bank-oss/issues/3735)) ([90801b2](https://github.com/JiRaska/open-bank-oss/commit/90801b203c4eec229180321e869c926be3a99ee8))

## [0.5.0](https://github.com/JiRaska/open-bank-oss/compare/finops-agent-v0.4.0...finops-agent-v0.5.0) (2026-08-05)


### Features

* **finops-agent:** wire ADR-0148 prompt registry and LLM gateway (ADR-0112 P4) ([407c1b3](https://github.com/JiRaska/open-bank-oss/commit/407c1b3cd175b32c443077edbcfcbf4e28cc0248))

## [0.4.0](https://github.com/JiRaska/open-bank-oss/compare/finops-agent-v0.3.1...finops-agent-v0.4.0) (2026-08-02)


### Features

* **devops,finops:** run the daily analysis sweep on a schedule, not only when asked ([#3370](https://github.com/JiRaska/open-bank-oss/issues/3370)) ([a8c49ef](https://github.com/JiRaska/open-bank-oss/commit/a8c49ef392c021be8851d2e500c2af8a7643f8e9))

## [0.3.1](https://github.com/JiRaska/open-bank-oss/compare/finops-agent-v0.3.0...finops-agent-v0.3.1) (2026-07-25)


### Bug Fixes

* **authz:** realm-issued role names across 9 services + enforce @RolesAllowed parity ([#2404](https://github.com/JiRaska/open-bank-oss/issues/2404)) ([#2418](https://github.com/JiRaska/open-bank-oss/issues/2418)) ([64a1f9b](https://github.com/JiRaska/open-bank-oss/commit/64a1f9be47bedbda5ffad876bb0394f404503821))

## [0.3.0](https://github.com/JiRaska/open-bank-oss/compare/finops-agent-v0.2.3...finops-agent-v0.3.0) (2026-07-23)


### Features

* **finops-agent:** durable Postgres cost-anomaly memory (ADR-0112/0148) ([#2013](https://github.com/JiRaska/open-bank-oss/issues/2013)) ([6549f97](https://github.com/JiRaska/open-bank-oss/commit/6549f97d75bda9d6f555da3ee7521e4fb5ec7edf))

## [0.2.3](https://github.com/JiRaska/open-bank-oss/compare/finops-agent-v0.2.2...finops-agent-v0.2.3) (2026-07-07)


### Bug Fixes

* **account:** ktlintFormat AccountServiceLifecycleTest — Fleet lint red on main ([#480](https://github.com/JiRaska/open-bank-oss/issues/480)) ([37d303e](https://github.com/JiRaska/open-bank-oss/commit/37d303ef3e804f4cc30b79d8f0632ccfc2d942e7)), closes [#479](https://github.com/JiRaska/open-bank-oss/issues/479)

## [0.2.2](https://github.com/JiRaska/open-bank-oss/compare/finops-agent-v0.2.1...finops-agent-v0.2.2) (2026-06-29)


### Bug Fixes

* **admin-ui:** build deps+build stages on native arch to avoid QEMU SIGILL on x86 ([#2344](https://github.com/JiRaska/open-bank-oss/issues/2344)) ([b6fb6d5](https://github.com/JiRaska/open-bank-oss/commit/b6fb6d5a86a040f0dcc5f489d0b4c8d778c6ec50))
* **admin-ui:** build deps+build stages on native arch to avoid QEMU SIGILL on x86 ([#2358](https://github.com/JiRaska/open-bank-oss/issues/2358)) ([fab840a](https://github.com/JiRaska/open-bank-oss/commit/fab840aafcbc7b63782c8709f9d1bb34e3f4b0cd))
* **customer-edge:** add per-party rate-limit config key (ADR-0132) ([#2501](https://github.com/JiRaska/open-bank-oss/issues/2501)) ([213f528](https://github.com/JiRaska/open-bank-oss/commit/213f52818238585840a7dd18ad98066aebd135bb))
* **infra:** route docker.io CI pulls through ECR pull-through cache — zero NAT ([#2221](https://github.com/JiRaska/open-bank-oss/issues/2221)) ([52caaf2](https://github.com/JiRaska/open-bank-oss/commit/52caaf21097311e077e6ac011d388a7256769d89))
* **notification:** ROLE_CUSTOMER on DELETE, lastUsedAt sweep, IDOR scope ([#2485](https://github.com/JiRaska/open-bank-oss/issues/2485) follow-up) ([#2490](https://github.com/JiRaska/open-bank-oss/issues/2490)) ([4277222](https://github.com/JiRaska/open-bank-oss/commit/4277222937a768f0c3890ed7f57757d726ffa8a5))
* **release:** restore transaction-service entry in release-please manifest ([#2351](https://github.com/JiRaska/open-bank-oss/issues/2351)) ([7694897](https://github.com/JiRaska/open-bank-oss/commit/7694897b8f282fdd529175d24e0cb56139655839)), closes [#2342](https://github.com/JiRaska/open-bank-oss/issues/2342)
* **temporal:** wire MicrometerClientStatsReporter in all Temporal workers ([c61fcaf](https://github.com/JiRaska/open-bank-oss/commit/c61fcafde76be08f716c710462be70752073aba1))

## [0.2.1](https://github.com/JiRaska/open-bank-oss/compare/finops-agent-v0.2.0...finops-agent-v0.2.1) (2026-06-28)


### Bug Fixes

* **temporal:** wire MicrometerClientStatsReporter in all Temporal workers ([35c6a63](https://github.com/JiRaska/open-bank-oss/commit/35c6a6309e10c0a56558d93de5c494a89da72ceb))

## [0.2.0](https://github.com/JiRaska/open-bank-oss/compare/finops-agent-v0.1.0...finops-agent-v0.2.0) (2026-06-27)


### Features

* **finops-agent:** add openbank-finops-agent Temporal service (ADR-0112 P3) ([#2184](https://github.com/JiRaska/open-bank-oss/issues/2184)) ([e8c98cc](https://github.com/JiRaska/open-bank-oss/commit/e8c98ccbe7c1fd5ef2288134c6d95db38958bc40))
