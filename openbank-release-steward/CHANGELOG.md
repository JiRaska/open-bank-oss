# Changelog

## [0.6.5](https://github.com/JiRaska/open-bank-oss/compare/release-steward-v0.6.4...release-steward-v0.6.5) (2026-12-19)


### Bug Fixes

* **agents:** keep finops, flaky-test-hunter and release-steward continuations on the safe Vert.x context ([#19340](https://github.com/JiRaska/open-bank-oss/issues/19340)) ([44dede7](https://github.com/JiRaska/open-bank-oss/commit/44dede776dbd043b0d2753c5e4fb50e54940376f)), closes [#18759](https://github.com/JiRaska/open-bank-oss/issues/18759)
* **agents:** read the source checkout off the event loop ([#19377](https://github.com/JiRaska/open-bank-oss/issues/19377)) ([646d25e](https://github.com/JiRaska/open-bank-oss/commit/646d25ef5b63cfe37858c84a0356793635559d72)), closes [#18759](https://github.com/JiRaska/open-bank-oss/issues/18759)

## [0.6.4](https://github.com/JiRaska/open-bank-oss/compare/release-steward-v0.6.3...release-steward-v0.6.4) (2026-10-14)


### Bug Fixes

* audit follow-ups 4-12 — live rules.yaml reads, timeout/pool gates, ADR staleness gate, coverage floors ([#12773](https://github.com/JiRaska/open-bank-oss/issues/12773)) ([09377e6](https://github.com/JiRaska/open-bank-oss/commit/09377e6fe51a06df94b5ad8040c5cc1478c3d416))

## [0.6.3](https://github.com/JiRaska/open-bank-oss/compare/release-steward-v0.6.2...release-steward-v0.6.3) (2026-10-04)


### Bug Fixes

* **docs:** keep every runnable service documentation current ([#11989](https://github.com/JiRaska/open-bank-oss/issues/11989)) ([88b6e08](https://github.com/JiRaska/open-bank-oss/commit/88b6e087386cd885badf22f75cc4694faa0f30bd))

## [0.6.2](https://github.com/JiRaska/open-bank-oss/compare/release-steward-v0.6.1...release-steward-v0.6.2) (2026-09-29)


### Security

* **fleet:** scope OIDC TLS verification=none to %dev and gate it ([#10870](https://github.com/JiRaska/open-bank-oss/issues/10870)) ([cf7aa55](https://github.com/JiRaska/open-bank-oss/commit/cf7aa5528809917ccb7e4a94d80f25b2d136c7b4))

## [0.6.1](https://github.com/JiRaska/open-bank-oss/compare/release-steward-v0.6.0...release-steward-v0.6.1) (2026-08-30)


### Bug Fixes

* **agents:** refuse instead of returning a fabricated proposal URL ([#7596](https://github.com/JiRaska/open-bank-oss/issues/7596)) ([f180c2b](https://github.com/JiRaska/open-bank-oss/commit/f180c2bce5ea27e7d38ec277de26b81551cffbf3)), closes [#5897](https://github.com/JiRaska/open-bank-oss/issues/5897)

## [0.6.0](https://github.com/JiRaska/open-bank-oss/compare/release-steward-v0.5.0...release-steward-v0.6.0) (2026-08-06)


### Features

* **release-steward:** wire prompt registry and LLM gateway ([#3785](https://github.com/JiRaska/open-bank-oss/issues/3785)) ([17679d7](https://github.com/JiRaska/open-bank-oss/commit/17679d7b6328208c6845e41a13ab6e034a4ce680)), closes [#3784](https://github.com/JiRaska/open-bank-oss/issues/3784)

## [0.5.0](https://github.com/JiRaska/open-bank-oss/compare/release-steward-v0.4.1...release-steward-v0.5.0) (2026-08-05)


### Features

* **scheduler:** register workflow liveness for second non-money-path batch (ADR-0237) ([#3739](https://github.com/JiRaska/open-bank-oss/issues/3739)) ([735e8bd](https://github.com/JiRaska/open-bank-oss/commit/735e8bdc12fbf541464aeb4f15ce767cb7866e78))

## [0.4.1](https://github.com/JiRaska/open-bank-oss/compare/release-steward-v0.4.0...release-steward-v0.4.1) (2026-08-03)


### Bug Fixes

* **governance:** gate the comments — prose naming a file or repo that does not exist ([#3515](https://github.com/JiRaska/open-bank-oss/issues/3515)) ([0e93874](https://github.com/JiRaska/open-bank-oss/commit/0e93874ea31eb43900bead5f6a4353b056a9977f))

## [0.4.0](https://github.com/JiRaska/open-bank-oss/compare/release-steward-v0.3.2...release-steward-v0.4.0) (2026-08-02)


### Features

* **governance-auditor,release-steward,docs-truth-agent,authz-policy-auditor,flaky-test-hunter:** run the periodic sweep on a schedule, not only when asked ([#3500](https://github.com/JiRaska/open-bank-oss/issues/3500)) ([b2697d6](https://github.com/JiRaska/open-bank-oss/commit/b2697d6e85ef017b088e7cf2c9ba137702e1f2ce))

## [0.3.2](https://github.com/JiRaska/open-bank-oss/compare/release-steward-v0.3.1...release-steward-v0.3.2) (2026-08-02)


### Bug Fixes

* **infra:** make the per-service Dockerfiles honest, and keep them that way ([#3392](https://github.com/JiRaska/open-bank-oss/issues/3392)) ([21f2ff4](https://github.com/JiRaska/open-bank-oss/commit/21f2ff497fffb782162a5f8333ac6fff97d6c171)), closes [#3016](https://github.com/JiRaska/open-bank-oss/issues/3016)

## [0.3.1](https://github.com/JiRaska/open-bank-oss/compare/release-steward-v0.3.0...release-steward-v0.3.1) (2026-07-25)


### Bug Fixes

* **authz:** realm-issued role names across 9 services + enforce @RolesAllowed parity ([#2404](https://github.com/JiRaska/open-bank-oss/issues/2404)) ([#2418](https://github.com/JiRaska/open-bank-oss/issues/2418)) ([64a1f9b](https://github.com/JiRaska/open-bank-oss/commit/64a1f9be47bedbda5ffad876bb0394f404503821))

## [0.3.0](https://github.com/JiRaska/open-bank-oss/compare/release-steward-v0.2.1...release-steward-v0.3.0) (2026-07-16)


### Features

* **vop:** add Verification of Payee backend; give control-plane agents episodic memory ([#1195](https://github.com/JiRaska/open-bank-oss/issues/1195)) ([91460fc](https://github.com/JiRaska/open-bank-oss/commit/91460fcc62bb72f4a99953e51e90374597dda9c3))

## [0.2.1](https://github.com/JiRaska/open-bank-oss/compare/release-steward-v0.2.0...release-steward-v0.2.1) (2026-07-14)


### Bug Fixes

* **infra:** add the 6 new control/governance agents to auto-deploy fleet ([#1091](https://github.com/JiRaska/open-bank-oss/issues/1091)) ([ca311e0](https://github.com/JiRaska/open-bank-oss/commit/ca311e04e013862f91249b92709de61a0a09ae7c))

## [0.2.0](https://github.com/JiRaska/open-bank-oss/compare/release-steward-v0.1.0...release-steward-v0.2.0) (2026-07-14)


### Features

* **release-steward:** add ADR-0165 release-invariant guardian agent ([#1030](https://github.com/JiRaska/open-bank-oss/issues/1030)) ([200a696](https://github.com/JiRaska/open-bank-oss/commit/200a69600b15d06d4beb7ed91e42effa4890ea0b))


### Bug Fixes

* **account:** ktlintFormat AccountServiceLifecycleTest — Fleet lint red on main ([#480](https://github.com/JiRaska/open-bank-oss/issues/480)) ([37d303e](https://github.com/JiRaska/open-bank-oss/commit/37d303ef3e804f4cc30b79d8f0632ccfc2d942e7)), closes [#479](https://github.com/JiRaska/open-bank-oss/issues/479)

## Changelog
