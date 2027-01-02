# Changelog

## [2.2.0](https://github.com/JiRaska/open-bank-oss/compare/finrep-service-v2.1.1...finrep-service-v2.2.0) (2027-01-02)


### Features

* **finrep:** report FINREP F 12.01 and F 12.02 from recorded allowance movements ([#21086](https://github.com/JiRaska/open-bank-oss/issues/21086)) ([00a3a64](https://github.com/JiRaska/open-bank-oss/commit/00a3a647b5859710813c36fa32ccab2f385d9408))

## [2.1.1](https://github.com/JiRaska/open-bank-oss/compare/finrep-service-v2.1.0...finrep-service-v2.1.1) (2027-01-01)


### Bug Fixes

* **finrep:** report a failed upstream read as an upstream failure ([#20932](https://github.com/JiRaska/open-bank-oss/issues/20932)) ([6d65884](https://github.com/JiRaska/open-bank-oss/commit/6d65884a35c253c0306bbddfbcb82b2a2d93975e))

## [2.1.0](https://github.com/JiRaska/open-bank-oss/compare/finrep-service-v2.0.0...finrep-service-v2.1.0) (2026-12-28)


### Features

* **finrep:** derive F 18.00 and F 19.00 from recorded credit quality ([#20649](https://github.com/JiRaska/open-bank-oss/issues/20649)) ([80fe6c5](https://github.com/JiRaska/open-bank-oss/commit/80fe6c5bcf212d5ec66d6b53078efe0b22fd4e73))

## [2.0.0](https://github.com/JiRaska/open-bank-oss/compare/finrep-service-v1.0.0...finrep-service-v2.0.0) (2026-12-18)


### ⚠ BREAKING CHANGES

* **regulatory:** POST /api/v1/finrep/submissions/{id}/submit on a PACKAGED return now answers 409 NOT_APPROVED; it must be approved by a different person first. A return packaged before V2 has no frozen content and must be packaged again.

### Features

* **regulatory:** [#19214](https://github.com/JiRaska/open-bank-oss/issues/19214) follow-ups: §38d four-eyes, FINREP VALIDATION_FAILED, report forms ([#19231](https://github.com/JiRaska/open-bank-oss/issues/19231)) ([c28c627](https://github.com/JiRaska/open-bank-oss/commit/c28c627bb0131a96997122df38e54b241b9e5ec1))

## [1.0.0](https://github.com/JiRaska/open-bank-oss/compare/finrep-service-v0.22.0...finrep-service-v1.0.0) (2026-12-18)


### ⚠ BREAKING CHANGES

* POST /api/v1/finrep/submissions/{id}/submit on a PACKAGED return now answers 409 NOT_APPROVED; it must be approved by a different person first. A return packaged before V2 has no frozen content and must be packaged again.

### Features

* regulatory submission register (statutory history, FINREP four-eyes, admin-ui register) ([#19215](https://github.com/JiRaska/open-bank-oss/issues/19215)) ([fa14ec1](https://github.com/JiRaska/open-bank-oss/commit/fa14ec151d8b1a246ce9cb114a55ef6bbd6e198a))

## [0.22.0](https://github.com/JiRaska/open-bank-oss/compare/finrep-service-v0.21.0...finrep-service-v0.22.0) (2026-12-08)


### Features

* **finrep:** generate scoped reports from immutable booking sources ([#16693](https://github.com/JiRaska/open-bank-oss/issues/16693)) ([9e826b2](https://github.com/JiRaska/open-bank-oss/commit/9e826b2d53fb906c8d86b475b65d4d66fe6e29eb))

## [0.21.0](https://github.com/JiRaska/open-bank-oss/compare/finrep-service-v0.20.0...finrep-service-v0.21.0) (2026-12-08)


### Features

* **ledger,balance:** book inter-branch payments and reconcile branch books ([#17054](https://github.com/JiRaska/open-bank-oss/issues/17054)) ([80cd852](https://github.com/JiRaska/open-bank-oss/commit/80cd852c0bd4063efc29bef961b72e470ff3a416))

## [0.20.0](https://github.com/JiRaska/open-bank-oss/compare/finrep-service-v0.19.2...finrep-service-v0.20.0) (2026-11-20)


### Features

* **finrep:** enable OpenTelemetry tracing + trace contract ([#16752](https://github.com/JiRaska/open-bank-oss/issues/16752)) ([621c287](https://github.com/JiRaska/open-bank-oss/commit/621c287c64c09f687c1010723cb5ed5c839cd011))

## [0.19.2](https://github.com/JiRaska/open-bank-oss/compare/finrep-service-v0.19.1...finrep-service-v0.19.2) (2026-11-16)


### Bug Fixes

* **delegation,domestic-payment,finrep:** reload outbound mTLS client certificates ([#16413](https://github.com/JiRaska/open-bank-oss/issues/16413)) ([cbd1aeb](https://github.com/JiRaska/open-bank-oss/commit/cbd1aeb831abe581bfd0d317808ca6d49cbf3d11))

## [0.19.1](https://github.com/JiRaska/open-bank-oss/compare/finrep-service-v0.19.0...finrep-service-v0.19.1) (2026-11-13)


### Bug Fixes

* **finrep:** align COREP liquidity previews with EBA 4.2 ([#15671](https://github.com/JiRaska/open-bank-oss/issues/15671)) ([e27b7ab](https://github.com/JiRaska/open-bank-oss/commit/e27b7ab312d784fd1d3f1dc48ac390ff023344c2))
* **finrep:** verify offline XBRL evidence and reject unsourced facts ([#15657](https://github.com/JiRaska/open-bank-oss/issues/15657)) ([f973fb4](https://github.com/JiRaska/open-bank-oss/commit/f973fb4b91a315158a511104b063139c769a51d5))

## [0.19.0](https://github.com/JiRaska/open-bank-oss/compare/finrep-service-v0.18.0...finrep-service-v0.19.0) (2026-11-12)


### Features

* **finrep:** observe staff reporting authorization in OPA ([#15623](https://github.com/JiRaska/open-bank-oss/issues/15623)) ([53786b0](https://github.com/JiRaska/open-bank-oss/commit/53786b0c2c79dd274be7fd2a5b257d29d6891a38)), closes [#15538](https://github.com/JiRaska/open-bank-oss/issues/15538)


### Bug Fixes

* **finrep:** correct COREP own-funds and label frozen evidence ([#15666](https://github.com/JiRaska/open-bank-oss/issues/15666)) ([0020a49](https://github.com/JiRaska/open-bank-oss/commit/0020a49ba357567bd827334076d4e6d396975d5b))

## [0.18.0](https://github.com/JiRaska/open-bank-oss/compare/finrep-service-v0.17.7...finrep-service-v0.18.0) (2026-11-11)


### Features

* **finrep:** add supervisory return submission lifecycle with dry-run transport ([#15537](https://github.com/JiRaska/open-bank-oss/issues/15537)) ([f99faf2](https://github.com/JiRaska/open-bank-oss/commit/f99faf25327f8c04832297a94cf3fe8a0934cd37))

## [0.17.7](https://github.com/JiRaska/open-bank-oss/compare/finrep-service-v0.17.6...finrep-service-v0.17.7) (2026-10-30)


### Bug Fixes

* **finrep:** classify ADR-0344 instrument accounts ([#14290](https://github.com/JiRaska/open-bank-oss/issues/14290)) ([8d34a27](https://github.com/JiRaska/open-bank-oss/commit/8d34a274aaa97da3e28381d06f113f056e6ff12d)), closes [#14284](https://github.com/JiRaska/open-bank-oss/issues/14284)

## [0.17.6](https://github.com/JiRaska/open-bank-oss/compare/finrep-service-v0.17.5...finrep-service-v0.17.6) (2026-10-29)


### Bug Fixes

* **finrep:** verify balance sheet datapoint ids ([#14147](https://github.com/JiRaska/open-bank-oss/issues/14147)) ([287d69f](https://github.com/JiRaska/open-bank-oss/commit/287d69f1473bf196bedd39d53a4383b92c98fd24))

## [0.17.5](https://github.com/JiRaska/open-bank-oss/compare/finrep-service-v0.17.4...finrep-service-v0.17.5) (2026-10-23)


### Bug Fixes

* **finrep:** map ČNB, lombard and nostro overdraft to FINREP sub-lines ([#13602](https://github.com/JiRaska/open-bank-oss/issues/13602)) ([d1546bb](https://github.com/JiRaska/open-bank-oss/commit/d1546bb27e1c3b79ef38beec4bda4a285f9eaddb))

## [0.17.4](https://github.com/JiRaska/open-bank-oss/compare/finrep-service-v0.17.3...finrep-service-v0.17.4) (2026-10-18)


### Bug Fixes

* **finrep:** classify treasury GL codes in the FINREP allowlist and F01/F02 mappers ([#13146](https://github.com/JiRaska/open-bank-oss/issues/13146)) ([1a4308d](https://github.com/JiRaska/open-bank-oss/commit/1a4308d5d140f7fe024276ef5635155f36b19028))

## [0.17.3](https://github.com/JiRaska/open-bank-oss/compare/finrep-service-v0.17.2...finrep-service-v0.17.3) (2026-10-14)


### Bug Fixes

* audit follow-ups 4-12 — live rules.yaml reads, timeout/pool gates, ADR staleness gate, coverage floors ([#12773](https://github.com/JiRaska/open-bank-oss/issues/12773)) ([09377e6](https://github.com/JiRaska/open-bank-oss/commit/09377e6fe51a06df94b5ad8040c5cc1478c3d416))

## [0.17.2](https://github.com/JiRaska/open-bank-oss/compare/finrep-service-v0.17.1...finrep-service-v0.17.2) (2026-10-10)


### Bug Fixes

* **finrep:** report balances, not one month's movements ([#12505](https://github.com/JiRaska/open-bank-oss/issues/12505)) ([272ea30](https://github.com/JiRaska/open-bank-oss/commit/272ea303dade99fc0f3a743ebf0aee9aedfdffe5))

## [0.17.1](https://github.com/JiRaska/open-bank-oss/compare/finrep-service-v0.17.0...finrep-service-v0.17.1) (2026-10-04)


### Bug Fixes

* **docs:** keep every runnable service documentation current ([#11989](https://github.com/JiRaska/open-bank-oss/issues/11989)) ([88b6e08](https://github.com/JiRaska/open-bank-oss/commit/88b6e087386cd885badf22f75cc4694faa0f30bd))

## [0.17.0](https://github.com/JiRaska/open-bank-oss/compare/finrep-service-v0.16.0...finrep-service-v0.17.0) (2026-09-30)


### Features

* **finrep:** carry the risk snapshot's provenance onto COREP templates ([#11538](https://github.com/JiRaska/open-bank-oss/issues/11538)) ([3961c7d](https://github.com/JiRaska/open-bank-oss/commit/3961c7df54357a43bddc5b9f2b1a1a92e19405ef))

## [0.16.0](https://github.com/JiRaska/open-bank-oss/compare/finrep-service-v0.15.1...finrep-service-v0.16.0) (2026-09-29)


### Features

* **finrep:** gap C 02.00 unless the capital was computed under EU CRR ([#11506](https://github.com/JiRaska/open-bank-oss/issues/11506)) ([4dee41c](https://github.com/JiRaska/open-bank-oss/commit/4dee41cc0d851b577a0d39ea69ed47cfc7bf7ebd))

## [0.15.1](https://github.com/JiRaska/open-bank-oss/compare/finrep-service-v0.15.0...finrep-service-v0.15.1) (2026-09-29)


### Security

* **fleet:** scope OIDC TLS verification=none to %dev and gate it ([#10870](https://github.com/JiRaska/open-bank-oss/issues/10870)) ([cf7aa55](https://github.com/JiRaska/open-bank-oss/commit/cf7aa5528809917ccb7e4a94d80f25b2d136c7b4))

## [0.15.0](https://github.com/JiRaska/open-bank-oss/compare/finrep-service-v0.14.0...finrep-service-v0.15.0) (2026-09-29)


### Features

* **finrep:** COREP C 76.00 LCR calculation from the risk engine ([#11112](https://github.com/JiRaska/open-bank-oss/issues/11112)) ([91056ef](https://github.com/JiRaska/open-bank-oss/commit/91056ef9daf507d529525970fd26798c3c0284fb))

## [0.14.0](https://github.com/JiRaska/open-bank-oss/compare/finrep-service-v0.13.0...finrep-service-v0.14.0) (2026-09-29)


### Features

* **finrep:** COREP C 74.00 LCR inflows from the risk engine ([#11100](https://github.com/JiRaska/open-bank-oss/issues/11100)) ([03409a7](https://github.com/JiRaska/open-bank-oss/commit/03409a7cfe005d9c3c7860d0184047bbf168a6fa))

## [0.13.0](https://github.com/JiRaska/open-bank-oss/compare/finrep-service-v0.12.0...finrep-service-v0.13.0) (2026-09-27)


### Features

* **finrep:** render C 02.00 from the engine's CZK total ([#11169](https://github.com/JiRaska/open-bank-oss/issues/11169)) ([7f567a9](https://github.com/JiRaska/open-bank-oss/commit/7f567a976ca57f26daf2d3eafb2a8a68850f451d))

## [0.12.0](https://github.com/JiRaska/open-bank-oss/compare/finrep-service-v0.11.0...finrep-service-v0.12.0) (2026-09-27)


### Features

* **finrep:** COREP C 73.00 LCR outflows from the risk engine ([#11098](https://github.com/JiRaska/open-bank-oss/issues/11098)) ([5b05987](https://github.com/JiRaska/open-bank-oss/commit/5b059872ab495619f5f124554519c14b69bf77bb))

## [0.11.0](https://github.com/JiRaska/open-bank-oss/compare/finrep-service-v0.10.2...finrep-service-v0.11.0) (2026-09-27)


### Features

* **finrep:** COREP C 02.00 own funds requirements from the risk engine ([#11001](https://github.com/JiRaska/open-bank-oss/issues/11001)) ([1bd04df](https://github.com/JiRaska/open-bank-oss/commit/1bd04df13614c8d145dfb116f398d8340bbde461))

## [0.10.2](https://github.com/JiRaska/open-bank-oss/compare/finrep-service-v0.10.1...finrep-service-v0.10.2) (2026-08-27)


### Bug Fixes

* **regulatory:** complete FINREP and COREP previews ([#7296](https://github.com/JiRaska/open-bank-oss/issues/7296)) ([d387b3e](https://github.com/JiRaska/open-bank-oss/commit/d387b3ea51293416dc15a243d248564c2eeacf84))

## [0.10.1](https://github.com/JiRaska/open-bank-oss/compare/finrep-service-v0.10.0...finrep-service-v0.10.1) (2026-08-26)


### Bug Fixes

* **regulatory:** show actual values before first close ([#7228](https://github.com/JiRaska/open-bank-oss/issues/7228)) ([c700d8f](https://github.com/JiRaska/open-bank-oss/commit/c700d8fc091fd2a73547942ea5020d4ee58af959))

## [0.10.0](https://github.com/JiRaska/open-bank-oss/compare/finrep-service-v0.9.4...finrep-service-v0.10.0) (2026-08-26)


### Features

* **finrep:** add XBRL CSV preflight ([#7125](https://github.com/JiRaska/open-bank-oss/issues/7125)) ([5fa1c63](https://github.com/JiRaska/open-bank-oss/commit/5fa1c6351310a9d6094535522887d5cc41f9c3d6))

## [0.9.4](https://github.com/JiRaska/open-bank-oss/compare/finrep-service-v0.9.3...finrep-service-v0.9.4) (2026-08-26)


### Bug Fixes

* **finrep:** restore regulatory previews at runtime ([#7043](https://github.com/JiRaska/open-bank-oss/issues/7043)) ([d688dc4](https://github.com/JiRaska/open-bank-oss/commit/d688dc4c3596bf41cf17abf7b161c4f9b6904882))

## [0.9.3](https://github.com/JiRaska/open-bank-oss/compare/finrep-service-v0.9.2...finrep-service-v0.9.3) (2026-08-26)


### Bug Fixes

* **finrep:** expose official coverage gaps ([#7070](https://github.com/JiRaska/open-bank-oss/issues/7070)) ([4676ba0](https://github.com/JiRaska/open-bank-oss/commit/4676ba03068ecb6ac7004b9958f6802c6460cf94))

## [0.9.2](https://github.com/JiRaska/open-bank-oss/compare/finrep-service-v0.9.1...finrep-service-v0.9.2) (2026-08-26)


### Bug Fixes

* **finrep:** align previews with EBA 4.2 ([#7046](https://github.com/JiRaska/open-bank-oss/issues/7046)) ([72c7ff8](https://github.com/JiRaska/open-bank-oss/commit/72c7ff8a3429abe0ba7b79eda154afb3db60e97e))

## [0.9.1](https://github.com/JiRaska/open-bank-oss/compare/finrep-service-v0.9.0...finrep-service-v0.9.1) (2026-08-26)


### Bug Fixes

* **finrep:** select immutable reporting periods ([#7001](https://github.com/JiRaska/open-bank-oss/issues/7001)) ([9302207](https://github.com/JiRaska/open-bank-oss/commit/9302207dd94677762283f4a6d87c0fdac5ce0bef))

## [0.9.0](https://github.com/JiRaska/open-bank-oss/compare/finrep-service-v0.8.2...finrep-service-v0.9.0) (2026-08-24)


### Features

* **testing:** enforce synthetic taint REST boundaries ([#6724](https://github.com/JiRaska/open-bank-oss/issues/6724)) ([569c856](https://github.com/JiRaska/open-bank-oss/commit/569c85624aa3d6f1933865ae7ebcb69589d7d60d))

## [0.8.2](https://github.com/JiRaska/open-bank-oss/compare/finrep-service-v0.8.1...finrep-service-v0.8.2) (2026-08-21)


### Bug Fixes

* **finrep:** require the ledger's own balance verdict to agree ([#6163](https://github.com/JiRaska/open-bank-oss/issues/6163)) ([49f45e9](https://github.com/JiRaska/open-bank-oss/commit/49f45e93c586f8e40565066571d7909231cc6030)), closes [#6011](https://github.com/JiRaska/open-bank-oss/issues/6011)

## [0.8.1](https://github.com/JiRaska/open-bank-oss/compare/finrep-service-v0.8.0...finrep-service-v0.8.1) (2026-08-20)


### Bug Fixes

* **finrep:** compute isBalanced from an identity that can actually fail ([#6010](https://github.com/JiRaska/open-bank-oss/issues/6010)) ([d7cb756](https://github.com/JiRaska/open-bank-oss/commit/d7cb75630458bdfae6616183aad6fd27ee7dfc91))

## [0.8.0](https://github.com/JiRaska/open-bank-oss/compare/finrep-service-v0.7.1...finrep-service-v0.8.0) (2026-08-18)


### Features

* **ci:** isolate provider-pact verification from main-push build (ADR-0250 Phase 2) ([#5462](https://github.com/JiRaska/open-bank-oss/issues/5462)) ([deca231](https://github.com/JiRaska/open-bank-oss/commit/deca23153b0785265e421fa3c86bde64bf80f222))

## [0.7.1](https://github.com/JiRaska/open-bank-oss/compare/finrep-service-v0.7.0...finrep-service-v0.7.1) (2026-08-16)


### Bug Fixes

* **infra:** give six services an OIDC client they can actually mint from ([#4990](https://github.com/JiRaska/open-bank-oss/issues/4990)) ([f43f88c](https://github.com/JiRaska/open-bank-oss/commit/f43f88c815fd50c32ef797147c6cbc57f060cab0))

## [0.7.0](https://github.com/JiRaska/open-bank-oss/compare/finrep-service-v0.6.5...finrep-service-v0.7.0) (2026-08-15)


### Features

* **ledger:** persist frozen trial balance evidence ([#4826](https://github.com/JiRaska/open-bank-oss/issues/4826)) ([22d8120](https://github.com/JiRaska/open-bank-oss/commit/22d812083c1c1f5d177e4718bdb1e95e12c6f06e))

## [0.6.5](https://github.com/JiRaska/open-bank-oss/compare/finrep-service-v0.6.4...finrep-service-v0.6.5) (2026-08-07)


### Bug Fixes

* **finrep:** open the management port the probes have always asked for ([#4030](https://github.com/JiRaska/open-bank-oss/issues/4030)) ([475e6ea](https://github.com/JiRaska/open-bank-oss/commit/475e6ea04f2adeb8ac50444f5fd38c55affe6fa7))

## [0.6.4](https://github.com/JiRaska/open-bank-oss/compare/finrep-service-v0.6.3...finrep-service-v0.6.4) (2026-08-02)


### Bug Fixes

* **infra:** make the per-service Dockerfiles honest, and keep them that way ([#3392](https://github.com/JiRaska/open-bank-oss/issues/3392)) ([21f2ff4](https://github.com/JiRaska/open-bank-oss/commit/21f2ff497fffb782162a5f8333ac6fff97d6c171)), closes [#3016](https://github.com/JiRaska/open-bank-oss/issues/3016)

## [0.6.3](https://github.com/JiRaska/open-bank-oss/compare/finrep-service-v0.6.2...finrep-service-v0.6.3) (2026-07-26)


### Bug Fixes

* **authz:** grant ROLE_API to the M2M account, sweep the dead ROLE_SERVICE name, enforce parity ([#2442](https://github.com/JiRaska/open-bank-oss/issues/2442)) ([#2475](https://github.com/JiRaska/open-bank-oss/issues/2475)) ([9f138c1](https://github.com/JiRaska/open-bank-oss/commit/9f138c133051a44c13790578a2864a703bda3425))

## [0.6.2](https://github.com/JiRaska/open-bank-oss/compare/finrep-service-v0.6.1...finrep-service-v0.6.2) (2026-07-25)


### Bug Fixes

* **finrep:** realm-issued role names + declare AUTHZ_ENFORCE on finrep/onboarding ([#2394](https://github.com/JiRaska/open-bank-oss/issues/2394)) ([#2403](https://github.com/JiRaska/open-bank-oss/issues/2403)) ([f5c3601](https://github.com/JiRaska/open-bank-oss/commit/f5c3601d0c725d0c548553e4173b58ca755bac3a))

## [0.6.1](https://github.com/JiRaska/open-bank-oss/compare/finrep-service-v0.6.0...finrep-service-v0.6.1) (2026-07-25)


### Bug Fixes

* **finrep:** call the ledger trial-balance path that exists, pinned by a pact ([#2290](https://github.com/JiRaska/open-bank-oss/issues/2290)) ([29bdb9d](https://github.com/JiRaska/open-bank-oss/commit/29bdb9d0e318d1851003a093c878a64386c8bf70))

## [0.6.0](https://github.com/JiRaska/open-bank-oss/compare/finrep-service-v0.5.0...finrep-service-v0.6.0) (2026-07-25)


### Features

* **finrep:** instrument template renders, input size, balance and data gaps ([#2279](https://github.com/JiRaska/open-bank-oss/issues/2279)) ([f10a138](https://github.com/JiRaska/open-bank-oss/commit/f10a138f017bb075990f7eb93a414da5682bad7d)), closes [#2255](https://github.com/JiRaska/open-bank-oss/issues/2255)

## [0.5.0](https://github.com/JiRaska/open-bank-oss/compare/finrep-service-v0.4.0...finrep-service-v0.5.0) (2026-07-08)


### Features

* **finrep:** add COREP C 01.00 own funds first increment ([#606](https://github.com/JiRaska/open-bank-oss/issues/606)) ([03feb29](https://github.com/JiRaska/open-bank-oss/commit/03feb29478c5f8d1ab0906b7649d235c9fb17f85)), closes [#605](https://github.com/JiRaska/open-bank-oss/issues/605)

## [0.4.0](https://github.com/JiRaska/open-bank-oss/compare/finrep-service-v0.3.3...finrep-service-v0.4.0) (2026-07-08)


### Features

* **finrep:** register ArgoCD Application so finrep-service actually deploys ([#547](https://github.com/JiRaska/open-bank-oss/issues/547)) ([b10d63c](https://github.com/JiRaska/open-bank-oss/commit/b10d63cfe1e1a8ba5117248622fdb8aedae12ec2)), closes [#530](https://github.com/JiRaska/open-bank-oss/issues/530)

## [0.3.3](https://github.com/JiRaska/open-bank-oss/compare/finrep-service-v0.3.2...finrep-service-v0.3.3) (2026-07-07)


### Bug Fixes

* **account:** ktlintFormat AccountServiceLifecycleTest — Fleet lint red on main ([#480](https://github.com/JiRaska/open-bank-oss/issues/480)) ([37d303e](https://github.com/JiRaska/open-bank-oss/commit/37d303ef3e804f4cc30b79d8f0632ccfc2d942e7)), closes [#479](https://github.com/JiRaska/open-bank-oss/issues/479)

## [0.3.2](https://github.com/JiRaska/open-bank-oss/compare/finrep-service-v0.3.1...finrep-service-v0.3.2) (2026-07-06)


### Bug Fixes

* set real koverVerify floors for sanctions/finrep/psd2-service ([#288](https://github.com/JiRaska/open-bank-oss/issues/288)) ([b49c139](https://github.com/JiRaska/open-bank-oss/commit/b49c13968c67b34352512b6d10690bab772b2d67))

## [0.3.1](https://github.com/JiRaska/open-bank-oss/compare/finrep-service-v0.3.0...finrep-service-v0.3.1) (2026-06-29)


### Bug Fixes

* **admin-ui:** build deps+build stages on native arch to avoid QEMU SIGILL on x86 ([#2344](https://github.com/JiRaska/open-bank-oss/issues/2344)) ([b6fb6d5](https://github.com/JiRaska/open-bank-oss/commit/b6fb6d5a86a040f0dcc5f489d0b4c8d778c6ec50))
* **admin-ui:** build deps+build stages on native arch to avoid QEMU SIGILL on x86 ([#2358](https://github.com/JiRaska/open-bank-oss/issues/2358)) ([fab840a](https://github.com/JiRaska/open-bank-oss/commit/fab840aafcbc7b63782c8709f9d1bb34e3f4b0cd))
* **customer-edge:** add per-party rate-limit config key (ADR-0132) ([#2501](https://github.com/JiRaska/open-bank-oss/issues/2501)) ([213f528](https://github.com/JiRaska/open-bank-oss/commit/213f52818238585840a7dd18ad98066aebd135bb))
* **infra:** route docker.io CI pulls through ECR pull-through cache — zero NAT ([#2221](https://github.com/JiRaska/open-bank-oss/issues/2221)) ([52caaf2](https://github.com/JiRaska/open-bank-oss/commit/52caaf21097311e077e6ac011d388a7256769d89))
* **notification:** ROLE_CUSTOMER on DELETE, lastUsedAt sweep, IDOR scope ([#2485](https://github.com/JiRaska/open-bank-oss/issues/2485) follow-up) ([#2490](https://github.com/JiRaska/open-bank-oss/issues/2490)) ([4277222](https://github.com/JiRaska/open-bank-oss/commit/4277222937a768f0c3890ed7f57757d726ffa8a5))
* **release:** restore transaction-service entry in release-please manifest ([#2351](https://github.com/JiRaska/open-bank-oss/issues/2351)) ([7694897](https://github.com/JiRaska/open-bank-oss/commit/7694897b8f282fdd529175d24e0cb56139655839)), closes [#2342](https://github.com/JiRaska/open-bank-oss/issues/2342)

## [0.3.0](https://github.com/JiRaska/open-bank-oss/compare/finrep-service-v0.2.0...finrep-service-v0.3.0) (2026-06-27)


### Features

* **admin-ui:** FinOps AI costs card + IAOps anomaly timeline (ADR-0112) ([#2183](https://github.com/JiRaska/open-bank-oss/issues/2183)) ([225cc57](https://github.com/JiRaska/open-bank-oss/commit/225cc574b6eabc543f00aedc7871b0981ac0dbfa))


### Bug Fixes

* **sepa-payment,analytics,clearing-simulator,finrep,fx,customer-edge,security-scanner:** inject Clock for DST determinism (ADR-0100 Layer 1, Refs [#1612](https://github.com/JiRaska/open-bank-oss/issues/1612)) ([#2174](https://github.com/JiRaska/open-bank-oss/issues/2174)) ([51a872e](https://github.com/JiRaska/open-bank-oss/commit/51a872ec0ce0b9f888226ca94ffcfb9f392174c2))

## [0.2.0](https://github.com/JiRaska/open-bank-oss/compare/finrep-service-v0.1.0...finrep-service-v0.2.0) (2026-06-25)


### Features

* **finrep:** openbank-finrep-service Phase 1 — FINREP F01.01+F02.00 (ADR-0097) ([#1954](https://github.com/JiRaska/open-bank-oss/issues/1954)) ([81300db](https://github.com/JiRaska/open-bank-oss/commit/81300dbd0e43f8ef750ee1b749f54320c7c99ce6))


### Bug Fixes

* **lint:** resolve fleet-wide ktlint/compile violations (Refs [#1968](https://github.com/JiRaska/open-bank-oss/issues/1968)) ([#1971](https://github.com/JiRaska/open-bank-oss/issues/1971)) ([92dc2d6](https://github.com/JiRaska/open-bank-oss/commit/92dc2d636d857b526c8276e2647de440c540577b))
