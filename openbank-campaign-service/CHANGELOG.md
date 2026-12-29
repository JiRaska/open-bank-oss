# Changelog

## [0.43.0](https://github.com/JiRaska/open-bank-oss/compare/campaign-service-v0.42.8...campaign-service-v0.43.0) (2026-12-28)


### Features

* **gdpr:** erase or report party data in consent and campaign ([#20340](https://github.com/JiRaska/open-bank-oss/issues/20340)) ([54953bb](https://github.com/JiRaska/open-bank-oss/commit/54953bb9c0a0376063c0f49a2368c85e6d4e9b4e))

## [0.42.8](https://github.com/JiRaska/open-bank-oss/compare/campaign-service-v0.42.7...campaign-service-v0.42.8) (2026-12-26)


### Security

* **libs:** bind approvals to the person and the full request ([#20413](https://github.com/JiRaska/open-bank-oss/issues/20413)) ([8641b08](https://github.com/JiRaska/open-bank-oss/commit/8641b08d78a296722cf81e1d5b033f04622445ce))

## [0.42.7](https://github.com/JiRaska/open-bank-oss/compare/campaign-service-v0.42.6...campaign-service-v0.42.7) (2026-12-23)


### Bug Fixes

* **campaign:** keep Temporal journey calls off the event loop ([#20250](https://github.com/JiRaska/open-bank-oss/issues/20250)) ([ba81f56](https://github.com/JiRaska/open-bank-oss/commit/ba81f56b7b60af5f0d1c2b219ec4b5eb7df55445))
* **campaign:** take the interaction party from the verified customer scope ([#20253](https://github.com/JiRaska/open-bank-oss/issues/20253)) ([d75477d](https://github.com/JiRaska/open-bank-oss/commit/d75477d510205cc51593ff339f3fcc419d313170)), refs [#17843](https://github.com/JiRaska/open-bank-oss/issues/17843)

## [0.42.6](https://github.com/JiRaska/open-bank-oss/compare/campaign-service-v0.42.5...campaign-service-v0.42.6) (2026-12-19)


### Bug Fixes

* **campaign:** keep activity continuations on the safe Vert.x context ([#19420](https://github.com/JiRaska/open-bank-oss/issues/19420)) ([6521b19](https://github.com/JiRaska/open-bank-oss/commit/6521b193b9ade6a88660fab535f5f74b877221e8))

## [0.42.5](https://github.com/JiRaska/open-bank-oss/compare/campaign-service-v0.42.4...campaign-service-v0.42.5) (2026-12-03)


### Bug Fixes

* **campaign:** authenticate token introspection with the client secret ([#17781](https://github.com/JiRaska/open-bank-oss/issues/17781)) ([94cd7d0](https://github.com/JiRaska/open-bank-oss/commit/94cd7d07096766976aff8fd0dd53b41c5dad79c2))

## [0.42.4](https://github.com/JiRaska/open-bank-oss/compare/campaign-service-v0.42.3...campaign-service-v0.42.4) (2026-12-02)


### Security

* **campaign:** require authentication on the campaign REST surface ([#17768](https://github.com/JiRaska/open-bank-oss/issues/17768)) ([11e485f](https://github.com/JiRaska/open-bank-oss/commit/11e485f344e5a61fe49b12883a581be1810f0fc2))

## [0.42.3](https://github.com/JiRaska/open-bank-oss/compare/campaign-service-v0.42.2...campaign-service-v0.42.3) (2026-11-12)


### Security

* **campaign:** drop baked-in datasource password fallbacks + gate ([#15540](https://github.com/JiRaska/open-bank-oss/issues/15540)) ([d5d111d](https://github.com/JiRaska/open-bank-oss/commit/d5d111df2bda173c5645fc9e05e52aebc4cd1cb0))

## [0.42.2](https://github.com/JiRaska/open-bank-oss/compare/campaign-service-v0.42.1...campaign-service-v0.42.2) (2026-11-06)


### Bug Fixes

* **campaign:** wire the PDP producer and gate sidecar-without-bean ([#14597](https://github.com/JiRaska/open-bank-oss/issues/14597)) ([0943bd5](https://github.com/JiRaska/open-bank-oss/commit/0943bd548c720fccababb26b844b23afd93ce8d6)), closes [#9105](https://github.com/JiRaska/open-bank-oss/issues/9105)

## [0.42.1](https://github.com/JiRaska/open-bank-oss/compare/campaign-service-v0.42.0...campaign-service-v0.42.1) (2026-11-06)


### Bug Fixes

* **campaign:** opt in to the OPA sidecar PolicyDecisionPoint producer ([#14819](https://github.com/JiRaska/open-bank-oss/issues/14819)) ([5a66690](https://github.com/JiRaska/open-bank-oss/commit/5a666908d1277d7b4c6cb7ad739fefe52a882b2c))

## [0.42.0](https://github.com/JiRaska/open-bank-oss/compare/v0.41.0...v0.42.0) (2026-10-17)


### Features

* **campaign:** bound bulk admission and define communication governance ([#12166](https://github.com/JiRaska/open-bank-oss/issues/12166)) ([2693719](https://github.com/JiRaska/open-bank-oss/commit/2693719ec0e122f9d019a9c7b6b8b8246437e950))

## [0.41.0](https://github.com/JiRaska/open-bank-oss/compare/v0.40.4...v0.41.0) (2026-10-14)


### Features

* **campaign:** pin published MGM programme versions ([#12820](https://github.com/JiRaska/open-bank-oss/issues/12820)) ([b7d7d76](https://github.com/JiRaska/open-bank-oss/commit/b7d7d7614769915158e01febec715cfdbc8621c6))

## [0.40.4](https://github.com/JiRaska/open-bank-oss/compare/v0.40.3...v0.40.4) (2026-10-14)


### Bug Fixes

* audit follow-ups 4-12 — live rules.yaml reads, timeout/pool gates, ADR staleness gate, coverage floors ([#12773](https://github.com/JiRaska/open-bank-oss/issues/12773)) ([09377e6](https://github.com/JiRaska/open-bank-oss/commit/09377e6fe51a06df94b5ad8040c5cc1478c3d416))

## [0.40.3](https://github.com/JiRaska/open-bank-oss/compare/v0.40.2...v0.40.3) (2026-10-04)


### Bug Fixes

* **docs:** keep every runnable service documentation current ([#11989](https://github.com/JiRaska/open-bank-oss/issues/11989)) ([88b6e08](https://github.com/JiRaska/open-bank-oss/commit/88b6e087386cd885badf22f75cc4694faa0f30bd))

## [0.40.2](https://github.com/JiRaska/open-bank-oss/compare/v0.40.1...v0.40.2) (2026-09-23)


### Security

* **card-issuance:** named machine callers for the RBAC-only reads ([#10486](https://github.com/JiRaska/open-bank-oss/issues/10486) batch 6) ([#10550](https://github.com/JiRaska/open-bank-oss/issues/10550)) ([3b97193](https://github.com/JiRaska/open-bank-oss/commit/3b9719319a1363979555ffb110e1517b14a8ee42))

## [0.40.1](https://github.com/JiRaska/open-bank-oss/compare/v0.40.0...v0.40.1) (2026-09-20)


### Bug Fixes

* **product-catalog:** add an mTLS listener and point interest + lending at it ([#10398](https://github.com/JiRaska/open-bank-oss/issues/10398)) ([ccd9996](https://github.com/JiRaska/open-bank-oss/commit/ccd99962d9624f596701c660c033454e649a0939))

## [0.40.0](https://github.com/JiRaska/open-bank-oss/compare/v0.39.0...v0.40.0) (2026-09-13)


### Features

* **communication:** ADR-0285 phase 2 skeleton — style layer, lint, four-eyes publish ([#9150](https://github.com/JiRaska/open-bank-oss/issues/9150)) ([5f63522](https://github.com/JiRaska/open-bank-oss/commit/5f63522880be268f3f61bd809871fb6f51c5535a))

## [0.39.0](https://github.com/JiRaska/open-bank-oss/compare/v0.38.2...v0.39.0) (2026-09-08)


### Features

* **admin-ui:** link browser failure diagnostics ([#7049](https://github.com/JiRaska/open-bank-oss/issues/7049)) ([5409645](https://github.com/JiRaska/open-bank-oss/commit/5409645c46285ffe5483d745aaf89eed02810acf))
* **campaign:** a campaign must say whether it sells credit ([#8773](https://github.com/JiRaska/open-bank-oss/issues/8773)) ([#8862](https://github.com/JiRaska/open-bank-oss/issues/8862)) ([c7f8d97](https://github.com/JiRaska/open-bank-oss/commit/c7f8d977b159a975a215ace8f6d9987e47323a76))
* **campaign:** check the ADR-0269 distress floor before every credit send ([#8918](https://github.com/JiRaska/open-bank-oss/issues/8918)) ([#8986](https://github.com/JiRaska/open-bank-oss/issues/8986)) ([75bcc9b](https://github.com/JiRaska/open-bank-oss/commit/75bcc9befab4b3c9b194edafb3a4003dfb245ddd))
* **campaign:** HasAccount works — the reason it was disabled was already stale ([#8885](https://github.com/JiRaska/open-bank-oss/issues/8885)) ([e845f26](https://github.com/JiRaska/open-bank-oss/commit/e845f264412c1eff000ee69536499e25cacdfc4b))
* **campaign:** HasActiveConsentScope works — and it is still not the consent control ([#8886](https://github.com/JiRaska/open-bank-oss/issues/8886)) ([540dcd1](https://github.com/JiRaska/open-bank-oss/commit/540dcd10199c007d1bdf65b09722b2d43d2d2266))
* **campaign:** refuse credit enrolment without CREDIT_OFFERS consent ([#8770](https://github.com/JiRaska/open-bank-oss/issues/8770)) ([#8883](https://github.com/JiRaska/open-bank-oss/issues/8883)) ([9913fa3](https://github.com/JiRaska/open-bank-oss/commit/9913fa398eaf242a43fdb04a66f964021a5c73ec))


### Bug Fixes

* **campaign:** ask for credit consent under the grantee the customer granted it to ([#9104](https://github.com/JiRaska/open-bank-oss/issues/9104)) ([2c9f222](https://github.com/JiRaska/open-bank-oss/commit/2c9f222b85a68c5105325e31847b86f190ec66ec)), closes [#8918](https://github.com/JiRaska/open-bank-oss/issues/8918)
* **campaign:** configure REST client URLs under quarkus.rest-client ([#9095](https://github.com/JiRaska/open-bank-oss/issues/9095)) ([6534aeb](https://github.com/JiRaska/open-bank-oss/commit/6534aeb38279449846c8e88f4aa8db6fb4d9d39d)), closes [#8918](https://github.com/JiRaska/open-bank-oss/issues/8918)
* **campaign:** resolve HasAccount through the shared party-accounts view ([#8902](https://github.com/JiRaska/open-bank-oss/issues/8902)) ([9f0f992](https://github.com/JiRaska/open-bank-oss/commit/9f0f9928e693e886fcccb140c3557945a1d0dab1)), closes [#8792](https://github.com/JiRaska/open-bank-oss/issues/8792)

## [0.38.2](https://github.com/JiRaska/open-bank-oss/compare/v0.38.1...v0.38.2) (2026-09-01)


### Bug Fixes

* **campaign:** reject a null array element with 400 instead of 500 ([#7995](https://github.com/JiRaska/open-bank-oss/issues/7995)) ([5f01839](https://github.com/JiRaska/open-bank-oss/commit/5f01839622eb2388ca6e644de9a4e7b577e5802a)), closes [#7867](https://github.com/JiRaska/open-bank-oss/issues/7867)

## [0.38.1](https://github.com/JiRaska/open-bank-oss/compare/v0.38.0...v0.38.1) (2026-08-30)


### Bug Fixes

* **campaign:** document CONVERTED in SendRecord.outcome ([#5962](https://github.com/JiRaska/open-bank-oss/issues/5962)) ([#7573](https://github.com/JiRaska/open-bank-oss/issues/7573)) ([35c82f9](https://github.com/JiRaska/open-bank-oss/commit/35c82f92b1375850adffb5a20be54f5c07d8be61))

## [0.38.0](https://github.com/JiRaska/open-bank-oss/compare/v0.37.0...v0.38.0) (2026-08-27)


### Features

* **campaign:** project incentive outcomes ([#7289](https://github.com/JiRaska/open-bank-oss/issues/7289)) ([3a89e9a](https://github.com/JiRaska/open-bank-oss/commit/3a89e9a2c4c809f1bc6edfb155bf3c67bbcebb73))

## [0.37.0](https://github.com/JiRaska/open-bank-oss/compare/v0.36.0...v0.37.0) (2026-08-27)


### Features

* **campaign:** expose trusted incentive attribution ([#7271](https://github.com/JiRaska/open-bank-oss/issues/7271)) ([b2ac0cc](https://github.com/JiRaska/open-bank-oss/commit/b2ac0cc004e875171c5ae65d808d39611db2d446))

## [0.36.0](https://github.com/JiRaska/open-bank-oss/compare/v0.35.0...v0.36.0) (2026-08-27)


### Features

* **campaign:** pin immutable incentive offers ([#7254](https://github.com/JiRaska/open-bank-oss/issues/7254)) ([fb31090](https://github.com/JiRaska/open-bank-oss/commit/fb31090f44a50bb685d082c7814594dd21c9574a))

## [0.35.0](https://github.com/JiRaska/open-bank-oss/compare/v0.34.1...v0.35.0) (2026-08-24)


### Features

* **testing:** enforce synthetic taint REST boundaries ([#6724](https://github.com/JiRaska/open-bank-oss/issues/6724)) ([569c856](https://github.com/JiRaska/open-bank-oss/commit/569c85624aa3d6f1933865ae7ebcb69589d7d60d))

## [0.34.1](https://github.com/JiRaska/open-bank-oss/compare/v0.34.0...v0.34.1) (2026-08-22)


### Bug Fixes

* **fleet:** wire the dead-letter queue the rethrow depends on ([#5745](https://github.com/JiRaska/open-bank-oss/issues/5745)) ([#5751](https://github.com/JiRaska/open-bank-oss/issues/5751)) ([21049ae](https://github.com/JiRaska/open-bank-oss/commit/21049aef887668f2828bd1e719bd05ea32aa48b4))

## [0.34.0](https://github.com/JiRaska/open-bank-oss/compare/v0.33.3...v0.34.0) (2026-08-20)


### Features

* **campaign:** emit domain metrics and alert on them ([#5705](https://github.com/JiRaska/open-bank-oss/issues/5705)) ([#5744](https://github.com/JiRaska/open-bank-oss/issues/5744)) ([e27ad1b](https://github.com/JiRaska/open-bank-oss/commit/e27ad1b1663ec00d2af0ae613bd285fe63af6bcd))

## [0.33.3](https://github.com/JiRaska/open-bank-oss/compare/v0.33.2...v0.33.3) (2026-08-20)


### Bug Fixes

* **campaign,onboarding:** stop swallowing transient consumer failures as an ack ([#5745](https://github.com/JiRaska/open-bank-oss/issues/5745)) ([#5757](https://github.com/JiRaska/open-bank-oss/issues/5757)) ([4f2d6e5](https://github.com/JiRaska/open-bank-oss/commit/4f2d6e5eb84bf3435c393d5c2fc0be79db20817e))

## [0.33.2](https://github.com/JiRaska/open-bank-oss/compare/v0.33.1...v0.33.2) (2026-08-17)


### Bug Fixes

* **campaign:** bind audience approval to version ([#4915](https://github.com/JiRaska/open-bank-oss/issues/4915)) ([b2b6f05](https://github.com/JiRaska/open-bank-oss/commit/b2b6f05e25e9355b88dea836797e2c2d22029861))

## [0.33.1](https://github.com/JiRaska/open-bank-oss/compare/v0.33.0...v0.33.1) (2026-08-16)


### Bug Fixes

* **infra:** give six services an OIDC client they can actually mint from ([#4990](https://github.com/JiRaska/open-bank-oss/issues/4990)) ([f43f88c](https://github.com/JiRaska/open-bank-oss/commit/f43f88c815fd50c32ef797147c6cbc57f060cab0))

## [0.33.0](https://github.com/JiRaska/open-bank-oss/compare/v0.32.0...v0.33.0) (2026-08-15)


### Features

* **campaign:** add governed audience composer ([#4888](https://github.com/JiRaska/open-bank-oss/issues/4888)) ([7b3b056](https://github.com/JiRaska/open-bank-oss/commit/7b3b05692b2f1c21d9184f03d53255197a5f4939))

## [0.32.0](https://github.com/JiRaska/open-bank-oss/compare/v0.31.0...v0.32.0) (2026-08-15)


### Features

* **campaign:** add explicit decision graph journeys ([#4781](https://github.com/JiRaska/open-bank-oss/issues/4781)) ([3cc3fe0](https://github.com/JiRaska/open-bank-oss/commit/3cc3fe087e4dccd29ec7f54a36b5e8318fbaa01f))

## [0.31.0](https://github.com/JiRaska/open-bank-oss/compare/v0.30.0...v0.31.0) (2026-08-14)


### Features

* **campaign:** add planning radar ([#4787](https://github.com/JiRaska/open-bank-oss/issues/4787)) ([8e88e85](https://github.com/JiRaska/open-bank-oss/commit/8e88e851200173644f4c93dd1891ad18964c1fa4))


### Bug Fixes

* **campaign:** project story engagement ([#4783](https://github.com/JiRaska/open-bank-oss/issues/4783)) ([de344a5](https://github.com/JiRaska/open-bank-oss/commit/de344a5446ced7ed61df4318cdbf608de34f8232))

## [0.30.0](https://github.com/JiRaska/open-bank-oss/compare/v0.29.1...v0.30.0) (2026-08-14)


### Features

* **campaign:** add app story campaign surface ([#4771](https://github.com/JiRaska/open-bank-oss/issues/4771)) ([2f9aa3e](https://github.com/JiRaska/open-bank-oss/commit/2f9aa3e6943eed6f95df1ae4bc1dac5be4c12c64))

## [0.29.1](https://github.com/JiRaska/open-bank-oss/compare/v0.29.0...v0.29.1) (2026-08-14)


### Bug Fixes

* **campaign:** report stale segment drafts as conflicts ([#4772](https://github.com/JiRaska/open-bank-oss/issues/4772)) ([169b4ab](https://github.com/JiRaska/open-bank-oss/commit/169b4abf91f524e6cc80721f985c38bd2692f07f))

## [0.29.0](https://github.com/JiRaska/open-bank-oss/compare/v0.28.0...v0.29.0) (2026-08-14)


### Features

* **campaign:** enable reusable campaign drafts ([#4756](https://github.com/JiRaska/open-bank-oss/issues/4756)) ([d59e6c5](https://github.com/JiRaska/open-bank-oss/commit/d59e6c5aaf134fc08fd0acac1af915bc43cb46c2))

## [0.28.0](https://github.com/JiRaska/open-bank-oss/compare/v0.27.0...v0.28.0) (2026-08-13)


### Features

* **campaign:** explain live launch guardrails ([#4735](https://github.com/JiRaska/open-bank-oss/issues/4735)) ([0e70531](https://github.com/JiRaska/open-bank-oss/commit/0e7053135e57150016034eb6392f3fd7144d1b7b))

## [0.27.0](https://github.com/JiRaska/open-bank-oss/compare/v0.26.0...v0.27.0) (2026-08-13)


### Features

* **campaign:** add explicit decision sources ([#4690](https://github.com/JiRaska/open-bank-oss/issues/4690)) ([3296001](https://github.com/JiRaska/open-bank-oss/commit/3296001b81fda644c6ba8d0b4d7b8703b2f5bc22))

## [0.26.0](https://github.com/JiRaska/open-bank-oss/compare/v0.25.0...v0.26.0) (2026-08-13)


### Features

* **campaign:** let makers revise drafts ([#4667](https://github.com/JiRaska/open-bank-oss/issues/4667)) ([60b86bb](https://github.com/JiRaska/open-bank-oss/commit/60b86bb48e7c480bd05b79a5c8a2c544f9e2b1f4))

## [0.25.0](https://github.com/JiRaska/open-bank-oss/compare/v0.24.0...v0.25.0) (2026-08-13)


### Features

* **campaign:** add journey path experiments ([#4588](https://github.com/JiRaska/open-bank-oss/issues/4588)) ([3077571](https://github.com/JiRaska/open-bank-oss/commit/307757110c42470d51d9fdfbdf869fb133fcf447))


### Bug Fixes

* **analytics:** sweep remaining aggregate_type case comparisons, add a gate ([#4618](https://github.com/JiRaska/open-bank-oss/issues/4618)) ([d0c01b7](https://github.com/JiRaska/open-bank-oss/commit/d0c01b7cb5e2b538e3798bdc76935170418b2cf7))

## [0.24.0](https://github.com/JiRaska/open-bank-oss/compare/v0.23.0...v0.24.0) (2026-08-13)


### Features

* **campaign:** add in-app campaign surfaces ([#4586](https://github.com/JiRaska/open-bank-oss/issues/4586)) ([8f81863](https://github.com/JiRaska/open-bank-oss/commit/8f81863a2e890efa5f9de77ff59201bb36e2a46a))

## [0.23.0](https://github.com/JiRaska/open-bank-oss/compare/v0.22.0...v0.23.0) (2026-08-13)


### Features

* **campaign:** add in-app banner channel ([#4577](https://github.com/JiRaska/open-bank-oss/issues/4577)) ([d95c85c](https://github.com/JiRaska/open-bank-oss/commit/d95c85cf3fbe0428e4cc5e44bcca27d05bc574ab))

## [0.22.0](https://github.com/JiRaska/open-bank-oss/compare/v0.21.0...v0.22.0) (2026-08-13)


### Features

* add trusted campaign engagement analytics ([#4555](https://github.com/JiRaska/open-bank-oss/issues/4555)) ([22ab0ba](https://github.com/JiRaska/open-bank-oss/commit/22ab0ba6930bff0d70594ab2ee72cf5407bee0b8))

## [0.21.0](https://github.com/JiRaska/open-bank-oss/compare/v0.20.0...v0.21.0) (2026-08-13)


### Features

* **campaign:** validate push engagement attribution ([#4526](https://github.com/JiRaska/open-bank-oss/issues/4526)) ([512c831](https://github.com/JiRaska/open-bank-oss/commit/512c831570cc654246f92e4447d5b868b40957f8))

## [0.20.0](https://github.com/JiRaska/open-bank-oss/compare/v0.19.0...v0.20.0) (2026-08-13)


### Features

* **campaign:** add push interaction reference ([#4516](https://github.com/JiRaska/open-bank-oss/issues/4516)) ([1bb708b](https://github.com/JiRaska/open-bank-oss/commit/1bb708b5f3d5bd8af2c578f4f530bd665bbe7e3e))

## [0.19.0](https://github.com/JiRaska/open-bank-oss/compare/v0.18.1...v0.19.0) (2026-08-13)


### Features

* **campaign:** add measured holdout experiments ([#4471](https://github.com/JiRaska/open-bank-oss/issues/4471)) ([8756228](https://github.com/JiRaska/open-bank-oss/commit/8756228553b5daa828762cace3a84457d3a4b816))

## [0.18.1](https://github.com/JiRaska/open-bank-oss/compare/v0.18.0...v0.18.1) (2026-08-08)


### Security

* **libs:** ADR-0219 D4 compile-time wiring assertion for the contact gate ([#4072](https://github.com/JiRaska/open-bank-oss/issues/4072)) ([9342915](https://github.com/JiRaska/open-bank-oss/commit/93429152b875d5b0656dc7f7ddfc471e6e96b13f))

## [0.18.0](https://github.com/JiRaska/open-bank-oss/compare/v0.17.0...v0.18.0) (2026-08-07)


### Features

* **campaign:** enrol a party the moment a product event says they qualify ([#4058](https://github.com/JiRaska/open-bank-oss/issues/4058)) ([e7f8a63](https://github.com/JiRaska/open-bank-oss/commit/e7f8a6355e8747b633fbd0b7b4ea060f7f65f7d0)), closes [#3585](https://github.com/JiRaska/open-bank-oss/issues/3585)

## [0.17.0](https://github.com/JiRaska/open-bank-oss/compare/v0.16.0...v0.17.0) (2026-08-07)


### Features

* **campaign:** schedule recurring enrolment on a catalogued cadence ([#4051](https://github.com/JiRaska/open-bank-oss/issues/4051)) ([1f3ba2f](https://github.com/JiRaska/open-bank-oss/commit/1f3ba2fd9d62f2039f700278399fda10a2af5c7f))

## [0.16.0](https://github.com/JiRaska/open-bank-oss/compare/v0.15.0...v0.16.0) (2026-08-07)


### Features

* **campaign:** record conversions from product events (ADR-0245) ([#3977](https://github.com/JiRaska/open-bank-oss/issues/3977)) ([0a14c46](https://github.com/JiRaska/open-bank-oss/commit/0a14c46c3793c6f8ada3a42717f44f0b1cb02885))

## [0.15.0](https://github.com/JiRaska/open-bank-oss/compare/v0.14.0...v0.15.0) (2026-08-07)


### Features

* **campaign:** branch a journey on what the platform can actually observe (ADR-0200 D1) ([#3895](https://github.com/JiRaska/open-bank-oss/issues/3895)) ([4b6eb7e](https://github.com/JiRaska/open-bank-oss/commit/4b6eb7e4d96e15d6020e31cab36a25647227a7e4))
* **campaign:** record conversions from product events (ADR-0245) ([#3977](https://github.com/JiRaska/open-bank-oss/issues/3977)) ([0a14c46](https://github.com/JiRaska/open-bank-oss/commit/0a14c46c3793c6f8ada3a42717f44f0b1cb02885))

## [0.14.0](https://github.com/JiRaska/open-bank-oss/compare/v0.13.0...v0.14.0) (2026-08-07)


### Features

* **campaign:** branch a journey on what the platform can actually observe (ADR-0200 D1) ([#3895](https://github.com/JiRaska/open-bank-oss/issues/3895)) ([4b6eb7e](https://github.com/JiRaska/open-bank-oss/commit/4b6eb7e4d96e15d6020e31cab36a25647227a7e4))
* **campaign:** let a caller select the PUSH channel on a campaign step ([#3897](https://github.com/JiRaska/open-bank-oss/issues/3897)) ([ee9708f](https://github.com/JiRaska/open-bank-oss/commit/ee9708f2c5008cfa436a6010cf33eff4d842605b))
* **campaign:** record conversions from product events (ADR-0245) ([#3977](https://github.com/JiRaska/open-bank-oss/issues/3977)) ([0a14c46](https://github.com/JiRaska/open-bank-oss/commit/0a14c46c3793c6f8ada3a42717f44f0b1cb02885))

## [0.13.0](https://github.com/JiRaska/open-bank-oss/compare/v0.12.0...v0.13.0) (2026-08-07)


### Features

* **campaign,notification:** tell a delivered message from an accepted handoff (ADR-0239) ([#3838](https://github.com/JiRaska/open-bank-oss/issues/3838)) ([789d662](https://github.com/JiRaska/open-bank-oss/commit/789d6626fde13ab48cd72806a07b7c4e6c19ed0e))
* **campaign:** branch a journey on what the platform can actually observe (ADR-0200 D1) ([#3895](https://github.com/JiRaska/open-bank-oss/issues/3895)) ([4b6eb7e](https://github.com/JiRaska/open-bank-oss/commit/4b6eb7e4d96e15d6020e31cab36a25647227a7e4))
* **campaign:** let a caller select the PUSH channel on a campaign step ([#3897](https://github.com/JiRaska/open-bank-oss/issues/3897)) ([ee9708f](https://github.com/JiRaska/open-bank-oss/commit/ee9708f2c5008cfa436a6010cf33eff4d842605b))
* **campaign:** record conversions from product events (ADR-0245) ([#3977](https://github.com/JiRaska/open-bank-oss/issues/3977)) ([0a14c46](https://github.com/JiRaska/open-bank-oss/commit/0a14c46c3793c6f8ada3a42717f44f0b1cb02885))

## [0.12.0](https://github.com/JiRaska/open-bank-oss/compare/v0.11.0...v0.12.0) (2026-08-07)


### Features

* **campaign,notification:** tell a delivered message from an accepted handoff (ADR-0239) ([#3838](https://github.com/JiRaska/open-bank-oss/issues/3838)) ([789d662](https://github.com/JiRaska/open-bank-oss/commit/789d6626fde13ab48cd72806a07b7c4e6c19ed0e))
* **campaign:** branch a journey on what the platform can actually observe (ADR-0200 D1) ([#3895](https://github.com/JiRaska/open-bank-oss/issues/3895)) ([4b6eb7e](https://github.com/JiRaska/open-bank-oss/commit/4b6eb7e4d96e15d6020e31cab36a25647227a7e4))
* **campaign:** deliver campaign steps on push as well as email ([#3584](https://github.com/JiRaska/open-bank-oss/issues/3584)) ([d5fdaf3](https://github.com/JiRaska/open-bank-oss/commit/d5fdaf3f321e433c6a602892bd99398cf517f12a))
* **campaign:** let a caller select the PUSH channel on a campaign step ([#3897](https://github.com/JiRaska/open-bank-oss/issues/3897)) ([ee9708f](https://github.com/JiRaska/open-bank-oss/commit/ee9708f2c5008cfa436a6010cf33eff4d842605b))
* **campaign:** record conversions from product events (ADR-0245) ([#3977](https://github.com/JiRaska/open-bank-oss/issues/3977)) ([0a14c46](https://github.com/JiRaska/open-bank-oss/commit/0a14c46c3793c6f8ada3a42717f44f0b1cb02885))

## [0.11.0](https://github.com/JiRaska/open-bank-oss/compare/v0.10.0...v0.11.0) (2026-08-07)


### Features

* **campaign,notification:** tell a delivered message from an accepted handoff (ADR-0239) ([#3838](https://github.com/JiRaska/open-bank-oss/issues/3838)) ([789d662](https://github.com/JiRaska/open-bank-oss/commit/789d6626fde13ab48cd72806a07b7c4e6c19ed0e))
* **campaign:** branch a journey on what the platform can actually observe (ADR-0200 D1) ([#3895](https://github.com/JiRaska/open-bank-oss/issues/3895)) ([4b6eb7e](https://github.com/JiRaska/open-bank-oss/commit/4b6eb7e4d96e15d6020e31cab36a25647227a7e4))
* **campaign:** deliver campaign steps on push as well as email ([#3584](https://github.com/JiRaska/open-bank-oss/issues/3584)) ([d5fdaf3](https://github.com/JiRaska/open-bank-oss/commit/d5fdaf3f321e433c6a602892bd99398cf517f12a))
* **campaign:** let a caller select the PUSH channel on a campaign step ([#3897](https://github.com/JiRaska/open-bank-oss/issues/3897)) ([ee9708f](https://github.com/JiRaska/open-bank-oss/commit/ee9708f2c5008cfa436a6010cf33eff4d842605b))
* **campaign:** record conversions from product events (ADR-0245) ([#3977](https://github.com/JiRaska/open-bank-oss/issues/3977)) ([0a14c46](https://github.com/JiRaska/open-bank-oss/commit/0a14c46c3793c6f8ada3a42717f44f0b1cb02885))
* **campaign:** stop journeys at the campaign's own send cap (ADR-0200 D1, [#3585](https://github.com/JiRaska/open-bank-oss/issues/3585) slice 1) ([#3635](https://github.com/JiRaska/open-bank-oss/issues/3635)) ([9c513e8](https://github.com/JiRaska/open-bank-oss/commit/9c513e83dfc19300a9afe543026ec891063783d3))

## [0.10.0](https://github.com/JiRaska/open-bank-oss/compare/v0.9.2...v0.10.0) (2026-08-07)


### Features

* **campaign,notification:** tell a delivered message from an accepted handoff (ADR-0239) ([#3838](https://github.com/JiRaska/open-bank-oss/issues/3838)) ([789d662](https://github.com/JiRaska/open-bank-oss/commit/789d6626fde13ab48cd72806a07b7c4e6c19ed0e))
* **campaign:** branch a journey on what the platform can actually observe (ADR-0200 D1) ([#3895](https://github.com/JiRaska/open-bank-oss/issues/3895)) ([4b6eb7e](https://github.com/JiRaska/open-bank-oss/commit/4b6eb7e4d96e15d6020e31cab36a25647227a7e4))
* **campaign:** deliver campaign steps on push as well as email ([#3584](https://github.com/JiRaska/open-bank-oss/issues/3584)) ([d5fdaf3](https://github.com/JiRaska/open-bank-oss/commit/d5fdaf3f321e433c6a602892bd99398cf517f12a))
* **campaign:** let a caller select the PUSH channel on a campaign step ([#3897](https://github.com/JiRaska/open-bank-oss/issues/3897)) ([ee9708f](https://github.com/JiRaska/open-bank-oss/commit/ee9708f2c5008cfa436a6010cf33eff4d842605b))
* **campaign:** record conversions from product events (ADR-0245) ([#3977](https://github.com/JiRaska/open-bank-oss/issues/3977)) ([0a14c46](https://github.com/JiRaska/open-bank-oss/commit/0a14c46c3793c6f8ada3a42717f44f0b1cb02885))
* **campaign:** route journey delivery through the ADR-0219 ContactPolicyGate ([#3665](https://github.com/JiRaska/open-bank-oss/issues/3665)) ([34a8093](https://github.com/JiRaska/open-bank-oss/commit/34a80938df33dfb5d72309ce7a2eb41ed9c9f1b5))
* **campaign:** stop journeys at the campaign's own send cap (ADR-0200 D1, [#3585](https://github.com/JiRaska/open-bank-oss/issues/3585) slice 1) ([#3635](https://github.com/JiRaska/open-bank-oss/issues/3635)) ([9c513e8](https://github.com/JiRaska/open-bank-oss/commit/9c513e83dfc19300a9afe543026ec891063783d3))

## [0.16.0](https://github.com/JiRaska/open-bank-oss/compare/v0.15.0...v0.16.0) (2026-08-07)


### Features

* **campaign:** record conversions from product events (ADR-0245) ([#3977](https://github.com/JiRaska/open-bank-oss/issues/3977)) ([0a14c46](https://github.com/JiRaska/open-bank-oss/commit/0a14c46c3793c6f8ada3a42717f44f0b1cb02885))

## [0.15.0](https://github.com/JiRaska/open-bank-oss/compare/v0.14.0...v0.15.0) (2026-08-06)


### Features

* **campaign:** branch a journey on what the platform can actually observe (ADR-0200 D1) ([#3895](https://github.com/JiRaska/open-bank-oss/issues/3895)) ([4b6eb7e](https://github.com/JiRaska/open-bank-oss/commit/4b6eb7e4d96e15d6020e31cab36a25647227a7e4))

## [0.14.0](https://github.com/JiRaska/open-bank-oss/compare/v0.13.0...v0.14.0) (2026-08-06)


### Features

* **campaign:** let a caller select the PUSH channel on a campaign step ([#3897](https://github.com/JiRaska/open-bank-oss/issues/3897)) ([ee9708f](https://github.com/JiRaska/open-bank-oss/commit/ee9708f2c5008cfa436a6010cf33eff4d842605b))

## [0.13.0](https://github.com/JiRaska/open-bank-oss/compare/v0.12.0...v0.13.0) (2026-08-06)


### Features

* **campaign,notification:** tell a delivered message from an accepted handoff (ADR-0239) ([#3838](https://github.com/JiRaska/open-bank-oss/issues/3838)) ([789d662](https://github.com/JiRaska/open-bank-oss/commit/789d6626fde13ab48cd72806a07b7c4e6c19ed0e))

## [0.12.0](https://github.com/JiRaska/open-bank-oss/compare/v0.11.0...v0.12.0) (2026-08-06)


### Features

* **campaign:** deliver campaign steps on push as well as email ([#3584](https://github.com/JiRaska/open-bank-oss/issues/3584)) ([d5fdaf3](https://github.com/JiRaska/open-bank-oss/commit/d5fdaf3f321e433c6a602892bd99398cf517f12a))

## [0.11.0](https://github.com/JiRaska/open-bank-oss/compare/v0.10.0...v0.11.0) (2026-08-06)


### Features

* **campaign:** stop journeys at the campaign's own send cap (ADR-0200 D1, [#3585](https://github.com/JiRaska/open-bank-oss/issues/3585) slice 1) ([#3635](https://github.com/JiRaska/open-bank-oss/issues/3635)) ([9c513e8](https://github.com/JiRaska/open-bank-oss/commit/9c513e83dfc19300a9afe543026ec891063783d3))

## [0.10.0](https://github.com/JiRaska/open-bank-oss/compare/v0.9.2...v0.10.0) (2026-08-06)


### Features

* **campaign:** route journey delivery through the ADR-0219 ContactPolicyGate ([#3665](https://github.com/JiRaska/open-bank-oss/issues/3665)) ([34a8093](https://github.com/JiRaska/open-bank-oss/commit/34a80938df33dfb5d72309ce7a2eb41ed9c9f1b5))

## [0.9.2](https://github.com/JiRaska/open-bank-oss/compare/v0.9.1...v0.9.2) (2026-08-03)


### Bug Fixes

* **campaign,notification:** resolve the EMAIL recipient from partyId, and stop the send log losing a failed handoff ([#3662](https://github.com/JiRaska/open-bank-oss/issues/3662)) ([f050b19](https://github.com/JiRaska/open-bank-oss/commit/f050b198fbdae19a1909a180f00e9bbddce57297))

## [0.9.1](https://github.com/JiRaska/open-bank-oss/compare/v0.9.0...v0.9.1) (2026-08-02)


### Bug Fixes

* **infra:** make the per-service Dockerfiles honest, and keep them that way ([#3392](https://github.com/JiRaska/open-bank-oss/issues/3392)) ([21f2ff4](https://github.com/JiRaska/open-bank-oss/commit/21f2ff497fffb782162a5f8333ac6fff97d6c171)), closes [#3016](https://github.com/JiRaska/open-bank-oss/issues/3016)

## [0.9.0](https://github.com/JiRaska/open-bank-oss/compare/v0.8.0...v0.9.0) (2026-08-02)


### Features

* **campaign:** reach and delivery for every campaign in one call ([#3311](https://github.com/JiRaska/open-bank-oss/issues/3311)) ([cd2eaa3](https://github.com/JiRaska/open-bank-oss/commit/cd2eaa30355f4824534c86f501746ed0d718ed79))

## [0.8.0](https://github.com/JiRaska/open-bank-oss/compare/v0.7.1...v0.8.0) (2026-08-01)


### Features

* **campaign:** show the journey as a funnel, not a table of enums ([#3191](https://github.com/JiRaska/open-bank-oss/issues/3191)) ([6bc3dda](https://github.com/JiRaska/open-bank-oss/commit/6bc3dda5b1ec1ab094335dfcf23e6c6337552aa4))

## [0.7.1](https://github.com/JiRaska/open-bank-oss/compare/v0.7.0...v0.7.1) (2026-08-01)


### Bug Fixes

* **campaign:** activate answered 415 to every caller that sent no body ([#3137](https://github.com/JiRaska/open-bank-oss/issues/3137)) ([3abc53e](https://github.com/JiRaska/open-bank-oss/commit/3abc53e84e3f6b732f9fa228e2be6ff79c13da19))

## [0.7.0](https://github.com/JiRaska/open-bank-oss/compare/v0.6.0...v0.7.0) (2026-08-01)


### Features

* **campaign:** campaign authoring in the console, with the four-eyes gate intact ([#3110](https://github.com/JiRaska/open-bank-oss/issues/3110)) ([4e071db](https://github.com/JiRaska/open-bank-oss/commit/4e071db22b18bb05dd40221ac90f3425fcfc5b38))

## [0.6.0](https://github.com/JiRaska/open-bank-oss/compare/v0.5.0...v0.6.0) (2026-08-01)


### Features

* **campaign:** page and filter the send log instead of reading it whole ([#3111](https://github.com/JiRaska/open-bank-oss/issues/3111)) ([da87baa](https://github.com/JiRaska/open-bank-oss/commit/da87baad0c7d43eafe282a1777f11093a2ddc74a))

## [0.5.0](https://github.com/JiRaska/open-bank-oss/compare/v0.4.2...v0.5.0) (2026-08-01)


### Features

* **campaign:** make the segment catalogue code-defined and visible to marketers ([#3055](https://github.com/JiRaska/open-bank-oss/issues/3055)) ([baa7b6c](https://github.com/JiRaska/open-bank-oss/commit/baa7b6c8729a47eefbf359a0c64cb94d95742dd5))

## [0.4.2](https://github.com/JiRaska/open-bank-oss/compare/v0.4.1...v0.4.2) (2026-08-01)


### Bug Fixes

* **campaign:** start the journey before persisting the enrolment, and keep a bad party local ([#2978](https://github.com/JiRaska/open-bank-oss/issues/2978)) ([ec841cf](https://github.com/JiRaska/open-bank-oss/commit/ec841cf57ba06227e9ad0b333b2b2910c14ebed9)), closes [#2953](https://github.com/JiRaska/open-bank-oss/issues/2953)

## [0.4.1](https://github.com/JiRaska/open-bank-oss/compare/v0.4.0...v0.4.1) (2026-07-31)


### Bug Fixes

* **campaign:** make the consent-event consumer suspend so revocation can reach the DB ([#2973](https://github.com/JiRaska/open-bank-oss/issues/2973)) ([bc9763c](https://github.com/JiRaska/open-bank-oss/commit/bc9763cb7cfba87025f175a8cb402215c01197ca))

## [0.4.0](https://github.com/JiRaska/open-bank-oss/compare/v0.3.7...v0.4.0) (2026-07-31)


### Features

* **campaign:** expose the send log so suppressions are visible outside psql ([#2972](https://github.com/JiRaska/open-bank-oss/issues/2972)) ([91e9b2c](https://github.com/JiRaska/open-bank-oss/commit/91e9b2c51303204674412456f2d03791fe4364b6))

## [0.3.7](https://github.com/JiRaska/open-bank-oss/compare/v0.3.6...v0.3.7) (2026-07-31)


### Bug Fixes

* **campaign:** send ClickHouse query parameters the only way ClickHouse accepts them ([#2921](https://github.com/JiRaska/open-bank-oss/issues/2921)) ([31868c9](https://github.com/JiRaska/open-bank-oss/commit/31868c9d664d8552cb69e4a564cfccd0ba3a0bad))

## [0.3.6](https://github.com/JiRaska/open-bank-oss/compare/v0.3.5...v0.3.6) (2026-07-31)


### Bug Fixes

* **campaign:** give SegmentRule a persistence format it can be read back from ([#2908](https://github.com/JiRaska/open-bank-oss/issues/2908)) ([dde5f18](https://github.com/JiRaska/open-bank-oss/commit/dde5f188ad87698e79e17dd10133143e761a772b))

## [0.3.5](https://github.com/JiRaska/open-bank-oss/compare/v0.3.4...v0.3.5) (2026-07-31)


### Bug Fixes

* **campaign:** store the JSON documents as text so reads stop throwing ([#2902](https://github.com/JiRaska/open-bank-oss/issues/2902)) ([80b7ccb](https://github.com/JiRaska/open-bank-oss/commit/80b7ccb57afb60cf09680ca1126903f7a995663a)), closes [#2749](https://github.com/JiRaska/open-bank-oss/issues/2749)

## [0.3.4](https://github.com/JiRaska/open-bank-oss/compare/v0.3.3...v0.3.4) (2026-07-31)


### Bug Fixes

* **campaign:** evaluate segments against the silver layer that exists ([#2896](https://github.com/JiRaska/open-bank-oss/issues/2896)) ([1916342](https://github.com/JiRaska/open-bank-oss/commit/19163420e6c8121a365ddd2231bb766e4060f28b))

## [0.3.3](https://github.com/JiRaska/open-bank-oss/compare/v0.3.2...v0.3.3) (2026-07-31)


### Bug Fixes

* **campaign:** snake_case column naming + the Temporal namespace the worker polls ([#2881](https://github.com/JiRaska/open-bank-oss/issues/2881)) ([71125c0](https://github.com/JiRaska/open-bank-oss/commit/71125c072ee347c5d0afccbd5964a6c57ddda235)), closes [#2749](https://github.com/JiRaska/open-bank-oss/issues/2749)

## [0.3.2](https://github.com/JiRaska/open-bank-oss/compare/v0.3.1...v0.3.2) (2026-07-31)


### Bug Fixes

* **campaign:** open the management interface the probes and scrape target ([#2870](https://github.com/JiRaska/open-bank-oss/issues/2870)) ([706f2ae](https://github.com/JiRaska/open-bank-oss/commit/706f2ae97feac01e82e6643254e39c76f5e9e725)), closes [#2749](https://github.com/JiRaska/open-bank-oss/issues/2749)

## [0.3.1](https://github.com/JiRaska/open-bank-oss/compare/v0.3.0...v0.3.1) (2026-07-31)


### Bug Fixes

* **campaign:** make the service actually boot — redis, OPA bundle mode, keycloak host ([#2865](https://github.com/JiRaska/open-bank-oss/issues/2865)) ([42d9d3e](https://github.com/JiRaska/open-bank-oss/commit/42d9d3e0ec9dc6ec0943bfcae513a47723c77ce1))

## [0.3.0](https://github.com/JiRaska/open-bank-oss/compare/v0.2.0...v0.3.0) (2026-07-31)


### Features

* **infra:** GitOps component for campaign-service + sandbox deploy wiring ([#2838](https://github.com/JiRaska/open-bank-oss/issues/2838)) ([bebbf84](https://github.com/JiRaska/open-bank-oss/commit/bebbf84ae16f878d5603dfd17ba62e27dfcd696c))

## [0.2.0](https://github.com/JiRaska/open-bank-oss/compare/v0.1.0...v0.2.0) (2026-07-31)


### Features

* **campaign:** campaign-service first slice — deterministic segments, consent-gated Temporal journeys (ADR-0200/0209 D3) ([#2751](https://github.com/JiRaska/open-bank-oss/issues/2751)) ([27e83b4](https://github.com/JiRaska/open-bank-oss/commit/27e83b42c70cc7289d5f684e1ccd40c3f326c14c))
* **feedback:** rendering context and session id on screen feedback (ADR-0192) ([#2176](https://github.com/JiRaska/open-bank-oss/issues/2176)) ([e56b9fd](https://github.com/JiRaska/open-bank-oss/commit/e56b9fdeba384a23ed06c3208b937a7857074b9f))
