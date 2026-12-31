# Changelog

All notable changes to this service are documented here.

## [0.8.0](https://github.com/JiRaska/open-bank-oss/compare/referral-service-v0.7.0...referral-service-v0.8.0) (2026-12-30)


### Features

* **gdpr:** prepare loyalty and referral erasure with test-only delivery ([#20344](https://github.com/JiRaska/open-bank-oss/issues/20344)) ([f4cc64f](https://github.com/JiRaska/open-bank-oss/commit/f4cc64f13a36b70f7f2badf440d14831cb8992c1))

## [0.7.0](https://github.com/JiRaska/open-bank-oss/compare/referral-service-v0.6.0...referral-service-v0.7.0) (2026-10-16)


### Features

* **referral,admin-ui,infra:** marketing self-serve MGM programs (create → approve → publish) ([#13000](https://github.com/JiRaska/open-bank-oss/issues/13000)) ([feee4f3](https://github.com/JiRaska/open-bank-oss/commit/feee4f3b3c751f7f38622d7a40062355b274d70f))

## [0.6.0](https://github.com/JiRaska/open-bank-oss/compare/referral-service-v0.5.3...referral-service-v0.6.0) (2026-10-14)


### Features

* **referral:** shareable referral link e2e + activate referral-service on sandbox ([#12813](https://github.com/JiRaska/open-bank-oss/issues/12813)) ([b2e006a](https://github.com/JiRaska/open-bank-oss/commit/b2e006aca9f2485e08599f5d782fbc86485a7270))

## [0.5.3](https://github.com/JiRaska/open-bank-oss/compare/referral-service-v0.5.2...referral-service-v0.5.3) (2026-10-14)


### Bug Fixes

* audit follow-ups 4-12 — live rules.yaml reads, timeout/pool gates, ADR staleness gate, coverage floors ([#12773](https://github.com/JiRaska/open-bank-oss/issues/12773)) ([09377e6](https://github.com/JiRaska/open-bank-oss/commit/09377e6fe51a06df94b5ad8040c5cc1478c3d416))

## [0.5.2](https://github.com/JiRaska/open-bank-oss/compare/referral-service-v0.5.1...referral-service-v0.5.2) (2026-10-04)


### Bug Fixes

* **docs:** keep every runnable service documentation current ([#11989](https://github.com/JiRaska/open-bank-oss/issues/11989)) ([88b6e08](https://github.com/JiRaska/open-bank-oss/commit/88b6e087386cd885badf22f75cc4694faa0f30bd))

## [0.5.1](https://github.com/JiRaska/open-bank-oss/compare/referral-service-v0.5.0...referral-service-v0.5.1) (2026-10-02)


### Performance

* **case-coordinator,kyb,wealth,referral:** kernel outbox v2 repository (ADR-0327 phase 2) ([#11755](https://github.com/JiRaska/open-bank-oss/issues/11755)) ([20e52ee](https://github.com/JiRaska/open-bank-oss/commit/20e52ee64073aa8519596283ae6ede81c681aea8))

## [0.5.0](https://github.com/JiRaska/open-bank-oss/compare/referral-service-v0.4.1...referral-service-v0.5.0) (2026-09-29)


### Features

* **referral:** qualify invites from account-opened facts at event or attribution time ([#10010](https://github.com/JiRaska/open-bank-oss/issues/10010)) ([a93812b](https://github.com/JiRaska/open-bank-oss/commit/a93812ba1895362b910ad6e3aa6446deab55e501))

## [0.4.1](https://github.com/JiRaska/open-bank-oss/compare/referral-service-v0.4.0...referral-service-v0.4.1) (2026-09-29)


### Security

* **fleet:** scope OIDC TLS verification=none to %dev and gate it ([#10870](https://github.com/JiRaska/open-bank-oss/issues/10870)) ([cf7aa55](https://github.com/JiRaska/open-bank-oss/commit/cf7aa5528809917ccb7e4a94d80f25b2d136c7b4))

## [0.4.0](https://github.com/JiRaska/open-bank-oss/compare/referral-service-v0.3.0...referral-service-v0.4.0) (2026-09-13)


### Features

* **referral:** list a referrer's own invites and classify conflicts ([#9964](https://github.com/JiRaska/open-bank-oss/issues/9964)) ([5651ac8](https://github.com/JiRaska/open-bank-oss/commit/5651ac8b0fc912c6179a91c67fa4af805262f212))

## [0.3.0](https://github.com/JiRaska/open-bank-oss/compare/referral-service-v0.2.0...referral-service-v0.3.0) (2026-09-13)


### Features

* **referral:** re-land the published MGM programme catalogue ([#9866](https://github.com/JiRaska/open-bank-oss/issues/9866)) ([905d653](https://github.com/JiRaska/open-bank-oss/commit/905d65319a182b689192b6ce1907885195258065))

## [0.2.0](https://github.com/JiRaska/open-bank-oss/compare/referral-service-v0.1.0...referral-service-v0.2.0) (2026-08-22)


### Features

* **referral:** add governed fixed-reward MGM slice ([#5979](https://github.com/JiRaska/open-bank-oss/issues/5979)) ([f41b037](https://github.com/JiRaska/open-bank-oss/commit/f41b037c93ae6da74f78c702b99b7da58c340f23))

## 0.1.0

- Add governed, fixed-reward referral lifecycle and ledger boundary contract.
