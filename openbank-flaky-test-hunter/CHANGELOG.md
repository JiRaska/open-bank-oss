# Changelog

## [0.16.4](https://github.com/JiRaska/open-bank-oss/compare/flaky-test-hunter-v0.16.3...flaky-test-hunter-v0.16.4) (2026-12-26)


### Bug Fixes

* **libs:** keep the outbox backlog visible while the broker is down ([#20411](https://github.com/JiRaska/open-bank-oss/issues/20411)) ([8f2e3db](https://github.com/JiRaska/open-bank-oss/commit/8f2e3db17a3876369f13aa31326467602c4e7baa))

## [0.16.3](https://github.com/JiRaska/open-bank-oss/compare/flaky-test-hunter-v0.16.2...flaky-test-hunter-v0.16.3) (2026-12-19)


### Bug Fixes

* **agents:** keep finops, flaky-test-hunter and release-steward continuations on the safe Vert.x context ([#19340](https://github.com/JiRaska/open-bank-oss/issues/19340)) ([44dede7](https://github.com/JiRaska/open-bank-oss/commit/44dede776dbd043b0d2753c5e4fb50e54940376f)), closes [#18759](https://github.com/JiRaska/open-bank-oss/issues/18759)
* **agents:** read the source checkout off the event loop ([#19377](https://github.com/JiRaska/open-bank-oss/issues/19377)) ([646d25e](https://github.com/JiRaska/open-bank-oss/commit/646d25ef5b63cfe37858c84a0356793635559d72)), closes [#18759](https://github.com/JiRaska/open-bank-oss/issues/18759)

## [0.16.2](https://github.com/JiRaska/open-bank-oss/compare/flaky-test-hunter-v0.16.1...flaky-test-hunter-v0.16.2) (2026-11-29)


### Bug Fixes

* **flaky-test-hunter:** retire qualification write target ([#17581](https://github.com/JiRaska/open-bank-oss/issues/17581)) ([ea77bc4](https://github.com/JiRaska/open-bank-oss/commit/ea77bc4e875a2d4bb333eb990ae01919dd535249))

## [0.16.1](https://github.com/JiRaska/open-bank-oss/compare/flaky-test-hunter-v0.16.0...flaky-test-hunter-v0.16.1) (2026-11-29)


### Bug Fixes

* **flaky-test-hunter:** log failed GitHub request stages ([#17499](https://github.com/JiRaska/open-bank-oss/issues/17499)) ([fd3fc5d](https://github.com/JiRaska/open-bank-oss/commit/fd3fc5d5ae7f99f9b2cbe53e7234667654c11338))
* **flaky-test-hunter:** persist AI audit through outbox ([#17509](https://github.com/JiRaska/open-bank-oss/issues/17509)) ([07edc1c](https://github.com/JiRaska/open-bank-oss/commit/07edc1c552d49b4e13b26b991728ee20be1be8a2))

## [0.16.0](https://github.com/JiRaska/open-bank-oss/compare/flaky-test-hunter-v0.15.6...flaky-test-hunter-v0.16.0) (2026-11-14)


### Features

* **flaky-test-hunter:** target a seeded qualification branch for the phase-3 write proof ([#16131](https://github.com/JiRaska/open-bank-oss/issues/16131)) ([819a4a9](https://github.com/JiRaska/open-bank-oss/commit/819a4a91439a570435b52c47dbd28ed26d7174f5))

## [0.15.6](https://github.com/JiRaska/open-bank-oss/compare/flaky-test-hunter-v0.15.5...flaky-test-hunter-v0.15.6) (2026-11-11)


### Bug Fixes

* **flaky-test-hunter:** deduplicate proposals across issue labels ([#15605](https://github.com/JiRaska/open-bank-oss/issues/15605)) ([34b6022](https://github.com/JiRaska/open-bank-oss/commit/34b6022c0f3fb1adc45c278472cf529e03eec0b2))

## [0.15.5](https://github.com/JiRaska/open-bank-oss/compare/flaky-test-hunter-v0.15.4...flaky-test-hunter-v0.15.5) (2026-11-08)


### Bug Fixes

* **flaky-test-hunter:** preserve asynchronous proposal delivery ([#15251](https://github.com/JiRaska/open-bank-oss/issues/15251)) ([a58917f](https://github.com/JiRaska/open-bank-oss/commit/a58917f6cc70433d7fc50fb6aec1e95f91628bbc))

## [0.15.4](https://github.com/JiRaska/open-bank-oss/compare/flaky-test-hunter-v0.15.3...flaky-test-hunter-v0.15.4) (2026-11-01)


### Bug Fixes

* **flaky-test-hunter:** retire expired schedule allowlist and move dated gate deadlines ([#14445](https://github.com/JiRaska/open-bank-oss/issues/14445)) ([318e35f](https://github.com/JiRaska/open-bank-oss/commit/318e35f86c52bd4d3b2dedddaa1a041a6da685db))

## [0.15.3](https://github.com/JiRaska/open-bank-oss/compare/flaky-test-hunter-v0.15.2...flaky-test-hunter-v0.15.3) (2026-11-01)


### Bug Fixes

* **flaky-test-hunter:** clear CI cliffs and recognize recorder policy sources ([#14373](https://github.com/JiRaska/open-bank-oss/issues/14373)) ([9e0192e](https://github.com/JiRaska/open-bank-oss/commit/9e0192e0c3e4a36fcb5dbe97bad54c0eb0ba019b))

## [0.15.2](https://github.com/JiRaska/open-bank-oss/compare/flaky-test-hunter-v0.15.1...flaky-test-hunter-v0.15.2) (2026-10-19)


### Bug Fixes

* **flaky-test-hunter:** expose bounded operator workflow execution status ([#13389](https://github.com/JiRaska/open-bank-oss/issues/13389)) ([a363083](https://github.com/JiRaska/open-bank-oss/commit/a3630838df9d18eedbf091cbdd0f964eac8cd321))

## [0.15.1](https://github.com/JiRaska/open-bank-oss/compare/flaky-test-hunter-v0.15.0...flaky-test-hunter-v0.15.1) (2026-10-18)


### Bug Fixes

* **flaky-test-hunter:** drop the inputless weekly sweep and open real tracking issues ([#13155](https://github.com/JiRaska/open-bank-oss/issues/13155)) ([5fd2d53](https://github.com/JiRaska/open-bank-oss/commit/5fd2d5368e48e2f225b0bde1518b52d2b354a209))

## [0.15.0](https://github.com/JiRaska/open-bank-oss/compare/flaky-test-hunter-v0.14.8...flaky-test-hunter-v0.15.0) (2026-10-16)


### Features

* **agent-service:** record merges and stage gated development ([#12883](https://github.com/JiRaska/open-bank-oss/issues/12883)) ([86de551](https://github.com/JiRaska/open-bank-oss/commit/86de551e12b23564b6addce940508be73339e94c))

## [0.14.8](https://github.com/JiRaska/open-bank-oss/compare/flaky-test-hunter-v0.14.7...flaky-test-hunter-v0.14.8) (2026-10-14)


### Bug Fixes

* audit follow-ups 4-12 — live rules.yaml reads, timeout/pool gates, ADR staleness gate, coverage floors ([#12773](https://github.com/JiRaska/open-bank-oss/issues/12773)) ([09377e6](https://github.com/JiRaska/open-bank-oss/commit/09377e6fe51a06df94b5ad8040c5cc1478c3d416))

## [0.14.7](https://github.com/JiRaska/open-bank-oss/compare/flaky-test-hunter-v0.14.6...flaky-test-hunter-v0.14.7) (2026-10-12)


### Bug Fixes

* **egress:** allow-list third-party hosts and bound in-cluster HTTP responses ([#11740](https://github.com/JiRaska/open-bank-oss/issues/11740)) ([d81d1d8](https://github.com/JiRaska/open-bank-oss/commit/d81d1d8e362f49be4883bfca884f967c742de5d0))

## [0.14.6](https://github.com/JiRaska/open-bank-oss/compare/flaky-test-hunter-v0.14.5...flaky-test-hunter-v0.14.6) (2026-10-04)


### Bug Fixes

* **docs:** keep every runnable service documentation current ([#11989](https://github.com/JiRaska/open-bank-oss/issues/11989)) ([88b6e08](https://github.com/JiRaska/open-bank-oss/commit/88b6e087386cd885badf22f75cc4694faa0f30bd))

## [0.14.5](https://github.com/JiRaska/open-bank-oss/compare/flaky-test-hunter-v0.14.4...flaky-test-hunter-v0.14.5) (2026-09-29)


### Security

* **fleet:** scope OIDC TLS verification=none to %dev and gate it ([#10870](https://github.com/JiRaska/open-bank-oss/issues/10870)) ([cf7aa55](https://github.com/JiRaska/open-bank-oss/commit/cf7aa5528809917ccb7e4a94d80f25b2d136c7b4))

## [0.14.4](https://github.com/JiRaska/open-bank-oss/compare/flaky-test-hunter-v0.14.3...flaky-test-hunter-v0.14.4) (2026-09-02)


### Bug Fixes

* **flaky-test-hunter:** make operator admission idempotent ([#8142](https://github.com/JiRaska/open-bank-oss/issues/8142)) ([9fe0f7d](https://github.com/JiRaska/open-bank-oss/commit/9fe0f7d895439df0529954a283f8c5a43c18a8a4))

## [0.14.3](https://github.com/JiRaska/open-bank-oss/compare/flaky-test-hunter-v0.14.2...flaky-test-hunter-v0.14.3) (2026-09-01)


### Bug Fixes

* **flaky-test-hunter:** reject a null array element with 400 instead of 500 ([#7994](https://github.com/JiRaska/open-bank-oss/issues/7994)) ([5c29732](https://github.com/JiRaska/open-bank-oss/commit/5c29732654d46781e08be0fa853028a8b0a37fb9))

## [0.14.2](https://github.com/JiRaska/open-bank-oss/compare/flaky-test-hunter-v0.14.1...flaky-test-hunter-v0.14.2) (2026-08-30)


### Bug Fixes

* **test-intelligence:** expose deterministic fleet gaps ([938f031](https://github.com/JiRaska/open-bank-oss/commit/938f03118ec1d5fcaa481f4c684a70c2f143360d))

## [0.14.1](https://github.com/JiRaska/open-bank-oss/compare/flaky-test-hunter-v0.14.0...flaky-test-hunter-v0.14.1) (2026-08-27)


### Performance

* **flaky-test-hunter:** add read-path smoke coverage ([#7374](https://github.com/JiRaska/open-bank-oss/issues/7374)) ([b93d00d](https://github.com/JiRaska/open-bank-oss/commit/b93d00d3ab19f3705b87212ab0ce60cfd1119f6f))

## [0.14.0](https://github.com/JiRaska/open-bank-oss/compare/flaky-test-hunter-v0.13.0...flaky-test-hunter-v0.14.0) (2026-08-26)


### Features

* **flaky-test-hunter:** detect unterminated testcontainers ([#7152](https://github.com/JiRaska/open-bank-oss/issues/7152)) ([44ac456](https://github.com/JiRaska/open-bank-oss/commit/44ac4562a52eaa9793eac9dc4996db95c21f5cd8))

## [0.13.0](https://github.com/JiRaska/open-bank-oss/compare/flaky-test-hunter-v0.12.0...flaky-test-hunter-v0.13.0) (2026-08-26)


### Features

* **testing:** unify governed Test Intelligence evidence ([#7062](https://github.com/JiRaska/open-bank-oss/issues/7062)) ([c95b0be](https://github.com/JiRaska/open-bank-oss/commit/c95b0bec85ae0afee625b872c777490006534faa))

## [0.12.0](https://github.com/JiRaska/open-bank-oss/compare/flaky-test-hunter-v0.11.0...flaky-test-hunter-v0.12.0) (2026-08-26)


### Features

* **libs-testing:** project executed trace contracts ([#7032](https://github.com/JiRaska/open-bank-oss/issues/7032)) ([54a076f](https://github.com/JiRaska/open-bank-oss/commit/54a076fd7760adba467f1b53ddacb67baca73085))

## [0.11.0](https://github.com/JiRaska/open-bank-oss/compare/flaky-test-hunter-v0.10.1...flaky-test-hunter-v0.11.0) (2026-08-26)


### Features

* **flaky-test-hunter:** analyze bounded flake history ([#7009](https://github.com/JiRaska/open-bank-oss/issues/7009)) ([efe51b0](https://github.com/JiRaska/open-bank-oss/commit/efe51b07ab0f03ae6dd227d84ad1b8dae42fe542))

## [0.10.1](https://github.com/JiRaska/open-bank-oss/compare/flaky-test-hunter-v0.10.0...flaky-test-hunter-v0.10.1) (2026-08-26)


### Bug Fixes

* **flaky-test-hunter:** surface failed evidence ([#6998](https://github.com/JiRaska/open-bank-oss/issues/6998)) ([f849536](https://github.com/JiRaska/open-bank-oss/commit/f8495368790c39002b481e5d3d5c156e85d4744e))

## [0.10.0](https://github.com/JiRaska/open-bank-oss/compare/flaky-test-hunter-v0.9.0...flaky-test-hunter-v0.10.0) (2026-08-24)


### Features

* **admin-ui:** consolidate test intelligence ([#6614](https://github.com/JiRaska/open-bank-oss/issues/6614)) ([0c61c39](https://github.com/JiRaska/open-bank-oss/commit/0c61c39ab9d9a5d6cf89e3db861cc6718245e85b))

## [0.9.0](https://github.com/JiRaska/open-bank-oss/compare/flaky-test-hunter-v0.8.1...flaky-test-hunter-v0.9.0) (2026-08-18)


### Features

* **admin-ui:** trigger bounded flaky test check ([#5497](https://github.com/JiRaska/open-bank-oss/issues/5497)) ([89f1a9f](https://github.com/JiRaska/open-bank-oss/commit/89f1a9fc3394d4d3a266880f107e6d89015bfbaf))

## [0.8.1](https://github.com/JiRaska/open-bank-oss/compare/flaky-test-hunter-v0.8.0...flaky-test-hunter-v0.8.1) (2026-08-18)


### Bug Fixes

* **flaky-test-hunter:** map GITHUB_TOKEN env into the config the adapter reads ([#5475](https://github.com/JiRaska/open-bank-oss/issues/5475)) ([c6c927d](https://github.com/JiRaska/open-bank-oss/commit/c6c927dbbd80c8521df3b8f337f7138f7f251979))

## [0.8.0](https://github.com/JiRaska/open-bank-oss/compare/flaky-test-hunter-v0.7.0...flaky-test-hunter-v0.8.0) (2026-08-17)


### Features

* **flaky-test-hunter:** wire AI-attributed audit + adapter contract proof for the GitHub PR path ([#5326](https://github.com/JiRaska/open-bank-oss/issues/5326)) ([9758e8c](https://github.com/JiRaska/open-bank-oss/commit/9758e8c1b66f3fedd8ed791af372168bd12551ed)), closes [#5281](https://github.com/JiRaska/open-bank-oss/issues/5281)

## [0.7.0](https://github.com/JiRaska/open-bank-oss/compare/flaky-test-hunter-v0.6.0...flaky-test-hunter-v0.7.0) (2026-08-17)


### Features

* **flaky-test-hunter:** add bounded development PR path ([#5289](https://github.com/JiRaska/open-bank-oss/issues/5289)) ([66e02f0](https://github.com/JiRaska/open-bank-oss/commit/66e02f0e6cf95f50fe78b310d4c31b3a305bb387))

## [0.6.0](https://github.com/JiRaska/open-bank-oss/compare/flaky-test-hunter-v0.5.0...flaky-test-hunter-v0.6.0) (2026-08-06)


### Features

* **flaky-test-hunter:** register prompt registry and wire LlmDiagnosisAdapter to shared gateway ([#3810](https://github.com/JiRaska/open-bank-oss/issues/3810)) ([8b94785](https://github.com/JiRaska/open-bank-oss/commit/8b9478502942572d819d78f4ef32c8b8a2d16224))

## [0.5.0](https://github.com/JiRaska/open-bank-oss/compare/flaky-test-hunter-v0.4.0...flaky-test-hunter-v0.5.0) (2026-08-05)


### Features

* **scheduler:** register workflow liveness for second non-money-path batch (ADR-0237) ([#3739](https://github.com/JiRaska/open-bank-oss/issues/3739)) ([735e8bd](https://github.com/JiRaska/open-bank-oss/commit/735e8bdc12fbf541464aeb4f15ce767cb7866e78))

## [0.4.0](https://github.com/JiRaska/open-bank-oss/compare/flaky-test-hunter-v0.3.2...flaky-test-hunter-v0.4.0) (2026-08-02)


### Features

* **governance-auditor,release-steward,docs-truth-agent,authz-policy-auditor,flaky-test-hunter:** run the periodic sweep on a schedule, not only when asked ([#3500](https://github.com/JiRaska/open-bank-oss/issues/3500)) ([b2697d6](https://github.com/JiRaska/open-bank-oss/commit/b2697d6e85ef017b088e7cf2c9ba137702e1f2ce))

## [0.3.2](https://github.com/JiRaska/open-bank-oss/compare/flaky-test-hunter-v0.3.1...flaky-test-hunter-v0.3.2) (2026-08-02)


### Bug Fixes

* **infra:** make the per-service Dockerfiles honest, and keep them that way ([#3392](https://github.com/JiRaska/open-bank-oss/issues/3392)) ([21f2ff4](https://github.com/JiRaska/open-bank-oss/commit/21f2ff497fffb782162a5f8333ac6fff97d6c171)), closes [#3016](https://github.com/JiRaska/open-bank-oss/issues/3016)

## [0.3.1](https://github.com/JiRaska/open-bank-oss/compare/flaky-test-hunter-v0.3.0...flaky-test-hunter-v0.3.1) (2026-07-25)


### Bug Fixes

* **authz:** realm-issued role names across 9 services + enforce @RolesAllowed parity ([#2404](https://github.com/JiRaska/open-bank-oss/issues/2404)) ([#2418](https://github.com/JiRaska/open-bank-oss/issues/2418)) ([64a1f9b](https://github.com/JiRaska/open-bank-oss/commit/64a1f9be47bedbda5ffad876bb0394f404503821))

## [0.3.0](https://github.com/JiRaska/open-bank-oss/compare/flaky-test-hunter-v0.2.0...flaky-test-hunter-v0.3.0) (2026-07-16)


### Features

* **vop:** add Verification of Payee backend; give control-plane agents episodic memory ([#1195](https://github.com/JiRaska/open-bank-oss/issues/1195)) ([91460fc](https://github.com/JiRaska/open-bank-oss/commit/91460fcc62bb72f4a99953e51e90374597dda9c3))

## [0.2.0](https://github.com/JiRaska/open-bank-oss/compare/flaky-test-hunter-v0.1.0...flaky-test-hunter-v0.2.0) (2026-07-14)


### Features

* **flaky-test-hunter:** add ADR-0168 fleet-wide silent-test-failure detector agent ([#1040](https://github.com/JiRaska/open-bank-oss/issues/1040)) ([fca88f6](https://github.com/JiRaska/open-bank-oss/commit/fca88f6258319e4cc95630b5660b82e6489db2a5))


### Bug Fixes

* **account:** ktlintFormat AccountServiceLifecycleTest — Fleet lint red on main ([#480](https://github.com/JiRaska/open-bank-oss/issues/480)) ([37d303e](https://github.com/JiRaska/open-bank-oss/commit/37d303ef3e804f4cc30b79d8f0632ccfc2d942e7)), closes [#479](https://github.com/JiRaska/open-bank-oss/issues/479)
* **infra:** add the 6 new control/governance agents to auto-deploy fleet ([#1091](https://github.com/JiRaska/open-bank-oss/issues/1091)) ([ca311e0](https://github.com/JiRaska/open-bank-oss/commit/ca311e04e013862f91249b92709de61a0a09ae7c))

## Changelog
