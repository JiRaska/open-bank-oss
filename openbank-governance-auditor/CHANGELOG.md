# Changelog

## [0.6.7](https://github.com/JiRaska/open-bank-oss/compare/governance-auditor-v0.6.6...governance-auditor-v0.6.7) (2026-12-19)


### Bug Fixes

* **governance-auditor:** keep activities on the safe Vert.x context ([#19343](https://github.com/JiRaska/open-bank-oss/issues/19343)) ([e629159](https://github.com/JiRaska/open-bank-oss/commit/e6291597d23b7c76d95e322be2cb47b386d1e475))

## [0.6.6](https://github.com/JiRaska/open-bank-oss/compare/governance-auditor-v0.6.5...governance-auditor-v0.6.6) (2026-10-17)


### Bug Fixes

* **governance-auditor:** preserve rule fallback and validation checks ([#12814](https://github.com/JiRaska/open-bank-oss/issues/12814)) ([3371364](https://github.com/JiRaska/open-bank-oss/commit/3371364f0a7e7e345a9e301b5b02b2ca440c10a3))

## [0.6.5](https://github.com/JiRaska/open-bank-oss/compare/governance-auditor-v0.6.4...governance-auditor-v0.6.5) (2026-10-14)


### Bug Fixes

* audit follow-ups 4-12 — live rules.yaml reads, timeout/pool gates, ADR staleness gate, coverage floors ([#12773](https://github.com/JiRaska/open-bank-oss/issues/12773)) ([09377e6](https://github.com/JiRaska/open-bank-oss/commit/09377e6fe51a06df94b5ad8040c5cc1478c3d416))

## [0.6.4](https://github.com/JiRaska/open-bank-oss/compare/governance-auditor-v0.6.3...governance-auditor-v0.6.4) (2026-10-04)


### Bug Fixes

* **docs:** keep every runnable service documentation current ([#11989](https://github.com/JiRaska/open-bank-oss/issues/11989)) ([88b6e08](https://github.com/JiRaska/open-bank-oss/commit/88b6e087386cd885badf22f75cc4694faa0f30bd))

## [0.6.3](https://github.com/JiRaska/open-bank-oss/compare/governance-auditor-v0.6.2...governance-auditor-v0.6.3) (2026-09-29)


### Security

* **fleet:** scope OIDC TLS verification=none to %dev and gate it ([#10870](https://github.com/JiRaska/open-bank-oss/issues/10870)) ([cf7aa55](https://github.com/JiRaska/open-bank-oss/commit/cf7aa5528809917ccb7e4a94d80f25b2d136c7b4))

## [0.6.2](https://github.com/JiRaska/open-bank-oss/compare/governance-auditor-v0.6.1...governance-auditor-v0.6.2) (2026-08-30)


### Bug Fixes

* **agents:** refuse instead of returning a fabricated proposal URL ([#7596](https://github.com/JiRaska/open-bank-oss/issues/7596)) ([f180c2b](https://github.com/JiRaska/open-bank-oss/commit/f180c2bce5ea27e7d38ec277de26b81551cffbf3)), closes [#5897](https://github.com/JiRaska/open-bank-oss/issues/5897)

## [0.6.1](https://github.com/JiRaska/open-bank-oss/compare/governance-auditor-v0.6.0...governance-auditor-v0.6.1) (2026-08-27)


### Performance

* **flaky-test-hunter:** add read-path smoke coverage ([#7374](https://github.com/JiRaska/open-bank-oss/issues/7374)) ([b93d00d](https://github.com/JiRaska/open-bank-oss/commit/b93d00d3ab19f3705b87212ab0ce60cfd1119f6f))

## [0.6.0](https://github.com/JiRaska/open-bank-oss/compare/governance-auditor-v0.5.0...governance-auditor-v0.6.0) (2026-08-06)


### Features

* **governance-auditor:** wire prompt registry and LLM gateway seam ([#3783](https://github.com/JiRaska/open-bank-oss/issues/3783)) ([226f9bf](https://github.com/JiRaska/open-bank-oss/commit/226f9bf131b48fe4ccac85481f4c93455a1bb640))

## [0.5.0](https://github.com/JiRaska/open-bank-oss/compare/governance-auditor-v0.4.0...governance-auditor-v0.5.0) (2026-08-05)


### Features

* **scheduler:** register workflow liveness for second non-money-path batch (ADR-0237) ([#3739](https://github.com/JiRaska/open-bank-oss/issues/3739)) ([735e8bd](https://github.com/JiRaska/open-bank-oss/commit/735e8bdc12fbf541464aeb4f15ce767cb7866e78))

## [0.4.0](https://github.com/JiRaska/open-bank-oss/compare/governance-auditor-v0.3.2...governance-auditor-v0.4.0) (2026-08-02)


### Features

* **governance-auditor,release-steward,docs-truth-agent,authz-policy-auditor,flaky-test-hunter:** run the periodic sweep on a schedule, not only when asked ([#3500](https://github.com/JiRaska/open-bank-oss/issues/3500)) ([b2697d6](https://github.com/JiRaska/open-bank-oss/commit/b2697d6e85ef017b088e7cf2c9ba137702e1f2ce))

## [0.3.2](https://github.com/JiRaska/open-bank-oss/compare/governance-auditor-v0.3.1...governance-auditor-v0.3.2) (2026-08-02)


### Bug Fixes

* **infra:** make the per-service Dockerfiles honest, and keep them that way ([#3392](https://github.com/JiRaska/open-bank-oss/issues/3392)) ([21f2ff4](https://github.com/JiRaska/open-bank-oss/commit/21f2ff497fffb782162a5f8333ac6fff97d6c171)), closes [#3016](https://github.com/JiRaska/open-bank-oss/issues/3016)

## [0.3.1](https://github.com/JiRaska/open-bank-oss/compare/governance-auditor-v0.3.0...governance-auditor-v0.3.1) (2026-07-25)


### Bug Fixes

* **authz:** realm-issued role names across 9 services + enforce @RolesAllowed parity ([#2404](https://github.com/JiRaska/open-bank-oss/issues/2404)) ([#2418](https://github.com/JiRaska/open-bank-oss/issues/2418)) ([64a1f9b](https://github.com/JiRaska/open-bank-oss/commit/64a1f9be47bedbda5ffad876bb0394f404503821))

## [0.3.0](https://github.com/JiRaska/open-bank-oss/compare/governance-auditor-v0.2.1...governance-auditor-v0.3.0) (2026-07-16)


### Features

* **vop:** add Verification of Payee backend; give control-plane agents episodic memory ([#1195](https://github.com/JiRaska/open-bank-oss/issues/1195)) ([91460fc](https://github.com/JiRaska/open-bank-oss/commit/91460fcc62bb72f4a99953e51e90374597dda9c3))

## [0.2.1](https://github.com/JiRaska/open-bank-oss/compare/governance-auditor-v0.2.0...governance-auditor-v0.2.1) (2026-07-14)


### Bug Fixes

* **infra:** add the 6 new control/governance agents to auto-deploy fleet ([#1091](https://github.com/JiRaska/open-bank-oss/issues/1091)) ([ca311e0](https://github.com/JiRaska/open-bank-oss/commit/ca311e04e013862f91249b92709de61a0a09ae7c))

## [0.2.0](https://github.com/JiRaska/open-bank-oss/compare/governance-auditor-v0.1.0...governance-auditor-v0.2.0) (2026-07-14)


### Features

* **governance-auditor:** add ADR-0164 post-hoc merge-governance auditor agent ([#1029](https://github.com/JiRaska/open-bank-oss/issues/1029)) ([0530cde](https://github.com/JiRaska/open-bank-oss/commit/0530cde34b8b9f22e8e0af0772ca968a29d2fb19))


### Bug Fixes

* **account:** ktlintFormat AccountServiceLifecycleTest — Fleet lint red on main ([#480](https://github.com/JiRaska/open-bank-oss/issues/480)) ([37d303e](https://github.com/JiRaska/open-bank-oss/commit/37d303ef3e804f4cc30b79d8f0632ccfc2d942e7)), closes [#479](https://github.com/JiRaska/open-bank-oss/issues/479)

## Changelog
