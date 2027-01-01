# Changelog

## [0.14.0](https://github.com/JiRaska/open-bank-oss/compare/kyb-service-v0.13.0...kyb-service-v0.14.0) (2027-01-01)


### Features

* **factoring-service:** let a granted company read its own invoices ([#20951](https://github.com/JiRaska/open-bank-oss/issues/20951)) ([c00a319](https://github.com/JiRaska/open-bank-oss/commit/c00a31922df1c63f399c5a2613a4a70de98f00d3))

## [0.13.0](https://github.com/JiRaska/open-bank-oss/compare/kyb-service-v0.12.2...kyb-service-v0.13.0) (2026-12-30)


### Features

* **factoring-service:** review debtor limits independently and show verified company exposure ([#20757](https://github.com/JiRaska/open-bank-oss/issues/20757)) ([0975d7b](https://github.com/JiRaska/open-bank-oss/commit/0975d7b893efe84f6e0fefe125af2114dd7b763f))

## [0.12.2](https://github.com/JiRaska/open-bank-oss/compare/kyb-service-v0.12.1...kyb-service-v0.12.2) (2026-12-23)


### Bug Fixes

* **kyb:** refuse a customer-edge call that omits the party header ([#20247](https://github.com/JiRaska/open-bank-oss/issues/20247)) ([64630c3](https://github.com/JiRaska/open-bank-oss/commit/64630c39083bffc8a3e28447073929759725fecb))

## [0.12.1](https://github.com/JiRaska/open-bank-oss/compare/kyb-service-v0.12.0...kyb-service-v0.12.1) (2026-12-14)


### Bug Fixes

* **kyb:** reject Czech VAT identifiers with future birth dates ([#18810](https://github.com/JiRaska/open-bank-oss/issues/18810)) ([ebc90fd](https://github.com/JiRaska/open-bank-oss/commit/ebc90fd7b5cb5d00b722921f817c828dc9667f41))

## [0.12.0](https://github.com/JiRaska/open-bank-oss/compare/kyb-service-v0.11.6...kyb-service-v0.12.0) (2026-12-01)


### Features

* **delegation:** pin the statutory KYB authority contract ([#15708](https://github.com/JiRaska/open-bank-oss/issues/15708)) ([1cb58d4](https://github.com/JiRaska/open-bank-oss/commit/1cb58d413c78a4d0cf2a2ab28061728ab6c0b9c5))

## [0.11.6](https://github.com/JiRaska/open-bank-oss/compare/kyb-service-v0.11.5...kyb-service-v0.11.6) (2026-11-28)


### Bug Fixes

* **kyb:** serve private authority checks over mutual TLS ([#15705](https://github.com/JiRaska/open-bank-oss/issues/15705)) ([999028b](https://github.com/JiRaska/open-bank-oss/commit/999028b332b5850ea11eb3837fbe424def796ff4))

## [0.11.5](https://github.com/JiRaska/open-bank-oss/compare/kyb-service-v0.11.4...kyb-service-v0.11.5) (2026-11-23)


### Security

* **kyb:** repair scanner coverage and harden alert sources ([#17149](https://github.com/JiRaska/open-bank-oss/issues/17149)) ([ac0332b](https://github.com/JiRaska/open-bank-oss/commit/ac0332b9dc593ca12ed173898a21f9ef8277dbf8))

## [0.11.4](https://github.com/JiRaska/open-bank-oss/compare/kyb-service-v0.11.3...kyb-service-v0.11.4) (2026-11-20)


### Bug Fixes

* **kyb:** check-digit rules for SK VAT, SIREN and the remaining EU member states (refs [#16774](https://github.com/JiRaska/open-bank-oss/issues/16774), [#16748](https://github.com/JiRaska/open-bank-oss/issues/16748)) ([#16887](https://github.com/JiRaska/open-bank-oss/issues/16887)) ([e46fa46](https://github.com/JiRaska/open-bank-oss/commit/e46fa4640783e1ffb353c920669e2cadcf7a874c))

## [0.11.3](https://github.com/JiRaska/open-bank-oss/compare/kyb-service-v0.11.2...kyb-service-v0.11.3) (2026-11-20)


### Bug Fixes

* **kyb:** validate CZ DIČ and EU VAT check digits ([#16771](https://github.com/JiRaska/open-bank-oss/issues/16771)) ([61a5464](https://github.com/JiRaska/open-bank-oss/commit/61a546479e4d181ba7bb0917cf4af738c1e18b8c))

## [0.11.2](https://github.com/JiRaska/open-bank-oss/compare/kyb-service-v0.11.1...kyb-service-v0.11.2) (2026-11-16)


### Bug Fixes

* **fx,interest,kyb:** reload outbound mTLS client certificates ([#16414](https://github.com/JiRaska/open-bank-oss/issues/16414)) ([afceb60](https://github.com/JiRaska/open-bank-oss/commit/afceb607acaadd6a5d4e44619795f5fabf18f63c))

## [0.11.1](https://github.com/JiRaska/open-bank-oss/compare/kyb-service-v0.11.0...kyb-service-v0.11.1) (2026-11-15)


### Bug Fixes

* **kyb:** screen related parties with registration country, birth date and nationality ([#16215](https://github.com/JiRaska/open-bank-oss/issues/16215)) ([dfba096](https://github.com/JiRaska/open-bank-oss/commit/dfba0963ba2070d605dfb2757015a4859eae3f36))

## [0.11.0](https://github.com/JiRaska/open-bank-oss/compare/kyb-service-v0.10.0...kyb-service-v0.11.0) (2026-11-14)


### Features

* **kyb:** publish verified statutory representation rules ([#15662](https://github.com/JiRaska/open-bank-oss/issues/15662)) ([3e1956f](https://github.com/JiRaska/open-bank-oss/commit/3e1956fab5bc3cc9c83adffcc5351ddf1172289e))

## [0.10.0](https://github.com/JiRaska/open-bank-oss/compare/kyb-service-v0.9.0...kyb-service-v0.10.0) (2026-11-13)


### Features

* **kyb:** keep approved business cases under ongoing sanctions monitoring ([#15989](https://github.com/JiRaska/open-bank-oss/issues/15989)) ([daa6829](https://github.com/JiRaska/open-bank-oss/commit/daa6829c02fc75f2bcec673b3a2a8e1bce6605a9))

## [0.9.0](https://github.com/JiRaska/open-bank-oss/compare/kyb-service-v0.8.5...kyb-service-v0.9.0) (2026-11-13)


### Features

* **kyb:** screen the entity and its related parties, and gate approval on it ([#15768](https://github.com/JiRaska/open-bank-oss/issues/15768)) ([f5dc9e5](https://github.com/JiRaska/open-bank-oss/commit/f5dc9e586d7d46ed5a788f375414728400cf5174))

## [0.8.5](https://github.com/JiRaska/open-bank-oss/compare/kyb-service-v0.8.4...kyb-service-v0.8.5) (2026-10-14)


### Bug Fixes

* audit follow-ups 4-12 — live rules.yaml reads, timeout/pool gates, ADR staleness gate, coverage floors ([#12773](https://github.com/JiRaska/open-bank-oss/issues/12773)) ([09377e6](https://github.com/JiRaska/open-bank-oss/commit/09377e6fe51a06df94b5ad8040c5cc1478c3d416))

## [0.8.4](https://github.com/JiRaska/open-bank-oss/compare/kyb-service-v0.8.3...kyb-service-v0.8.4) (2026-10-04)


### Bug Fixes

* **docs:** keep every runnable service documentation current ([#11989](https://github.com/JiRaska/open-bank-oss/issues/11989)) ([88b6e08](https://github.com/JiRaska/open-bank-oss/commit/88b6e087386cd885badf22f75cc4694faa0f30bd))

## [0.8.3](https://github.com/JiRaska/open-bank-oss/compare/kyb-service-v0.8.2...kyb-service-v0.8.3) (2026-10-02)


### Performance

* **case-coordinator,kyb,wealth,referral:** kernel outbox v2 repository (ADR-0327 phase 2) ([#11755](https://github.com/JiRaska/open-bank-oss/issues/11755)) ([20e52ee](https://github.com/JiRaska/open-bank-oss/commit/20e52ee64073aa8519596283ae6ede81c681aea8))

## [0.8.2](https://github.com/JiRaska/open-bank-oss/compare/kyb-service-v0.8.1...kyb-service-v0.8.2) (2026-09-29)


### Security

* **fleet:** scope OIDC TLS verification=none to %dev and gate it ([#10870](https://github.com/JiRaska/open-bank-oss/issues/10870)) ([cf7aa55](https://github.com/JiRaska/open-bank-oss/commit/cf7aa5528809917ccb7e4a94d80f25b2d136c7b4))

## [0.8.1](https://github.com/JiRaska/open-bank-oss/compare/kyb-service-v0.8.0...kyb-service-v0.8.1) (2026-09-23)


### Security

* **aml:** own M2M identities for the remaining writers ([#10486](https://github.com/JiRaska/open-bank-oss/issues/10486) batch 3) ([#10540](https://github.com/JiRaska/open-bank-oss/issues/10540)) ([b6c829a](https://github.com/JiRaska/open-bank-oss/commit/b6c829a5e2ddcc41c62ad4aac9c58d5b481c676f))

## [0.8.0](https://github.com/JiRaska/open-bank-oss/compare/kyb-service-v0.7.0...kyb-service-v0.8.0) (2026-09-19)


### Features

* **kyb:** give the sandbox demo company a second jednatel acting jointly ([#10349](https://github.com/JiRaska/open-bank-oss/issues/10349)) ([3ab9e43](https://github.com/JiRaska/open-bank-oss/commit/3ab9e43e793370c156828553f3c0b73422edfa6a)), closes [#10281](https://github.com/JiRaska/open-bank-oss/issues/10281)

## [0.7.0](https://github.com/JiRaska/open-bank-oss/compare/kyb-service-v0.6.0...kyb-service-v0.7.0) (2026-09-17)


### Features

* **kyb:** preserve PSC source evidence and completeness ([#10242](https://github.com/JiRaska/open-bank-oss/issues/10242)) ([ab45286](https://github.com/JiRaska/open-bank-oss/commit/ab452866569c13cc5c2facb0922cc986d570e209))

## [0.6.0](https://github.com/JiRaska/open-bank-oss/compare/kyb-service-v0.5.0...kyb-service-v0.6.0) (2026-09-17)


### Features

* **kyb:** collect AML answers and sign the business agreement with SCA ([#10199](https://github.com/JiRaska/open-bank-oss/issues/10199)) ([8d5a644](https://github.com/JiRaska/open-bank-oss/commit/8d5a64401ffcd80980d9b759c1d21ec9eaa97e97))

## [0.5.0](https://github.com/JiRaska/open-bank-oss/compare/kyb-service-v0.4.0...kyb-service-v0.5.0) (2026-09-17)


### Features

* **kyb:** confirm a single-member representation rule automatically ([#10169](https://github.com/JiRaska/open-bank-oss/issues/10169)) ([10ded65](https://github.com/JiRaska/open-bank-oss/commit/10ded65f3e33a5e6c4bdf914e20c2c8b6d454bc5)), closes [#9711](https://github.com/JiRaska/open-bank-oss/issues/9711)

## [0.4.0](https://github.com/JiRaska/open-bank-oss/compare/kyb-service-v0.3.0...kyb-service-v0.4.0) (2026-09-14)


### Features

* **kyb:** bind the initiator to their verified identity, and add a sandbox demo company ([#10059](https://github.com/JiRaska/open-bank-oss/issues/10059)) ([545c744](https://github.com/JiRaska/open-bank-oss/commit/545c744be77662f22be40a6e7c392e2f9a2529d9))

## [0.3.0](https://github.com/JiRaska/open-bank-oss/compare/kyb-service-v0.2.0...kyb-service-v0.3.0) (2026-09-13)


### Features

* **kyb:** a human confirms the representation rule, per IČO — no agreement bound by a parser ([#9710](https://github.com/JiRaska/open-bank-oss/issues/9710)) ([995fa19](https://github.com/JiRaska/open-bank-oss/commit/995fa19ea1c1246407047eb16eb64a287b470a53))
* **kyb:** find a company by name and town, not only by ICO ([#9708](https://github.com/JiRaska/open-bank-oss/issues/9708)) ([8430d6d](https://github.com/JiRaska/open-bank-oss/commit/8430d6d2844af4897bab1bc87e95197e88e9094d))


### Bug Fixes

* **kyb:** guard kyb_outbox created_at plausibility at INSERT ([#9313](https://github.com/JiRaska/open-bank-oss/issues/9313)) ([6c86bdd](https://github.com/JiRaska/open-bank-oss/commit/6c86bdd553a3b8bc034e5aecdabe92456a8f396d))
* **kyb:** publish requiredSignerRoles, the last request-schema gap in the fleet ([#9886](https://github.com/JiRaska/open-bank-oss/issues/9886)) ([b15ed77](https://github.com/JiRaska/open-bank-oss/commit/b15ed77913531afbf79d66906861849959c2affe)), closes [#8828](https://github.com/JiRaska/open-bank-oss/issues/8828)
* **kyb:** unparseable declared legal form class throws, never silently OTHER ([#9415](https://github.com/JiRaska/open-bank-oss/issues/9415)) ([bcb405d](https://github.com/JiRaska/open-bank-oss/commit/bcb405de4bc679e3363117e4de149af84b0dc8e1))
* **party:** preserve statutory signature quorum ([#9391](https://github.com/JiRaska/open-bank-oss/issues/9391)) ([4a79a3b](https://github.com/JiRaska/open-bank-oss/commit/4a79a3b0d71fed27ae117600d8ab4af15ef11a80))

## [0.2.0](https://github.com/JiRaska/open-bank-oss/compare/kyb-service-v0.1.0...kyb-service-v0.2.0) (2026-09-08)


### Features

* **kyb:** GB country pack, Companies House register and the UK PSC beneficial-ownership adapter ([#8879](https://github.com/JiRaska/open-bank-oss/issues/8879)) ([b353765](https://github.com/JiRaska/open-bank-oss/commit/b353765fb807e8153fb97d6d708fdd59ee733cc4))
* **kyb:** legal-entity onboarding, representation mandates and profile switching (ADR-0284) ([#8863](https://github.com/JiRaska/open-bank-oss/issues/8863)) ([3766d3d](https://github.com/JiRaska/open-bank-oss/commit/3766d3de2281dbeb17e0b7a6a4e6c754988d1145))


### Bug Fixes

* **kyb:** unknown case-status filter is a 400, not the MANUAL_REVIEW list ([#9040](https://github.com/JiRaska/open-bank-oss/issues/9040)) ([3cccbff](https://github.com/JiRaska/open-bank-oss/commit/3cccbff94010540e37c73bf5524168371b46ca30))
