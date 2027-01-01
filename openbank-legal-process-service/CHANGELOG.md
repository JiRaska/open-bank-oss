# Changelog

## [0.6.9](https://github.com/JiRaska/open-bank-oss/compare/legal-process-service-v0.6.8...legal-process-service-v0.6.9) (2027-01-01)


### Security

* **legal-process:** compare the token subject in two-person decisions ([#20909](https://github.com/JiRaska/open-bank-oss/issues/20909)) ([b4e2dab](https://github.com/JiRaska/open-bank-oss/commit/b4e2dabcd4d7191db8b17262f5b537e658a03b44))

## [0.6.8](https://github.com/JiRaska/open-bank-oss/compare/legal-process-service-v0.6.7...legal-process-service-v0.6.8) (2026-12-30)


### Security

* **legal-process:** extend admin elevation to account, balance and restricted legal matters ([#20329](https://github.com/JiRaska/open-bank-oss/issues/20329)) ([155ba48](https://github.com/JiRaska/open-bank-oss/commit/155ba48f11b9e4f7222eb4c650f4be04773a1022))

## [0.6.7](https://github.com/JiRaska/open-bank-oss/compare/legal-process-service-v0.6.6...legal-process-service-v0.6.7) (2026-12-28)


### Security

* **account:** accept a legal-process-verified admin elevation in account and balance ([#20558](https://github.com/JiRaska/open-bank-oss/issues/20558)) ([eb37b9d](https://github.com/JiRaska/open-bank-oss/commit/eb37b9d5a4f3e7054005e2625e9b6d117f4a9d00))

## [0.6.6](https://github.com/JiRaska/open-bank-oss/compare/legal-process-service-v0.6.5...legal-process-service-v0.6.6) (2026-12-26)


### Security

* **legal-process:** reject and list pending admin elevations, verify them for other services ([#20353](https://github.com/JiRaska/open-bank-oss/issues/20353)) ([07145dc](https://github.com/JiRaska/open-bank-oss/commit/07145dcb0e73bbd2450ef4846afd3a9d213f29c3))

## [0.6.5](https://github.com/JiRaska/open-bank-oss/compare/legal-process-service-v0.6.4...legal-process-service-v0.6.5) (2026-12-19)


### Security

* **legal-process:** just-in-time admin elevation into legal roles (ADR-0406) ([#18805](https://github.com/JiRaska/open-bank-oss/issues/18805)) ([49e3185](https://github.com/JiRaska/open-bank-oss/commit/49e31850d195b704b76f5f9b9e1cca19d25238a3))

## [0.6.4](https://github.com/JiRaska/open-bank-oss/compare/legal-process-service-v0.6.3...legal-process-service-v0.6.4) (2026-12-18)


### Bug Fixes

* **lending:** emit loan.stage_changed eventType and close trace and Pact evidence gaps ([#19034](https://github.com/JiRaska/open-bank-oss/issues/19034)) ([ca08969](https://github.com/JiRaska/open-bank-oss/commit/ca089694441c62b57a52c89030dfcd420dfa50be))

## [0.6.3](https://github.com/JiRaska/open-bank-oss/compare/legal-process-service-v0.6.2...legal-process-service-v0.6.3) (2026-12-16)


### Bug Fixes

* **legal-process:** declare trace-contract test heap ([#19036](https://github.com/JiRaska/open-bank-oss/issues/19036)) ([b267d54](https://github.com/JiRaska/open-bank-oss/commit/b267d54d5980029924c722b7a6e26aaab89b8219))

## [0.6.2](https://github.com/JiRaska/open-bank-oss/compare/legal-process-service-v0.6.1...legal-process-service-v0.6.2) (2026-12-15)


### Bug Fixes

* **legal-process:** restore the service and streamline the admin workspace ([#18870](https://github.com/JiRaska/open-bank-oss/issues/18870)) ([ac84e31](https://github.com/JiRaska/open-bank-oss/commit/ac84e314fb4dfa42501cdce9f1f85b51770f8444))

## [0.6.1](https://github.com/JiRaska/open-bank-oss/compare/legal-process-service-v0.6.0...legal-process-service-v0.6.1) (2026-12-14)


### Bug Fixes

* **legal-process:** restore startup with a named OIDC client ([#18878](https://github.com/JiRaska/open-bank-oss/issues/18878)) ([f26f7f6](https://github.com/JiRaska/open-bank-oss/commit/f26f7f67d94d8f9279c23c3d6fef1bea45728d10))

## [0.6.0](https://github.com/JiRaska/open-bank-oss/compare/legal-process-service-v0.5.0...legal-process-service-v0.6.0) (2026-12-13)


### Features

* **legal-process:** emit case restrictions to ledger and snapshots ([#18776](https://github.com/JiRaska/open-bank-oss/issues/18776)) ([c0ca410](https://github.com/JiRaska/open-bank-oss/commit/c0ca410868fe3b2121c700f13b789cb783f02b2d))

## [0.5.0](https://github.com/JiRaska/open-bank-oss/compare/legal-process-service-v0.4.0...legal-process-service-v0.5.0) (2026-12-13)


### Features

* **legal-process:** send §304c(1) court notifications for protected accounts ([#18741](https://github.com/JiRaska/open-bank-oss/issues/18741)) ([822cace](https://github.com/JiRaska/open-bank-oss/commit/822cace69a49d9e21e07e9f85e6cbf5eed616f9e))

## [0.4.0](https://github.com/JiRaska/open-bank-oss/compare/legal-process-service-v0.3.0...legal-process-service-v0.4.0) (2026-12-13)


### Features

* **legal-process:** measure ADR-0397 D8 legal KPIs and alert on deadline risk ([#18737](https://github.com/JiRaska/open-bank-oss/issues/18737)) ([a971ce9](https://github.com/JiRaska/open-bank-oss/commit/a971ce964da782348a6663985b703935f3eba5ca))

## [0.3.0](https://github.com/JiRaska/open-bank-oss/compare/legal-process-service-v0.2.2...legal-process-service-v0.3.0) (2026-12-12)


### Features

* **legal-process:** add consistent legal case and instrument core ([#18574](https://github.com/JiRaska/open-bank-oss/issues/18574)) ([7e506ae](https://github.com/JiRaska/open-bank-oss/commit/7e506ae0a319bb699b2f2da82d623eba2b4e4108))

## [0.2.2](https://github.com/JiRaska/open-bank-oss/compare/legal-process-service-v0.2.1...legal-process-service-v0.2.2) (2026-12-10)


### Bug Fixes

* **legal-process:** compile provider Pact tests with main friends ([#18505](https://github.com/JiRaska/open-bank-oss/issues/18505)) ([d7b0078](https://github.com/JiRaska/open-bank-oss/commit/d7b00788accf3bbf5a9fad11ca11e8be630d165b))

## [0.2.1](https://github.com/JiRaska/open-bank-oss/compare/legal-process-service-v0.2.0...legal-process-service-v0.2.1) (2026-12-10)


### Bug Fixes

* **account:** revalidate protected-account court evidence ([#18440](https://github.com/JiRaska/open-bank-oss/issues/18440)) ([9cb57f5](https://github.com/JiRaska/open-bank-oss/commit/9cb57f5eb2ae954785791aec36f88b55428d0338))

## [0.2.0](https://github.com/JiRaska/open-bank-oss/compare/legal-process-service-v0.1.0...legal-process-service-v0.2.0) (2026-12-05)


### Features

* **legal-process:** four-eyes ISDS replies to authorities with scoped disclosure and WORM evidence ([#18074](https://github.com/JiRaska/open-bank-oss/issues/18074)) ([3fe8749](https://github.com/JiRaska/open-bank-oss/commit/3fe87498d64dfc8a7137c3022482506152fa1d60))
* **legal-process:** ISDS intake service with verified signatures and delivery tracking ([#18064](https://github.com/JiRaska/open-bank-oss/issues/18064)) ([090e3f6](https://github.com/JiRaska/open-bank-oss/commit/090e3f63e68f28c160793cbe717c9144da4c84ee))

## Changelog
