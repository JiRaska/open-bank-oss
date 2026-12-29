# Changelog

## [0.6.1](https://github.com/JiRaska/open-bank-oss/compare/vop-service-v0.6.0...vop-service-v0.6.1) (2026-12-26)


### Bug Fixes

* **vop:** report the edge-wide payee check limit as its own outcome ([#20539](https://github.com/JiRaska/open-bank-oss/issues/20539)) ([cea06c1](https://github.com/JiRaska/open-bank-oss/commit/cea06c1eee6c76096278beaf75b36226d57737a2)), refs [#15759](https://github.com/JiRaska/open-bank-oss/issues/15759)

## [0.6.0](https://github.com/JiRaska/open-bank-oss/compare/vop-service-v0.5.6...vop-service-v0.6.0) (2026-12-26)


### Features

* **customer-edge:** bind the payee check into SEPA payment authentication ([#20347](https://github.com/JiRaska/open-bank-oss/issues/20347)) ([7a9ad11](https://github.com/JiRaska/open-bank-oss/commit/7a9ad117994120e3c9c38f6cf4cf98b06487d979))


### Bug Fixes

* **vop:** count the payee check limit per customer for the customer edge ([#20346](https://github.com/JiRaska/open-bank-oss/issues/20346)) ([6273486](https://github.com/JiRaska/open-bank-oss/commit/627348669840dbdaa8a804a7f98f1ab665d072f9))

## [0.5.6](https://github.com/JiRaska/open-bank-oss/compare/vop-service-v0.5.5...vop-service-v0.5.6) (2026-12-15)


### Bug Fixes

* **build:** cap test heap at 2g for five modules ([#18936](https://github.com/JiRaska/open-bank-oss/issues/18936)) ([34ee5d3](https://github.com/JiRaska/open-bank-oss/commit/34ee5d3a522e7634f01dc620f4e58a97c0901d05))

## [0.5.5](https://github.com/JiRaska/open-bank-oss/compare/vop-service-v0.5.4...vop-service-v0.5.5) (2026-12-08)


### Bug Fixes

* **fleet:** apply trace sampling ratios to PSD2, TPP and VoP ([#17944](https://github.com/JiRaska/open-bank-oss/issues/17944)) ([6b4aab2](https://github.com/JiRaska/open-bank-oss/commit/6b4aab2deac0530c4342f21896be1241106602f2))

## [0.5.4](https://github.com/JiRaska/open-bank-oss/compare/vop-service-v0.5.3...vop-service-v0.5.4) (2026-11-14)


### Bug Fixes

* **vop:** check the rate limit without blocking the event loop ([#16080](https://github.com/JiRaska/open-bank-oss/issues/16080)) ([f5acbef](https://github.com/JiRaska/open-bank-oss/commit/f5acbef2fa31114997ce7079213a9178eb6d41e7))

## [0.5.3](https://github.com/JiRaska/open-bank-oss/compare/vop-service-v0.5.2...vop-service-v0.5.3) (2026-10-14)


### Bug Fixes

* audit follow-ups 4-12 — live rules.yaml reads, timeout/pool gates, ADR staleness gate, coverage floors ([#12773](https://github.com/JiRaska/open-bank-oss/issues/12773)) ([09377e6](https://github.com/JiRaska/open-bank-oss/commit/09377e6fe51a06df94b5ad8040c5cc1478c3d416))

## [0.5.2](https://github.com/JiRaska/open-bank-oss/compare/vop-service-v0.5.1...vop-service-v0.5.2) (2026-09-29)


### Bug Fixes

* **admin-ui:** restore trustworthy Test Intelligence evidence ([#10276](https://github.com/JiRaska/open-bank-oss/issues/10276)) ([2c05c91](https://github.com/JiRaska/open-bank-oss/commit/2c05c9161431f3122001c701f24650333ceb4456))

## [0.5.1](https://github.com/JiRaska/open-bank-oss/compare/vop-service-v0.5.0...vop-service-v0.5.1) (2026-09-26)


### Security

* **fleet:** scope OIDC TLS verification=none to %dev in 23 money-path services ([#10869](https://github.com/JiRaska/open-bank-oss/issues/10869)) ([5bfbdb1](https://github.com/JiRaska/open-bank-oss/commit/5bfbdb1f53fdc9a72b2e2812548537d5840fbe68))

## [0.5.0](https://github.com/JiRaska/open-bank-oss/compare/vop-service-v0.4.1...vop-service-v0.5.0) (2026-08-24)


### Features

* **testing:** enforce synthetic taint REST boundaries ([#6724](https://github.com/JiRaska/open-bank-oss/issues/6724)) ([569c856](https://github.com/JiRaska/open-bank-oss/commit/569c85624aa3d6f1933865ae7ebcb69589d7d60d))

## [0.4.1](https://github.com/JiRaska/open-bank-oss/compare/vop-service-v0.4.0...vop-service-v0.4.1) (2026-08-22)


### Bug Fixes

* **docs:** repair the 7 .mmd diagrams that do not parse ([#6496](https://github.com/JiRaska/open-bank-oss/issues/6496)) ([c1e6ad7](https://github.com/JiRaska/open-bank-oss/commit/c1e6ad7b14887db70ec3365747f2ed06d9ec02db))

## [0.4.0](https://github.com/JiRaska/open-bank-oss/compare/vop-service-v0.3.4...vop-service-v0.4.0) (2026-08-18)


### Features

* **ci:** isolate provider-pact verification from main-push build (ADR-0250 Phase 2) ([#5462](https://github.com/JiRaska/open-bank-oss/issues/5462)) ([deca231](https://github.com/JiRaska/open-bank-oss/commit/deca23153b0785265e421fa3c86bde64bf80f222))

## [0.3.4](https://github.com/JiRaska/open-bank-oss/compare/vop-service-v0.3.3...vop-service-v0.3.4) (2026-08-07)


### Bug Fixes

* **libs:** move CDI interceptor bindings out of libs-domain and close the gate hole that hid them ([#3808](https://github.com/JiRaska/open-bank-oss/issues/3808)) ([7316bb1](https://github.com/JiRaska/open-bank-oss/commit/7316bb1257dbf04bf43f2d8498bc7ea8e78cc490))

## [0.3.3](https://github.com/JiRaska/open-bank-oss/compare/vop-service-v0.3.2...vop-service-v0.3.3) (2026-08-07)


### Bug Fixes

* **vop:** correct both payee-name hop URLs — ports were transposed, namespace never existed ([#3968](https://github.com/JiRaska/open-bank-oss/issues/3968)) ([fcabf55](https://github.com/JiRaska/open-bank-oss/commit/fcabf551e34a4385629c4698250bb162fcd62fa4))

## [0.3.3](https://github.com/JiRaska/open-bank-oss/compare/vop-service-v0.3.2...vop-service-v0.3.3) (2026-08-07)


### Bug Fixes

* **vop:** correct both payee-name hop URLs — ports were transposed, namespace never existed ([#3968](https://github.com/JiRaska/open-bank-oss/issues/3968)) ([fcabf55](https://github.com/JiRaska/open-bank-oss/commit/fcabf551e34a4385629c4698250bb162fcd62fa4))

## [0.3.2](https://github.com/JiRaska/open-bank-oss/compare/vop-service-v0.3.1...vop-service-v0.3.2) (2026-08-02)


### Bug Fixes

* **infra:** make the per-service Dockerfiles honest, and keep them that way ([#3392](https://github.com/JiRaska/open-bank-oss/issues/3392)) ([21f2ff4](https://github.com/JiRaska/open-bank-oss/commit/21f2ff497fffb782162a5f8333ac6fff97d6c171)), closes [#3016](https://github.com/JiRaska/open-bank-oss/issues/3016)

## [0.3.1](https://github.com/JiRaska/open-bank-oss/compare/vop-service-v0.3.0...vop-service-v0.3.1) (2026-07-26)


### Bug Fixes

* **authz:** grant ROLE_API to the M2M account, sweep the dead ROLE_SERVICE name, enforce parity ([#2442](https://github.com/JiRaska/open-bank-oss/issues/2442)) ([#2475](https://github.com/JiRaska/open-bank-oss/issues/2475)) ([9f138c1](https://github.com/JiRaska/open-bank-oss/commit/9f138c133051a44c13790578a2864a703bda3425))

## [0.3.0](https://github.com/JiRaska/open-bank-oss/compare/vop-service-v0.2.0...vop-service-v0.3.0) (2026-07-25)


### Features

* **vop:** instrument verification outcomes, no-data reasons and rate-limit decisions ([#2275](https://github.com/JiRaska/open-bank-oss/issues/2275)) ([fc6795a](https://github.com/JiRaska/open-bank-oss/commit/fc6795af7ee129a3ee63675f60e2d520d5d8a019)), closes [#2255](https://github.com/JiRaska/open-bank-oss/issues/2255)

## [0.2.0](https://github.com/JiRaska/open-bank-oss/compare/vop-service-v0.1.0...vop-service-v0.2.0) (2026-07-16)


### Features

* **vop:** add Verification of Payee backend; give control-plane agents episodic memory ([#1195](https://github.com/JiRaska/open-bank-oss/issues/1195)) ([91460fc](https://github.com/JiRaska/open-bank-oss/commit/91460fcc62bb72f4a99953e51e90374597dda9c3))


### Bug Fixes

* **ci:** add vop-service to auto-deploy ALL_SERVICES; give it a Dockerfile ([#1229](https://github.com/JiRaska/open-bank-oss/issues/1229)) ([2bc5158](https://github.com/JiRaska/open-bank-oss/commit/2bc51585b101f6bbe6e3d27f9b39310e0c9ce44f))
* **vop:** match legal forms per token so a different payee is never confirmed ([#1207](https://github.com/JiRaska/open-bank-oss/issues/1207)) ([d808a5c](https://github.com/JiRaska/open-bank-oss/commit/d808a5c64da3ef805a7bb6fc4a8c90544d8fb753)), closes [#1204](https://github.com/JiRaska/open-bank-oss/issues/1204) [#1195](https://github.com/JiRaska/open-bank-oss/issues/1195)
