# Changelog

## [0.25.0](https://github.com/JiRaska/open-bank-oss/compare/aml-service-v0.24.0...aml-service-v0.25.0) (2027-01-02)


### Features

* **aml:** open cases for held SEPA payments ([#20895](https://github.com/JiRaska/open-bank-oss/issues/20895)) ([afe35db](https://github.com/JiRaska/open-bank-oss/commit/afe35dbf6e6e6a2ef48b37d825b7dd5ec15b4997))

## [0.24.0](https://github.com/JiRaska/open-bank-oss/compare/aml-service-v0.23.0...aml-service-v0.24.0) (2026-12-28)


### Features

* **swift:** let two people resolve held MT103 messages ([#20678](https://github.com/JiRaska/open-bank-oss/issues/20678)) ([80d7881](https://github.com/JiRaska/open-bank-oss/commit/80d788108eece7715b9aa661fd9fd95d238798d2))

## [0.23.0](https://github.com/JiRaska/open-bank-oss/compare/aml-service-v0.22.0...aml-service-v0.23.0) (2026-12-18)


### Features

* **aml:** record the FAU receipt hash on a filed STR ([#19278](https://github.com/JiRaska/open-bank-oss/issues/19278)) ([d582784](https://github.com/JiRaska/open-bank-oss/commit/d582784ca62f2d12764efc43f73d2d1d1944b5c6))

## [0.22.0](https://github.com/JiRaska/open-bank-oss/compare/aml-service-v0.21.4...aml-service-v0.22.0) (2026-12-11)


### Features

* **aml,fraud:** verify optional ML-DSA-87 half of the shadow epoch signature ([#18560](https://github.com/JiRaska/open-bank-oss/issues/18560)) ([383ea2f](https://github.com/JiRaska/open-bank-oss/commit/383ea2f95c94fd7293049a0e4a16ee36095fffd8))

## [0.21.4](https://github.com/JiRaska/open-bank-oss/compare/aml-service-v0.21.3...aml-service-v0.21.4) (2026-12-08)


### Bug Fixes

* **fleet:** apply trace sampling ratios (batch 2 of 19) ([#18367](https://github.com/JiRaska/open-bank-oss/issues/18367)) ([44409f6](https://github.com/JiRaska/open-bank-oss/commit/44409f6e92ffd1f69f46538708a24f22ca68f42d))

## [0.21.3](https://github.com/JiRaska/open-bank-oss/compare/aml-service-v0.21.2...aml-service-v0.21.3) (2026-11-20)


### Bug Fixes

* **aml:** validate monitoring currencies with CurrencyCode ([#16769](https://github.com/JiRaska/open-bank-oss/issues/16769)) ([3e712d8](https://github.com/JiRaska/open-bank-oss/commit/3e712d85204cd19b25b66eedb8f5d1977394f5c2))

## [0.21.2](https://github.com/JiRaska/open-bank-oss/compare/aml-service-v0.21.1...aml-service-v0.21.2) (2026-11-16)


### Bug Fixes

* **account,agent,aml:** reload outbound mTLS client certificates ([#16411](https://github.com/JiRaska/open-bank-oss/issues/16411)) ([13b220e](https://github.com/JiRaska/open-bank-oss/commit/13b220ea13a8f2ab089bb698d6e36bbb0d1a01de))

## [0.21.1](https://github.com/JiRaska/open-bank-oss/compare/aml-service-v0.21.0...aml-service-v0.21.1) (2026-11-15)


### Bug Fixes

* **swift:** screen debtor and beneficiary against sanctions before MT103 release ([#16219](https://github.com/JiRaska/open-bank-oss/issues/16219)) ([1936798](https://github.com/JiRaska/open-bank-oss/commit/19367984d9c563abd7e71a69ca7dd326655eb0bf))

## [0.21.0](https://github.com/JiRaska/open-bank-oss/compare/aml-service-v0.20.0...aml-service-v0.21.0) (2026-11-14)


### Features

* **aml:** record which service owns a case's movement, from the authenticated caller ([#16168](https://github.com/JiRaska/open-bank-oss/issues/16168)) ([6bdd3c8](https://github.com/JiRaska/open-bank-oss/commit/6bdd3c83dd0c78a9a0f1eea07c9a0e7b7432c989))

## [0.20.0](https://github.com/JiRaska/open-bank-oss/compare/aml-service-v0.19.0...aml-service-v0.20.0) (2026-11-14)


### Features

* **aml:** open a case per held payment behind its off switch ([#16041](https://github.com/JiRaska/open-bank-oss/issues/16041)) ([e521803](https://github.com/JiRaska/open-bank-oss/commit/e521803a345b5841f831ffe01e9e5ee781ec9b9a))

## [0.19.0](https://github.com/JiRaska/open-bank-oss/compare/aml-service-v0.18.0...aml-service-v0.19.0) (2026-11-13)


### Features

* **aml:** persist immutable shadow pack epochs ([#15684](https://github.com/JiRaska/open-bank-oss/issues/15684)) ([791cbf1](https://github.com/JiRaska/open-bank-oss/commit/791cbf15681415671b6f01ac8c6c2fa7659c2320))

## [0.18.0](https://github.com/JiRaska/open-bank-oss/compare/aml-service-v0.17.0...aml-service-v0.18.0) (2026-11-13)


### Features

* **aml:** four-eyes flag on cases and the outcome vocabulary endpoint ([#15947](https://github.com/JiRaska/open-bank-oss/issues/15947)) ([d9db9f4](https://github.com/JiRaska/open-bank-oss/commit/d9db9f466ec97ad6094b54327a373c6f44a2a7b0))

## [0.17.0](https://github.com/JiRaska/open-bank-oss/compare/aml-service-v0.16.0...aml-service-v0.17.0) (2026-11-13)


### Features

* **aml:** four-eyes monitoring dispositions and the suspicious-transaction report (ADR-0371 slice 3) ([#15742](https://github.com/JiRaska/open-bank-oss/issues/15742)) ([4ab7b54](https://github.com/JiRaska/open-bank-oss/commit/4ab7b54e9ed2a60e23c831cc8151ee72d55d62d0))

## [0.16.0](https://github.com/JiRaska/open-bank-oss/compare/aml-service-v0.15.0...aml-service-v0.16.0) (2026-11-12)


### Features

* **aml:** evaluate the monitoring count pack in shadow (ADR-0371 slice 2) ([#15741](https://github.com/JiRaska/open-bank-oss/issues/15741)) ([0ba472d](https://github.com/JiRaska/open-bank-oss/commit/0ba472d8d24a976b2c293339317c253d270248c8))

## [0.15.0](https://github.com/JiRaska/open-bank-oss/compare/aml-service-v0.14.1...aml-service-v0.15.0) (2026-11-12)


### Features

* **aml:** record booked movements and count them per party (ADR-0371 slice 1) ([#15740](https://github.com/JiRaska/open-bank-oss/issues/15740)) ([c521c8e](https://github.com/JiRaska/open-bank-oss/commit/c521c8e53af07ffc55a926278fcdfa9ec7cfd8a9))

## [0.14.1](https://github.com/JiRaska/open-bank-oss/compare/aml-service-v0.14.0...aml-service-v0.14.1) (2026-11-09)


### Bug Fixes

* **aml:** reserve domestic fraud review case keys ([#15302](https://github.com/JiRaska/open-bank-oss/issues/15302)) ([dcd532d](https://github.com/JiRaska/open-bank-oss/commit/dcd532d5eb71f79b7d957036cb54518ad8337e8e))

## [0.14.0](https://github.com/JiRaska/open-bank-oss/compare/aml-service-v0.13.8...aml-service-v0.14.0) (2026-11-07)


### Features

* **domestic-payment:** release fraud holds from the analyst's AML case decision ([#15060](https://github.com/JiRaska/open-bank-oss/issues/15060)) ([4e7636d](https://github.com/JiRaska/open-bank-oss/commit/4e7636dbc48dcb1aa3df75f9d13df5b85223356e))

## [0.13.8](https://github.com/JiRaska/open-bank-oss/compare/aml-service-v0.13.7...aml-service-v0.13.8) (2026-10-29)


### Bug Fixes

* **aml:** publish high-risk oversight triggers ([#14151](https://github.com/JiRaska/open-bank-oss/issues/14151)) ([f7d1363](https://github.com/JiRaska/open-bank-oss/commit/f7d1363da164ac94e18dcc044be210b3d50a7ff5))

## [0.13.7](https://github.com/JiRaska/open-bank-oss/compare/aml-service-v0.13.6...aml-service-v0.13.7) (2026-10-26)


### Bug Fixes

* **fraud:** share the financial-crime vocabulary in openbank-libs-fincrime ([#13770](https://github.com/JiRaska/open-bank-oss/issues/13770)) ([bc45331](https://github.com/JiRaska/open-bank-oss/commit/bc4533123a2d8b52ba0b5e3bdfefaa91a712d6f2))

## [0.13.6](https://github.com/JiRaska/open-bank-oss/compare/aml-service-v0.13.5...aml-service-v0.13.6) (2026-10-14)


### Bug Fixes

* audit follow-ups 4-12 — live rules.yaml reads, timeout/pool gates, ADR staleness gate, coverage floors ([#12773](https://github.com/JiRaska/open-bank-oss/issues/12773)) ([09377e6](https://github.com/JiRaska/open-bank-oss/commit/09377e6fe51a06df94b5ad8040c5cc1478c3d416))

## [0.13.5](https://github.com/JiRaska/open-bank-oss/compare/aml-service-v0.13.4...aml-service-v0.13.5) (2026-10-14)


### Security

* **libs-runtime:** send OPA a verified service_account flag (phase 1 of 2) ([#12538](https://github.com/JiRaska/open-bank-oss/issues/12538)) ([3a8493a](https://github.com/JiRaska/open-bank-oss/commit/3a8493a7d8640b0baf252a879c1a908bd19587e2))

## [0.13.4](https://github.com/JiRaska/open-bank-oss/compare/aml-service-v0.13.3...aml-service-v0.13.4) (2026-10-13)


### Security

* **aml:** authenticate the API by bearer only on the mTLS listener ([#12529](https://github.com/JiRaska/open-bank-oss/issues/12529)) ([abb9c0c](https://github.com/JiRaska/open-bank-oss/commit/abb9c0c178a49f800f6c6e2127b6d5736828b88e))

## [0.13.3](https://github.com/JiRaska/open-bank-oss/compare/aml-service-v0.13.2...aml-service-v0.13.3) (2026-10-04)


### Security

* **aml:** add private-CA mTLS listener on 8443 ([#12089](https://github.com/JiRaska/open-bank-oss/issues/12089)) ([afe3153](https://github.com/JiRaska/open-bank-oss/commit/afe31531b683088362e68744c669c031f8bcabe8))

## [0.13.2](https://github.com/JiRaska/open-bank-oss/compare/aml-service-v0.13.1...aml-service-v0.13.2) (2026-10-03)


### Bug Fixes

* **libs:** scope idempotency keys per service and caller ([#11677](https://github.com/JiRaska/open-bank-oss/issues/11677)) ([f3a062a](https://github.com/JiRaska/open-bank-oss/commit/f3a062aba3d89a07d4a36b5118b1fda6d3012a93))


### Performance

* **loyalty,engagement,notification,aml,statement:** kernel outbox v2 repository (ADR-0327 phase 2) ([#11754](https://github.com/JiRaska/open-bank-oss/issues/11754)) ([3c804ab](https://github.com/JiRaska/open-bank-oss/commit/3c804ab9e0ec6cb46a1d6edaa472ee552d0a61c6))

## [0.13.1](https://github.com/JiRaska/open-bank-oss/compare/aml-service-v0.13.0...aml-service-v0.13.1) (2026-09-29)


### Security

* **fleet:** scope OIDC TLS verification=none to %dev and gate it ([#10870](https://github.com/JiRaska/open-bank-oss/issues/10870)) ([cf7aa55](https://github.com/JiRaska/open-bank-oss/commit/cf7aa5528809917ccb7e4a94d80f25b2d136c7b4))

## [0.13.0](https://github.com/JiRaska/open-bank-oss/compare/aml-service-v0.12.2...aml-service-v0.13.0) (2026-09-28)


### Features

* **aml:** bind case-create Idempotency-Key to a request fingerprint ([#10957](https://github.com/JiRaska/open-bank-oss/issues/10957)) ([580f6de](https://github.com/JiRaska/open-bank-oss/commit/580f6deb81500ec2e508cede63d059f1284dac0f))

## [0.12.2](https://github.com/JiRaska/open-bank-oss/compare/aml-service-v0.12.1...aml-service-v0.12.2) (2026-09-23)


### Security

* **aml:** own M2M identities for the remaining writers ([#10486](https://github.com/JiRaska/open-bank-oss/issues/10486) batch 3) ([#10540](https://github.com/JiRaska/open-bank-oss/issues/10540)) ([b6c829a](https://github.com/JiRaska/open-bank-oss/commit/b6c829a5e2ddcc41c62ad4aac9c58d5b481c676f))

## [0.12.1](https://github.com/JiRaska/open-bank-oss/compare/aml-service-v0.12.0...aml-service-v0.12.1) (2026-09-19)


### Bug Fixes

* **aml:** point the party-resolution sweep at account-service, not localhost ([#10380](https://github.com/JiRaska/open-bank-oss/issues/10380)) ([e08acd9](https://github.com/JiRaska/open-bank-oss/commit/e08acd912e070fb09f50ed9d8c9f567272af3464))

## [0.12.0](https://github.com/JiRaska/open-bank-oss/compare/aml-service-v0.11.0...aml-service-v0.12.0) (2026-09-19)


### Features

* **aml:** reconcile parties KYC-approved but never AML-screened ([#10373](https://github.com/JiRaska/open-bank-oss/issues/10373)) ([dca8cea](https://github.com/JiRaska/open-bank-oss/commit/dca8ceae6edc631950a264d5a35421e90dff7ba7))

## [0.11.0](https://github.com/JiRaska/open-bank-oss/compare/aml-service-v0.10.3...aml-service-v0.11.0) (2026-09-17)


### Features

* **aml:** screen business parties at onboarding ([#10168](https://github.com/JiRaska/open-bank-oss/issues/10168)) ([f1f5ccd](https://github.com/JiRaska/open-bank-oss/commit/f1f5ccde42efde990857627985e2cf6ade216a58))

## [0.10.3](https://github.com/JiRaska/open-bank-oss/compare/aml-service-v0.10.2...aml-service-v0.10.3) (2026-09-13)


### Bug Fixes

* **aml:** guard aml_outbox created_at plausibility at INSERT ([#9299](https://github.com/JiRaska/open-bank-oss/issues/9299)) ([792e3e4](https://github.com/JiRaska/open-bank-oss/commit/792e3e46f96043afadf149920ae72af28b685386))

## [0.10.2](https://github.com/JiRaska/open-bank-oss/compare/aml-service-v0.10.1...aml-service-v0.10.2) (2026-09-08)


### Bug Fixes

* **kafka:** resolve the 11 baselined auto.offset.reset config lies ([#8370](https://github.com/JiRaska/open-bank-oss/issues/8370)) ([#8860](https://github.com/JiRaska/open-bank-oss/issues/8860)) ([f328ebd](https://github.com/JiRaska/open-bank-oss/commit/f328ebdf265f2dd3dd90ad3db3d2a052eb657923))

## [0.10.1](https://github.com/JiRaska/open-bank-oss/compare/aml-service-v0.10.0...aml-service-v0.10.1) (2026-09-03)


### Bug Fixes

* **aml:** toCreatedEvent requires the caller's clock, not an EPOCH default ([#8379](https://github.com/JiRaska/open-bank-oss/issues/8379)) ([01a46e8](https://github.com/JiRaska/open-bank-oss/commit/01a46e8543284b489a59be634a231ca45f786bd7)), closes [#8357](https://github.com/JiRaska/open-bank-oss/issues/8357)

## [0.10.0](https://github.com/JiRaska/open-bank-oss/compare/aml-service-v0.9.2...aml-service-v0.10.0) (2026-08-24)


### Features

* **libs:** persist synthetic outbox taint ([#6731](https://github.com/JiRaska/open-bank-oss/issues/6731)) ([f8d165d](https://github.com/JiRaska/open-bank-oss/commit/f8d165dd695cc63ad0181ac97f4303b26c4ded18))

## [0.9.2](https://github.com/JiRaska/open-bank-oss/compare/aml-service-v0.9.1...aml-service-v0.9.2) (2026-08-22)


### Bug Fixes

* **aml:** stamp the real decision time on every AML case transition, and decide openbank.aml.auto-clear ([#5837](https://github.com/JiRaska/open-bank-oss/issues/5837)) ([#6029](https://github.com/JiRaska/open-bank-oss/issues/6029)) ([60e9450](https://github.com/JiRaska/open-bank-oss/commit/60e9450313db736ed32d26c3477c973dc719bf9b))
* **fleet:** stop event handlers acking work they did not do, and gate it ([#5719](https://github.com/JiRaska/open-bank-oss/issues/5719)) ([7b1c78d](https://github.com/JiRaska/open-bank-oss/commit/7b1c78d5b6a7223a05ad9b52860f5e0aac7db9d3))

## [0.9.1](https://github.com/JiRaska/open-bank-oss/compare/aml-service-v0.9.0...aml-service-v0.9.1) (2026-08-22)


### Bug Fixes

* **fleet:** wire the dead-letter queue the rethrow depends on ([#5745](https://github.com/JiRaska/open-bank-oss/issues/5745)) ([#5751](https://github.com/JiRaska/open-bank-oss/issues/5751)) ([21049ae](https://github.com/JiRaska/open-bank-oss/commit/21049aef887668f2828bd1e719bd05ea32aa48b4))

## [0.9.0](https://github.com/JiRaska/open-bank-oss/compare/aml-service-v0.8.3...aml-service-v0.9.0) (2026-08-18)


### Features

* **ci:** isolate provider-pact verification from main-push build (ADR-0250 Phase 2) ([#5462](https://github.com/JiRaska/open-bank-oss/issues/5462)) ([deca231](https://github.com/JiRaska/open-bank-oss/commit/deca23153b0785265e421fa3c86bde64bf80f222))


### Bug Fixes

* **libs-runtime:** switch AbstractOutboxDispatcher.metrics to constructor injection ([#5199](https://github.com/JiRaska/open-bank-oss/issues/5199)) ([1d07563](https://github.com/JiRaska/open-bank-oss/commit/1d075635ef70004e8b9b50475cd97aa31c9beafd)), closes [#5128](https://github.com/JiRaska/open-bank-oss/issues/5128)

## [0.8.3](https://github.com/JiRaska/open-bank-oss/compare/aml-service-v0.8.2...aml-service-v0.8.3) (2026-08-17)


### Bug Fixes

* **libs-domain:** read markFailed's persisted status instead of predicting it ([#5203](https://github.com/JiRaska/open-bank-oss/issues/5203)) ([14fae69](https://github.com/JiRaska/open-bank-oss/commit/14fae6995e78bfa47f18aba75a6da056b2f62a7a)), closes [#5128](https://github.com/JiRaska/open-bank-oss/issues/5128)

## [0.8.2](https://github.com/JiRaska/open-bank-oss/compare/aml-service-v0.8.1...aml-service-v0.8.2) (2026-08-09)


### Bug Fixes

* **jaxrs-params:** answer 400, not 500, for a missing required query/header parameter ([#4375](https://github.com/JiRaska/open-bank-oss/issues/4375)) ([32ab2a2](https://github.com/JiRaska/open-bank-oss/commit/32ab2a2dfe0d208ae5ba865758c774ec47a92d09)), closes [#4175](https://github.com/JiRaska/open-bank-oss/issues/4175)

## [0.8.1](https://github.com/JiRaska/open-bank-oss/compare/aml-service-v0.8.0...aml-service-v0.8.1) (2026-08-09)


### Bug Fixes

* **libs:** stamp ApiError.timestamp at construction instead of serving 1970 ([#3880](https://github.com/JiRaska/open-bank-oss/issues/3880)) ([b3e6672](https://github.com/JiRaska/open-bank-oss/commit/b3e6672c9e13470fc6353ad8a5483e4075875b1f))

## [0.8.0](https://github.com/JiRaska/open-bank-oss/compare/aml-service-v0.7.10...aml-service-v0.8.0) (2026-08-07)


### Features

* **scheduler:** register workflow liveness for five non-money-path jobs (ADR-0237) ([#3735](https://github.com/JiRaska/open-bank-oss/issues/3735)) ([90801b2](https://github.com/JiRaska/open-bank-oss/commit/90801b203c4eec229180321e869c926be3a99ee8))

## [0.7.10](https://github.com/JiRaska/open-bank-oss/compare/aml-service-v0.7.9...aml-service-v0.7.10) (2026-08-02)


### Bug Fixes

* **aml:** resolve the party an AML case is really about, instead of storing the account id ([#3529](https://github.com/JiRaska/open-bank-oss/issues/3529)) ([f0843dd](https://github.com/JiRaska/open-bank-oss/commit/f0843dd42cf208499259955e51fc31c05b513612)), closes [#3413](https://github.com/JiRaska/open-bank-oss/issues/3413)

## [0.7.9](https://github.com/JiRaska/open-bank-oss/compare/aml-service-v0.7.8...aml-service-v0.7.9) (2026-08-02)


### Bug Fixes

* **infra:** make the per-service Dockerfiles honest, and keep them that way ([#3392](https://github.com/JiRaska/open-bank-oss/issues/3392)) ([21f2ff4](https://github.com/JiRaska/open-bank-oss/commit/21f2ff497fffb782162a5f8333ac6fff97d6c171)), closes [#3016](https://github.com/JiRaska/open-bank-oss/issues/3016)

## [0.7.8](https://github.com/JiRaska/open-bank-oss/compare/aml-service-v0.7.7...aml-service-v0.7.8) (2026-07-26)


### Bug Fixes

* **authz:** grant ROLE_API to the M2M account, sweep the dead ROLE_SERVICE name, enforce parity ([#2442](https://github.com/JiRaska/open-bank-oss/issues/2442)) ([#2475](https://github.com/JiRaska/open-bank-oss/issues/2475)) ([9f138c1](https://github.com/JiRaska/open-bank-oss/commit/9f138c133051a44c13790578a2864a703bda3425))

## [0.7.7](https://github.com/JiRaska/open-bank-oss/compare/aml-service-v0.7.6...aml-service-v0.7.7) (2026-07-25)


### Bug Fixes

* **aml:** state the four constraints the gate previously forced into prose ([#2373](https://github.com/JiRaska/open-bank-oss/issues/2373)) ([67508f4](https://github.com/JiRaska/open-bank-oss/commit/67508f452534cf2ad13872c295e66c485e4c93a1))

## [0.7.6](https://github.com/JiRaska/open-bank-oss/compare/aml-service-v0.7.5...aml-service-v0.7.6) (2026-07-25)


### Bug Fixes

* **aml:** describe the implemented API in openapi.yaml and correct the lineage ([#2317](https://github.com/JiRaska/open-bank-oss/issues/2317)) ([c0e1993](https://github.com/JiRaska/open-bank-oss/commit/c0e199372bed7229380e84c1d2488a266ee61aa5)), closes [#2312](https://github.com/JiRaska/open-bank-oss/issues/2312)

## [0.7.5](https://github.com/JiRaska/open-bank-oss/compare/aml-service-v0.7.4...aml-service-v0.7.5) (2026-07-17)


### Bug Fixes

* **aml:** atomic FOR UPDATE SKIP LOCKED outbox claim ([#1201](https://github.com/JiRaska/open-bank-oss/issues/1201)) ([#1472](https://github.com/JiRaska/open-bank-oss/issues/1472)) ([afa8925](https://github.com/JiRaska/open-bank-oss/commit/afa89257572ede250b23db9fbd910f57deadab8a))

## [0.7.4](https://github.com/JiRaska/open-bank-oss/compare/aml-service-v0.7.3...aml-service-v0.7.4) (2026-07-11)


### Security

* **libs-testing,aml,ledger:** add shared authz conformance kit, fix live AML gap ([#467](https://github.com/JiRaska/open-bank-oss/issues/467)) ([#757](https://github.com/JiRaska/open-bank-oss/issues/757)) ([94e9c6d](https://github.com/JiRaska/open-bank-oss/commit/94e9c6d9a20cb2b1bf972bf60dfed1ff90e2443c))

## [0.7.3](https://github.com/JiRaska/open-bank-oss/compare/aml-service-v0.7.2...aml-service-v0.7.3) (2026-07-07)


### Bug Fixes

* **account:** ktlintFormat AccountServiceLifecycleTest — Fleet lint red on main ([#480](https://github.com/JiRaska/open-bank-oss/issues/480)) ([37d303e](https://github.com/JiRaska/open-bank-oss/commit/37d303ef3e804f4cc30b79d8f0632ccfc2d942e7)), closes [#479](https://github.com/JiRaska/open-bank-oss/issues/479)

## [0.7.2](https://github.com/JiRaska/open-bank-oss/compare/aml-service-v0.7.1...aml-service-v0.7.2) (2026-07-02)


### Security

* **docker-svc:** pin all Dockerfile base images to digest (Scorecard Pinned-Dependencies) ([#103](https://github.com/JiRaska/open-bank-oss/issues/103)) ([27c2dab](https://github.com/JiRaska/open-bank-oss/commit/27c2dabe6b9f9440532edf29a73c6e48e677206b))

## [0.7.1](https://github.com/JiRaska/open-bank-oss/compare/aml-service-v0.7.0...aml-service-v0.7.1) (2026-06-30)


### Security

* **aml:** Kafka mTLS migration — tls:9093 + KafkaUser + cert projection (ADR-0137 [#2665](https://github.com/JiRaska/open-bank-oss/issues/2665) Tier 2c) ([#2753](https://github.com/JiRaska/open-bank-oss/issues/2753)) ([75694a7](https://github.com/JiRaska/open-bank-oss/commit/75694a7e2c3b573f0c4699046416c99df32059a3))

## [0.7.0](https://github.com/JiRaska/open-bank-oss/compare/aml-service-v0.6.1...aml-service-v0.7.0) (2026-06-29)


### Features

* **aml:** inject Clock for DST determinism (ADR-0100 Layer 1) ([#2124](https://github.com/JiRaska/open-bank-oss/issues/2124)) ([a9de07e](https://github.com/JiRaska/open-bank-oss/commit/a9de07ee3b6f6639fe667c53a6fd592fbeb92978))


### Bug Fixes

* **admin-ui:** build deps+build stages on native arch to avoid QEMU SIGILL on x86 ([#2344](https://github.com/JiRaska/open-bank-oss/issues/2344)) ([b6fb6d5](https://github.com/JiRaska/open-bank-oss/commit/b6fb6d5a86a040f0dcc5f489d0b4c8d778c6ec50))
* **admin-ui:** build deps+build stages on native arch to avoid QEMU SIGILL on x86 ([#2358](https://github.com/JiRaska/open-bank-oss/issues/2358)) ([fab840a](https://github.com/JiRaska/open-bank-oss/commit/fab840aafcbc7b63782c8709f9d1bb34e3f4b0cd))
* **aml:** GDPR Art. 17 — anonymise PII on PARTY_ERASED ([#2448](https://github.com/JiRaska/open-bank-oss/issues/2448)) ([7e9ca88](https://github.com/JiRaska/open-bank-oss/commit/7e9ca8804f214004cf152bfef2c99a75dff7daa2))
* **customer-edge:** add per-party rate-limit config key (ADR-0132) ([#2501](https://github.com/JiRaska/open-bank-oss/issues/2501)) ([213f528](https://github.com/JiRaska/open-bank-oss/commit/213f52818238585840a7dd18ad98066aebd135bb))
* **domestic-payment:** use ISO_LOCAL_DATE for valueDate in settlement ([#2237](https://github.com/JiRaska/open-bank-oss/issues/2237)) ([7295494](https://github.com/JiRaska/open-bank-oss/commit/72954940743f27bf7e49fede185ff20bc3e40060))
* **infra:** route docker.io CI pulls through ECR pull-through cache — zero NAT ([#2221](https://github.com/JiRaska/open-bank-oss/issues/2221)) ([52caaf2](https://github.com/JiRaska/open-bank-oss/commit/52caaf21097311e077e6ac011d388a7256769d89))
* **notification:** ROLE_CUSTOMER on DELETE, lastUsedAt sweep, IDOR scope ([#2485](https://github.com/JiRaska/open-bank-oss/issues/2485) follow-up) ([#2490](https://github.com/JiRaska/open-bank-oss/issues/2490)) ([4277222](https://github.com/JiRaska/open-bank-oss/commit/4277222937a768f0c3890ed7f57757d726ffa8a5))
* **release:** restore transaction-service entry in release-please manifest ([#2351](https://github.com/JiRaska/open-bank-oss/issues/2351)) ([7694897](https://github.com/JiRaska/open-bank-oss/commit/7694897b8f282fdd529175d24e0cb56139655839)), closes [#2342](https://github.com/JiRaska/open-bank-oss/issues/2342)

## [0.6.1](https://github.com/JiRaska/open-bank-oss/compare/aml-service-v0.6.0...aml-service-v0.6.1) (2026-06-29)


### Bug Fixes

* **aml:** GDPR Art. 17 — anonymise PII on PARTY_ERASED ([#2448](https://github.com/JiRaska/open-bank-oss/issues/2448)) ([5a90f5f](https://github.com/JiRaska/open-bank-oss/commit/5a90f5f1fb535ea214dcf523ff6c082e641cd097))

## [0.6.0](https://github.com/JiRaska/open-bank-oss/compare/aml-service-v0.5.1...aml-service-v0.6.0) (2026-06-27)


### Features

* **aml:** inject Clock for DST determinism (ADR-0100 Layer 1) ([#2124](https://github.com/JiRaska/open-bank-oss/issues/2124)) ([b292145](https://github.com/JiRaska/open-bank-oss/commit/b29214592a622fb9f003685e5c9f7b8d984d2f41))
* **product-catalog,libs:** inject Clock for DST determinism (ADR-0100 Layer 1, Refs [#1612](https://github.com/JiRaska/open-bank-oss/issues/1612)) ([#2165](https://github.com/JiRaska/open-bank-oss/issues/2165)) ([4956fc3](https://github.com/JiRaska/open-bank-oss/commit/4956fc3eca24ea884281d09cd5c667c9f2f0dfb3))
* **sanctions,aml,psd2,card-issuance:** inject Clock for DST determinism (ADR-0100 Layer 1, Refs [#1612](https://github.com/JiRaska/open-bank-oss/issues/1612)) ([#2118](https://github.com/JiRaska/open-bank-oss/issues/2118)) ([bbd0da0](https://github.com/JiRaska/open-bank-oss/commit/bbd0da0dfd269d3c5ac5af8d5bac9d754c48a2d0))


### Bug Fixes

* **domestic-payment:** use ISO_LOCAL_DATE for valueDate in settlement ([#2237](https://github.com/JiRaska/open-bank-oss/issues/2237)) ([98f4e50](https://github.com/JiRaska/open-bank-oss/commit/98f4e502b116027bb12525b9c853044c39d30c53))

## [0.5.1](https://github.com/JiRaska/open-bank-oss/compare/aml-service-v0.5.0...aml-service-v0.5.1) (2026-06-25)


### Bug Fixes

* **lint:** resolve fleet-wide ktlint/compile violations (Refs [#1968](https://github.com/JiRaska/open-bank-oss/issues/1968)) ([#1971](https://github.com/JiRaska/open-bank-oss/issues/1971)) ([92dc2d6](https://github.com/JiRaska/open-bank-oss/commit/92dc2d636d857b526c8276e2647de440c540577b))

## [0.5.0](https://github.com/JiRaska/open-bank-oss/compare/aml-service-v0.4.0...aml-service-v0.5.0) (2026-06-21)


### Features

* **c2-kover:** Kover coverage gate + anacredit oidc boot fix + AML FT interceptor fix (18 services) ([ad26ca7](https://github.com/JiRaska/open-bank-oss/commit/ad26ca7d58e62c8822e11f66f346926acc453058))
* **libs:** flip authz.enforce to true for non-money-path services (ADR-0034 D5) ([#1365](https://github.com/JiRaska/open-bank-oss/issues/1365)) ([6a4df3d](https://github.com/JiRaska/open-bank-oss/commit/6a4df3d763b026f66c683b161e1160d22a2a89e6))

## [0.4.0](https://github.com/JiRaska/open-bank-oss/compare/aml-service-v0.3.0...aml-service-v0.4.0) (2026-06-12)


### Features

* **aml:** outbox backlog gauge + countProcessable (ADR-0077/0079) ([#801](https://github.com/JiRaska/open-bank-oss/issues/801)) ([f0dd2ab](https://github.com/JiRaska/open-bank-oss/commit/f0dd2ab2f5e9f75606ae46f0421fe8c07e1f57b9))
* **domestic-payment:** wire DomainMetrics counters (ADR-0077 Phase 2 sweep) ([#684](https://github.com/JiRaska/open-bank-oss/issues/684)) ([7bc6633](https://github.com/JiRaska/open-bank-oss/commit/7bc663347fd81e5fe0f49076e7eb64055b4baa5e))

## [0.3.0](https://github.com/JiRaska/open-bank-oss/compare/aml-service-v0.2.0...aml-service-v0.3.0) (2026-06-10)


### Features

* **admin-ui:** derive governance manifest from governance.yaml (ADR-0071 phase 2) ([#498](https://github.com/JiRaska/open-bank-oss/issues/498)) ([46c85e9](https://github.com/JiRaska/open-bank-oss/commit/46c85e98fe1e887eb82e2110efb5286fe0220d12))
* **aml:** deploy aml-service + onboarding auto-screen (ADR-0073 phase 3) ([#540](https://github.com/JiRaska/open-bank-oss/issues/540)) ([cb5c472](https://github.com/JiRaska/open-bank-oss/commit/cb5c4727b055f31e951ad6954711ddda5c7f4766))


### Bug Fixes

* **aml:** deploy Redis idempotency store (createCase 500) ([#542](https://github.com/JiRaska/open-bank-oss/issues/542)) ([8b18d61](https://github.com/JiRaska/open-bank-oss/commit/8b18d6170809091df6d4b4b7b9730a49bb226576))
* **aml:** wrap reads in Panache.withSession (createCase 422) ([#545](https://github.com/JiRaska/open-bank-oss/issues/545)) ([8bda9ac](https://github.com/JiRaska/open-bank-oss/commit/8bda9acbd34b70c15078c5ed418e8e3e4e25823a))
* **gitops:** single-owner ArgoCD apps for product-catalog and audit-oidc ([#609](https://github.com/JiRaska/open-bank-oss/issues/609)) ([48959b1](https://github.com/JiRaska/open-bank-oss/commit/48959b1459fe696b05f0ec983a4daec3fce24207))

## [0.2.0](https://github.com/JiRaska/open-bank-oss/compare/aml-service-v0.1.2...aml-service-v0.2.0) (2026-06-06)


### Features

* **build-logic:** convention plugin openbank.quarkus-service (ADR-0049 D1) ([#344](https://github.com/JiRaska/open-bank-oss/issues/344)) ([da71b7e](https://github.com/JiRaska/open-bank-oss/commit/da71b7e1705649c453b252c32fa06dc098210d63))


### Bug Fixes

* **gitops:** add Kafka value.deserializer env vars for payment services ([#366](https://github.com/JiRaska/open-bank-oss/issues/366)) ([b578775](https://github.com/JiRaska/open-bank-oss/commit/b57877557a04f6d4b7fe19bba90db3494eb6d6de))
* **infra:** restore Keycloak login theme to dark blue/cyan ([#358](https://github.com/JiRaska/open-bank-oss/issues/358)) ([2e56cbc](https://github.com/JiRaska/open-bank-oss/commit/2e56cbc39dab44a2a7c6ed66edea533aebdca317))


### Security

* **libs:** harden shared config + DB constraints + logging (beta pentest) ([#342](https://github.com/JiRaska/open-bank-oss/issues/342)) ([e368296](https://github.com/JiRaska/open-bank-oss/commit/e3682965a4f7df3b7328e8a741e4809604706390))
