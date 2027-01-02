# Changelog

## [0.22.0](https://github.com/JiRaska/open-bank-oss/compare/sanctions-service-v0.21.4...sanctions-service-v0.22.0) (2027-01-02)


### Features

* **sanctions:** report whether a screening result is complete ([#20898](https://github.com/JiRaska/open-bank-oss/issues/20898)) ([5bcc512](https://github.com/JiRaska/open-bank-oss/commit/5bcc512c0c50447885e2410e4edf81f4fca41f64))

## [0.21.4](https://github.com/JiRaska/open-bank-oss/compare/sanctions-service-v0.21.3...sanctions-service-v0.21.4) (2026-11-18)


### Bug Fixes

* **sanctions:** bind the agent CLEAR approval to the request that consumed it ([#16593](https://github.com/JiRaska/open-bank-oss/issues/16593)) ([e129475](https://github.com/JiRaska/open-bank-oss/commit/e1294759059046e9218d1cc805373e84c21f125c))

## [0.21.3](https://github.com/JiRaska/open-bank-oss/compare/sanctions-service-v0.21.2...sanctions-service-v0.21.3) (2026-11-17)


### Security

* **sanctions:** agent as four-eyes maker on behalf of a person, human checker ([#16455](https://github.com/JiRaska/open-bank-oss/issues/16455)) ([5748892](https://github.com/JiRaska/open-bank-oss/commit/57488924909878bba2957fdf4a787e8dfaedde2b))

## [0.21.2](https://github.com/JiRaska/open-bank-oss/compare/sanctions-service-v0.21.1...sanctions-service-v0.21.2) (2026-11-15)


### Bug Fixes

* **sanctions:** never demote a whole-name HIT on token structure ([#16284](https://github.com/JiRaska/open-bank-oss/issues/16284)) ([a7b2cfb](https://github.com/JiRaska/open-bank-oss/commit/a7b2cfb02a51b10b44b0f79ca0a21c7b324e2702))

## [0.21.1](https://github.com/JiRaska/open-bank-oss/compare/sanctions-service-v0.21.0...sanctions-service-v0.21.1) (2026-11-15)


### Bug Fixes

* **sanctions:** stop a shared given name from matching unrelated listed persons ([#16258](https://github.com/JiRaska/open-bank-oss/issues/16258)) ([4dba082](https://github.com/JiRaska/open-bank-oss/commit/4dba0828e08465f48d5f6be6197921bc49421166))

## [0.21.0](https://github.com/JiRaska/open-bank-oss/compare/sanctions-service-v0.20.0...sanctions-service-v0.21.0) (2026-11-14)


### Features

* **sanctions:** load FATF jurisdiction statements of October 2026 ([#16097](https://github.com/JiRaska/open-bank-oss/issues/16097)) ([4d7b4eb](https://github.com/JiRaska/open-bank-oss/commit/4d7b4eb09e18df7320e93069832a7f70e6153393))

## [0.20.0](https://github.com/JiRaska/open-bank-oss/compare/sanctions-service-v0.19.1...sanctions-service-v0.20.0) (2026-11-13)


### Features

* **sanctions:** ongoing monitoring by delta with a monitored-subject registry (off by default) ([#15897](https://github.com/JiRaska/open-bank-oss/issues/15897)) ([c0a0ea5](https://github.com/JiRaska/open-bank-oss/commit/c0a0ea5b80530c84a0fb1e4e7fd60b854a2b3bfd))

## [0.19.1](https://github.com/JiRaska/open-bank-oss/compare/sanctions-service-v0.19.0...sanctions-service-v0.19.1) (2026-11-13)


### Bug Fixes

* **sanctions:** record the authenticated principal as reviewer, not a body field ([#15812](https://github.com/JiRaska/open-bank-oss/issues/15812)) ([416a88c](https://github.com/JiRaska/open-bank-oss/commit/416a88c0721936881d0ffaab274739ff1aac86b0)), closes [#15748](https://github.com/JiRaska/open-bank-oss/issues/15748)

## [0.19.0](https://github.com/JiRaska/open-bank-oss/compare/sanctions-service-v0.18.6...sanctions-service-v0.19.0) (2026-11-12)


### Features

* **sanctions:** add screening profiles, country and bank identifier to the v3 screen ([#15743](https://github.com/JiRaska/open-bank-oss/issues/15743)) ([07180dd](https://github.com/JiRaska/open-bank-oss/commit/07180dd5547acb6b35e0916f2d522d044c29f030))
* **sanctions:** serve a private-CA mTLS listener on 8443 beside the plain port ([#15783](https://github.com/JiRaska/open-bank-oss/issues/15783)) ([9abdbd5](https://github.com/JiRaska/open-bank-oss/commit/9abdbd5705b9b6c0fa0b20136338bedff37ad2d0))

## [0.18.6](https://github.com/JiRaska/open-bank-oss/compare/sanctions-service-v0.18.5...sanctions-service-v0.18.6) (2026-11-12)


### Bug Fixes

* **sanctions:** unwrap legacy jsonb string payloads so check list reads again ([#15606](https://github.com/JiRaska/open-bank-oss/issues/15606)) ([c15d88f](https://github.com/JiRaska/open-bank-oss/commit/c15d88f8fc990629a103d02ed25e7a0a3483513c))

## [0.18.5](https://github.com/JiRaska/open-bank-oss/compare/sanctions-service-v0.18.4...sanctions-service-v0.18.5) (2026-11-07)


### Bug Fixes

* **sanctions:** initialize missing publication state ([#15140](https://github.com/JiRaska/open-bank-oss/issues/15140)) ([454cb53](https://github.com/JiRaska/open-bank-oss/commit/454cb53aa48d4b24795816dcfad6371c98caf414))

## [0.18.4](https://github.com/JiRaska/open-bank-oss/compare/sanctions-service-v0.18.3...sanctions-service-v0.18.4) (2026-11-06)


### Bug Fixes

* **sanctions:** defer single-list refresh to the scheduler and add a 202 v2 trigger ([#14785](https://github.com/JiRaska/open-bank-oss/issues/14785)) ([cc21e6a](https://github.com/JiRaska/open-bank-oss/commit/cc21e6aa47c13df81378bf11a4d5c598d9a8bcf1))

## [0.18.3](https://github.com/JiRaska/open-bank-oss/compare/sanctions-service-v0.18.2...sanctions-service-v0.18.3) (2026-10-29)


### Bug Fixes

* **aml:** publish high-risk oversight triggers ([#14151](https://github.com/JiRaska/open-bank-oss/issues/14151)) ([f7d1363](https://github.com/JiRaska/open-bank-oss/commit/f7d1363da164ac94e18dcc044be210b3d50a7ff5))

## [0.18.2](https://github.com/JiRaska/open-bank-oss/compare/sanctions-service-v0.18.1...sanctions-service-v0.18.2) (2026-10-27)


### Bug Fixes

* **sanctions:** preserve JSONB payloads in reactive persistence ([#13084](https://github.com/JiRaska/open-bank-oss/issues/13084)) ([acc9f60](https://github.com/JiRaska/open-bank-oss/commit/acc9f60c8bed588c2a611436473e13abbf7fc1c2))
* **sanctions:** src/main touched -&gt; patch release. Refs [#11948](https://github.com/JiRaska/open-bank-oss/issues/11948) ([acc9f60](https://github.com/JiRaska/open-bank-oss/commit/acc9f60c8bed588c2a611436473e13abbf7fc1c2))

## [0.18.1](https://github.com/JiRaska/open-bank-oss/compare/sanctions-service-v0.18.0...sanctions-service-v0.18.1) (2026-10-26)


### Bug Fixes

* **fraud:** share the financial-crime vocabulary in openbank-libs-fincrime ([#13770](https://github.com/JiRaska/open-bank-oss/issues/13770)) ([bc45331](https://github.com/JiRaska/open-bank-oss/commit/bc4533123a2d8b52ba0b5e3bdfefaa91a712d6f2))

## [0.18.0](https://github.com/JiRaska/open-bank-oss/compare/sanctions-service-v0.17.0...sanctions-service-v0.18.0) (2026-10-18)


### Features

* **sanctions:** workflow-liveness heartbeats for five scheduled jobs ([#13153](https://github.com/JiRaska/open-bank-oss/issues/13153)) ([c352a0e](https://github.com/JiRaska/open-bank-oss/commit/c352a0ec0d75d439a85132070a1e77aa4e8052b4))

## [0.17.0](https://github.com/JiRaska/open-bank-oss/compare/sanctions-service-v0.16.1...sanctions-service-v0.17.0) (2026-10-16)


### Features

* **approval:** ADR-0227 D1 canonical ApprovalItem + D3 inbox amount/risk/age filters ([#12768](https://github.com/JiRaska/open-bank-oss/issues/12768)) ([5cc84e1](https://github.com/JiRaska/open-bank-oss/commit/5cc84e195a86d8453e3af84d73d70329940cd006))

## [0.16.1](https://github.com/JiRaska/open-bank-oss/compare/sanctions-service-v0.16.0...sanctions-service-v0.16.1) (2026-10-14)


### Bug Fixes

* audit follow-ups 4-12 — live rules.yaml reads, timeout/pool gates, ADR staleness gate, coverage floors ([#12773](https://github.com/JiRaska/open-bank-oss/issues/12773)) ([09377e6](https://github.com/JiRaska/open-bank-oss/commit/09377e6fe51a06df94b5ad8040c5cc1478c3d416))

## [0.16.0](https://github.com/JiRaska/open-bank-oss/compare/sanctions-service-v0.15.4...sanctions-service-v0.16.0) (2026-10-09)


### Features

* **libs:** purge SENT outbox rows fleet-wide with one shared retention job ([#11899](https://github.com/JiRaska/open-bank-oss/issues/11899)) ([b322ed7](https://github.com/JiRaska/open-bank-oss/commit/b322ed7116137ecc8f132dc79cd79444c995bb2f))

## [0.15.4](https://github.com/JiRaska/open-bank-oss/compare/sanctions-service-v0.15.3...sanctions-service-v0.15.4) (2026-10-07)


### Bug Fixes

* **approval:** preserve verified maker actor kind ([#12159](https://github.com/JiRaska/open-bank-oss/issues/12159)) ([74cba34](https://github.com/JiRaska/open-bank-oss/commit/74cba348b75c0b318902c033bf81356ddba32393))

## [0.15.3](https://github.com/JiRaska/open-bank-oss/compare/sanctions-service-v0.15.2...sanctions-service-v0.15.3) (2026-10-07)


### Bug Fixes

* **sanctions:** fence list publication across pods ([#11558](https://github.com/JiRaska/open-bank-oss/issues/11558)) ([6a30656](https://github.com/JiRaska/open-bank-oss/commit/6a3065680e62cbb2f0445a6b5632fde992ddbe7e))

## [0.15.2](https://github.com/JiRaska/open-bank-oss/compare/sanctions-service-v0.15.1...sanctions-service-v0.15.2) (2026-10-04)


### Security

* **libs,infra:** harden XML/TLS and patch LiteLLM PyJWT ([#12036](https://github.com/JiRaska/open-bank-oss/issues/12036)) ([66a1099](https://github.com/JiRaska/open-bank-oss/commit/66a109909a55ada01edea51509d33c9190ec666f))

## [0.15.1](https://github.com/JiRaska/open-bank-oss/compare/sanctions-service-v0.15.0...sanctions-service-v0.15.1) (2026-10-03)


### Performance

* **libs:** warm the JVM before reporting ready ([#11894](https://github.com/JiRaska/open-bank-oss/issues/11894)) ([49bf354](https://github.com/JiRaska/open-bank-oss/commit/49bf3545d95e01b14d0ffe1ede3dc827b1106667))

## [0.15.0](https://github.com/JiRaska/open-bank-oss/compare/sanctions-service-v0.14.1...sanctions-service-v0.15.0) (2026-09-29)


### Features

* **sanctions:** publish SANCTIONS_LIST_CHANGED event with content-level diff ([#4468](https://github.com/JiRaska/open-bank-oss/issues/4468)) ([f76d9cf](https://github.com/JiRaska/open-bank-oss/commit/f76d9cffee95820397d212d877988b5d9b37f681))

## [0.14.1](https://github.com/JiRaska/open-bank-oss/compare/sanctions-service-v0.14.0...sanctions-service-v0.14.1) (2026-09-26)


### Security

* **fleet:** scope OIDC TLS verification=none to %dev in 23 money-path services ([#10869](https://github.com/JiRaska/open-bank-oss/issues/10869)) ([5bfbdb1](https://github.com/JiRaska/open-bank-oss/commit/5bfbdb1f53fdc9a72b2e2812548537d5840fbe68))

## [0.14.0](https://github.com/JiRaska/open-bank-oss/compare/sanctions-service-v0.13.2...sanctions-service-v0.14.0) (2026-09-24)


### Features

* **sanctions:** import the Czech national sanctions list (MZV) ([#10759](https://github.com/JiRaska/open-bank-oss/issues/10759)) ([b2f95c3](https://github.com/JiRaska/open-bank-oss/commit/b2f95c3556ff8eb5d7941c82a1612998ffce78c6)), closes [#10757](https://github.com/JiRaska/open-bank-oss/issues/10757)

## [0.13.2](https://github.com/JiRaska/open-bank-oss/compare/sanctions-service-v0.13.1...sanctions-service-v0.13.2) (2026-09-24)


### Bug Fixes

* **sanctions:** keep multi-line quoted CSV fields in one record ([#10735](https://github.com/JiRaska/open-bank-oss/issues/10735)) ([b810036](https://github.com/JiRaska/open-bank-oss/commit/b8100369f96e18a1a86bc6525654316723bcef1f)), closes [#10734](https://github.com/JiRaska/open-bank-oss/issues/10734)

## [0.13.1](https://github.com/JiRaska/open-bank-oss/compare/sanctions-service-v0.13.0...sanctions-service-v0.13.1) (2026-09-24)


### Bug Fixes

* **sanctions:** report list size, not upserted-row delta, as entry count ([#10722](https://github.com/JiRaska/open-bank-oss/issues/10722)) ([550a6d6](https://github.com/JiRaska/open-bank-oss/commit/550a6d6c74c876bbc139837cfa44fefb0e1901fd)), closes [#10721](https://github.com/JiRaska/open-bank-oss/issues/10721)

## [0.13.0](https://github.com/JiRaska/open-bank-oss/compare/sanctions-service-v0.12.0...sanctions-service-v0.13.0) (2026-09-13)


### Features

* **sanctions:** answer 202 on refresh-all and defer imports to the scheduler ([#9184](https://github.com/JiRaska/open-bank-oss/issues/9184)) ([056d5e7](https://github.com/JiRaska/open-bank-oss/commit/056d5e774a16702e590030c6d6b74295b9920c15))


### Bug Fixes

* **sanctions:** guard sanctions_outbox created_at plausibility at INSERT ([#9319](https://github.com/JiRaska/open-bank-oss/issues/9319)) ([33d0d87](https://github.com/JiRaska/open-bank-oss/commit/33d0d87f81cf5434db710f3c7374b189b8385ec6))

## [0.12.0](https://github.com/JiRaska/open-bank-oss/compare/sanctions-service-v0.11.2...sanctions-service-v0.12.0) (2026-09-08)


### Features

* **sanctions:** import EU consolidated list from the first-party FSF feed with named import outcomes ([#8689](https://github.com/JiRaska/open-bank-oss/issues/8689)) ([f24c887](https://github.com/JiRaska/open-bank-oss/commit/f24c887227697e9c94925a53eca030590fd6d233))


### Bug Fixes

* **sanctions,party,libs-runtime,ci:** fleet-fuzz findings — null listTypes 500, malformed multipart 500, fuzz-env pepper ([#8942](https://github.com/JiRaska/open-bank-oss/issues/8942)) ([4b9687f](https://github.com/JiRaska/open-bank-oss/commit/4b9687f93cefe73517c9f75b8de41c7d70a9ac60))
* **sanctions:** publish PEP_GLOBAL, the seeded list the spec omitted ([#6015](https://github.com/JiRaska/open-bank-oss/issues/6015)) ([9736f9d](https://github.com/JiRaska/open-bank-oss/commit/9736f9d5c9e42a2247a107d0d32cb348d333e010))
* **sanctions:** reject an unrecognised listTypes entry instead of silently narrowing the screen ([#8715](https://github.com/JiRaska/open-bank-oss/issues/8715)) ([de2bb9a](https://github.com/JiRaska/open-bank-oss/commit/de2bb9a0f423554bac11e34b46e40e8c357d5e8d))

## [0.11.2](https://github.com/JiRaska/open-bank-oss/compare/sanctions-service-v0.11.1...sanctions-service-v0.11.2) (2026-09-03)


### Bug Fixes

* **sanctions:** drop EPOCH defaults from SanctionsEntry and entity timestamps ([#8405](https://github.com/JiRaska/open-bank-oss/issues/8405)) ([ade55c6](https://github.com/JiRaska/open-bank-oss/commit/ade55c616772265852edea8c0e9f1b61565604d0))

## [0.11.1](https://github.com/JiRaska/open-bank-oss/compare/sanctions-service-v0.11.0...sanctions-service-v0.11.1) (2026-09-03)


### Bug Fixes

* **psd2,sanctions:** a null JSON array element is a 400, not a 500 ([#7867](https://github.com/JiRaska/open-bank-oss/issues/7867)) ([#8003](https://github.com/JiRaska/open-bank-oss/issues/8003)) ([28eb8a3](https://github.com/JiRaska/open-bank-oss/commit/28eb8a3dee81237b6f07b5bf9e6e0f4dbe4e8f0f))

## [0.11.0](https://github.com/JiRaska/open-bank-oss/compare/sanctions-service-v0.10.1...sanctions-service-v0.11.0) (2026-08-24)


### Features

* **libs:** persist synthetic outbox taint ([#6731](https://github.com/JiRaska/open-bank-oss/issues/6731)) ([f8d165d](https://github.com/JiRaska/open-bank-oss/commit/f8d165dd695cc63ad0181ac97f4303b26c4ded18))

## [0.10.1](https://github.com/JiRaska/open-bank-oss/compare/sanctions-service-v0.10.0...sanctions-service-v0.10.1) (2026-08-22)


### Bug Fixes

* **fleet:** stop event handlers acking work they did not do, and gate it ([#5719](https://github.com/JiRaska/open-bank-oss/issues/5719)) ([7b1c78d](https://github.com/JiRaska/open-bank-oss/commit/7b1c78d5b6a7223a05ad9b52860f5e0aac7db9d3))

## [0.10.0](https://github.com/JiRaska/open-bank-oss/compare/sanctions-service-v0.9.2...sanctions-service-v0.10.0) (2026-08-18)


### Features

* **ci:** isolate provider-pact verification from main-push build (ADR-0250 Phase 2) ([#5462](https://github.com/JiRaska/open-bank-oss/issues/5462)) ([deca231](https://github.com/JiRaska/open-bank-oss/commit/deca23153b0785265e421fa3c86bde64bf80f222))


### Bug Fixes

* **libs-runtime:** switch AbstractOutboxDispatcher.metrics to constructor injection ([#5199](https://github.com/JiRaska/open-bank-oss/issues/5199)) ([1d07563](https://github.com/JiRaska/open-bank-oss/commit/1d075635ef70004e8b9b50475cd97aa31c9beafd)), closes [#5128](https://github.com/JiRaska/open-bank-oss/issues/5128)

## [0.9.2](https://github.com/JiRaska/open-bank-oss/compare/sanctions-service-v0.9.1...sanctions-service-v0.9.2) (2026-08-18)


### Bug Fixes

* **sanctions:** add sourceService to audit-attribution outbox payload ([#5343](https://github.com/JiRaska/open-bank-oss/issues/5343)) ([74b609f](https://github.com/JiRaska/open-bank-oss/commit/74b609f52ab65c13aa7ec591a0136729b5e11fb2)), closes [#5256](https://github.com/JiRaska/open-bank-oss/issues/5256)

## [0.9.1](https://github.com/JiRaska/open-bank-oss/compare/sanctions-service-v0.9.0...sanctions-service-v0.9.1) (2026-08-17)


### Bug Fixes

* **libs-domain:** read markFailed's persisted status instead of predicting it ([#5203](https://github.com/JiRaska/open-bank-oss/issues/5203)) ([14fae69](https://github.com/JiRaska/open-bank-oss/commit/14fae6995e78bfa47f18aba75a6da056b2f62a7a)), closes [#5128](https://github.com/JiRaska/open-bank-oss/issues/5128)

## [0.9.0](https://github.com/JiRaska/open-bank-oss/compare/sanctions-service-v0.8.3...sanctions-service-v0.9.0) (2026-08-13)


### Features

* **sanctions:** differentiate the analyst-review event from the screening event ([#4552](https://github.com/JiRaska/open-bank-oss/issues/4552)) ([b341777](https://github.com/JiRaska/open-bank-oss/commit/b341777dbe31f451c33b88c34258bb8f5d200f78)), closes [#1035](https://github.com/JiRaska/open-bank-oss/issues/1035)

## [0.8.3](https://github.com/JiRaska/open-bank-oss/compare/sanctions-service-v0.8.2...sanctions-service-v0.8.3) (2026-08-08)


### Bug Fixes

* send occurredAt on the four non-money-path domain-event producers ([#3926](https://github.com/JiRaska/open-bank-oss/issues/3926)) ([4a2080c](https://github.com/JiRaska/open-bank-oss/commit/4a2080c3a4de10b2a858b7111ac83d63c60114d1))

## [0.8.2](https://github.com/JiRaska/open-bank-oss/compare/sanctions-service-v0.8.1...sanctions-service-v0.8.2) (2026-08-08)


### Bug Fixes

* **sanctions:** make the scheduled-refresh de-duplication zone-consistent, and retire two accounting-clock exemptions ([#3889](https://github.com/JiRaska/open-bank-oss/issues/3889)) ([6b0ad07](https://github.com/JiRaska/open-bank-oss/commit/6b0ad078e1fed00599943752f5f3c61c8df55d46))

## [0.8.1](https://github.com/JiRaska/open-bank-oss/compare/sanctions-service-v0.8.0...sanctions-service-v0.8.1) (2026-08-03)


### Security

* **sanctions:** scope a sanctions.clear approval to the check being decided ([#3523](https://github.com/JiRaska/open-bank-oss/issues/3523)) ([6cd709a](https://github.com/JiRaska/open-bank-oss/commit/6cd709afe419019e8412138ecfa043daf6f82610)), closes [#3521](https://github.com/JiRaska/open-bank-oss/issues/3521)

## [0.8.0](https://github.com/JiRaska/open-bank-oss/compare/sanctions-service-v0.7.8...sanctions-service-v0.8.0) (2026-08-03)


### Features

* **sanctions:** serve the checker's pending-approvals queue ([#3506](https://github.com/JiRaska/open-bank-oss/issues/3506)) ([a1b9010](https://github.com/JiRaska/open-bank-oss/commit/a1b9010628461acb36d2c11135bfe1c96a83cbd7))

## [0.7.8](https://github.com/JiRaska/open-bank-oss/compare/sanctions-service-v0.7.7...sanctions-service-v0.7.8) (2026-08-02)


### Performance

* **sanctions:** let the screening search reach the trigram index it already has ([#3426](https://github.com/JiRaska/open-bank-oss/issues/3426)) ([b5435f3](https://github.com/JiRaska/open-bank-oss/commit/b5435f3af5e3c30d39cca37e317a71f627924a28)), closes [#3265](https://github.com/JiRaska/open-bank-oss/issues/3265) [#3264](https://github.com/JiRaska/open-bank-oss/issues/3264)

## [0.7.7](https://github.com/JiRaska/open-bank-oss/compare/sanctions-service-v0.7.6...sanctions-service-v0.7.7) (2026-08-02)


### Bug Fixes

* **infra:** make the per-service Dockerfiles honest, and keep them that way ([#3392](https://github.com/JiRaska/open-bank-oss/issues/3392)) ([21f2ff4](https://github.com/JiRaska/open-bank-oss/commit/21f2ff497fffb782162a5f8333ac6fff97d6c171)), closes [#3016](https://github.com/JiRaska/open-bank-oss/issues/3016)

## [0.7.6](https://github.com/JiRaska/open-bank-oss/compare/sanctions-service-v0.7.5...sanctions-service-v0.7.6) (2026-08-02)


### Bug Fixes

* **sanctions:** merge on the review path, so a screening hit can actually be dispositioned ([#3378](https://github.com/JiRaska/open-bank-oss/issues/3378)) ([216127d](https://github.com/JiRaska/open-bank-oss/commit/216127d53ececfcd3cb76d9ec08d1a869a52b3ef)), closes [#3375](https://github.com/JiRaska/open-bank-oss/issues/3375)

## [0.7.5](https://github.com/JiRaska/open-bank-oss/compare/sanctions-service-v0.7.4...sanctions-service-v0.7.5) (2026-08-02)


### Bug Fixes

* **sanctions:** replay the stored check when a concurrent writer wins the idempotency key ([#3340](https://github.com/JiRaska/open-bank-oss/issues/3340)) ([13ec4a1](https://github.com/JiRaska/open-bank-oss/commit/13ec4a145b47ed7a1b00ca780e18519f77957fdc)), closes [#3264](https://github.com/JiRaska/open-bank-oss/issues/3264)

## [0.7.4](https://github.com/JiRaska/open-bank-oss/compare/sanctions-service-v0.7.3...sanctions-service-v0.7.4) (2026-08-01)


### Bug Fixes

* **approvals:** a null JSON body on the four-eyes decide endpoint returned 500 ([#3029](https://github.com/JiRaska/open-bank-oss/issues/3029)) ([#3032](https://github.com/JiRaska/open-bank-oss/issues/3032)) ([36ff2ac](https://github.com/JiRaska/open-bank-oss/commit/36ff2ac571df954a408f80fa7d661967953d6144))

## [0.7.3](https://github.com/JiRaska/open-bank-oss/compare/sanctions-service-v0.7.2...sanctions-service-v0.7.3) (2026-07-26)


### Bug Fixes

* **authz:** grant ROLE_API to the M2M account, sweep the dead ROLE_SERVICE name, enforce parity ([#2442](https://github.com/JiRaska/open-bank-oss/issues/2442)) ([#2475](https://github.com/JiRaska/open-bank-oss/issues/2475)) ([9f138c1](https://github.com/JiRaska/open-bank-oss/commit/9f138c133051a44c13790578a2864a703bda3425))

## [0.7.2](https://github.com/JiRaska/open-bank-oss/compare/sanctions-service-v0.7.1...sanctions-service-v0.7.2) (2026-07-17)


### Bug Fixes

* **sanctions:** atomic FOR UPDATE SKIP LOCKED outbox claim ([#1201](https://github.com/JiRaska/open-bank-oss/issues/1201)) ([#1542](https://github.com/JiRaska/open-bank-oss/issues/1542)) ([3a74c43](https://github.com/JiRaska/open-bank-oss/commit/3a74c4374f7c659836150f760329bf08cae49442))

## [0.7.1](https://github.com/JiRaska/open-bank-oss/compare/sanctions-service-v0.7.0...sanctions-service-v0.7.1) (2026-07-17)


### Bug Fixes

* **sanctions:** stop rewriting every row twice on every PEP_GLOBAL refresh (issue [#1432](https://github.com/JiRaska/open-bank-oss/issues/1432)) ([#1505](https://github.com/JiRaska/open-bank-oss/issues/1505)) ([03884b7](https://github.com/JiRaska/open-bank-oss/commit/03884b751d98ff12e635d7f4883171c5de32f6da))

## [0.7.0](https://github.com/JiRaska/open-bank-oss/compare/sanctions-service-v0.6.5...sanctions-service-v0.7.0) (2026-07-14)


### Features

* **governance:** four-eyes vocabulary for fx/consent/sanctions + sanctions OPA bootstrap ([#1006](https://github.com/JiRaska/open-bank-oss/issues/1006)) ([f5d589e](https://github.com/JiRaska/open-bank-oss/commit/f5d589e17d6bb8c1ed7abfa74f732d2b171fd3f9))


### Bug Fixes

* **sanctions:** fail loud, not silent, when a stored entry row is malformed ([#1101](https://github.com/JiRaska/open-bank-oss/issues/1101)) ([a75d887](https://github.com/JiRaska/open-bank-oss/commit/a75d88781ad8843ea9734b60b173d1e22c6234ee))

## [0.6.5](https://github.com/JiRaska/open-bank-oss/compare/sanctions-service-v0.6.4...sanctions-service-v0.6.5) (2026-07-08)


### Bug Fixes

* **sanctions:** wire scheduled refresh to the real feed importer ([#550](https://github.com/JiRaska/open-bank-oss/issues/550)) ([e4773f2](https://github.com/JiRaska/open-bank-oss/commit/e4773f268077c481b4e05c463da29d3812e25a4c))

## [0.6.4](https://github.com/JiRaska/open-bank-oss/compare/sanctions-service-v0.6.3...sanctions-service-v0.6.4) (2026-07-07)


### Bug Fixes

* **account:** ktlintFormat AccountServiceLifecycleTest — Fleet lint red on main ([#480](https://github.com/JiRaska/open-bank-oss/issues/480)) ([37d303e](https://github.com/JiRaska/open-bank-oss/commit/37d303ef3e804f4cc30b79d8f0632ccfc2d942e7)), closes [#479](https://github.com/JiRaska/open-bank-oss/issues/479)

## [0.6.3](https://github.com/JiRaska/open-bank-oss/compare/sanctions-service-v0.6.2...sanctions-service-v0.6.3) (2026-07-06)


### Bug Fixes

* set real koverVerify floors for sanctions/finrep/psd2-service ([#288](https://github.com/JiRaska/open-bank-oss/issues/288)) ([b49c139](https://github.com/JiRaska/open-bank-oss/commit/b49c13968c67b34352512b6d10690bab772b2d67))

## [0.6.2](https://github.com/JiRaska/open-bank-oss/compare/sanctions-service-v0.6.1...sanctions-service-v0.6.2) (2026-07-02)


### Security

* **docker-svc:** pin all Dockerfile base images to digest (Scorecard Pinned-Dependencies) ([#103](https://github.com/JiRaska/open-bank-oss/issues/103)) ([27c2dab](https://github.com/JiRaska/open-bank-oss/commit/27c2dabe6b9f9440532edf29a73c6e48e677206b))

## [0.6.1](https://github.com/JiRaska/open-bank-oss/compare/sanctions-service-v0.6.0...sanctions-service-v0.6.1) (2026-06-30)


### Security

* **sanctions:** Kafka mTLS migration — tls:9093 + KafkaUser + cert projection (ADR-0137 [#2665](https://github.com/JiRaska/open-bank-oss/issues/2665) Tier 2c) ([#2761](https://github.com/JiRaska/open-bank-oss/issues/2761)) ([9e7ee7b](https://github.com/JiRaska/open-bank-oss/commit/9e7ee7b2b79182019aa005bc2c7df3aa2a82fcd2))

## [0.6.0](https://github.com/JiRaska/open-bank-oss/compare/sanctions-service-v0.5.1...sanctions-service-v0.6.0) (2026-06-29)


### Features

* **sanctions:** inject Clock for DST determinism (ADR-0100 Layer 1) ([#2125](https://github.com/JiRaska/open-bank-oss/issues/2125)) ([9613742](https://github.com/JiRaska/open-bank-oss/commit/96137420563a0cfb732b1874eab07de65b7bc7cc))


### Bug Fixes

* **admin-ui:** build deps+build stages on native arch to avoid QEMU SIGILL on x86 ([#2344](https://github.com/JiRaska/open-bank-oss/issues/2344)) ([b6fb6d5](https://github.com/JiRaska/open-bank-oss/commit/b6fb6d5a86a040f0dcc5f489d0b4c8d778c6ec50))
* **admin-ui:** build deps+build stages on native arch to avoid QEMU SIGILL on x86 ([#2358](https://github.com/JiRaska/open-bank-oss/issues/2358)) ([fab840a](https://github.com/JiRaska/open-bank-oss/commit/fab840aafcbc7b63782c8709f9d1bb34e3f4b0cd))
* **customer-edge:** add per-party rate-limit config key (ADR-0132) ([#2501](https://github.com/JiRaska/open-bank-oss/issues/2501)) ([213f528](https://github.com/JiRaska/open-bank-oss/commit/213f52818238585840a7dd18ad98066aebd135bb))
* **fleet:** resolve ktlint violations and sepa-payment compile error after ADR-0100 Clock sweep ([#2272](https://github.com/JiRaska/open-bank-oss/issues/2272)) ([ce39af7](https://github.com/JiRaska/open-bank-oss/commit/ce39af7c5b02ff3fef226f34e78c7e726b149ebd))
* **notification:** ROLE_CUSTOMER on DELETE, lastUsedAt sweep, IDOR scope ([#2485](https://github.com/JiRaska/open-bank-oss/issues/2485) follow-up) ([#2490](https://github.com/JiRaska/open-bank-oss/issues/2490)) ([4277222](https://github.com/JiRaska/open-bank-oss/commit/4277222937a768f0c3890ed7f57757d726ffa8a5))
* **release:** restore transaction-service entry in release-please manifest ([#2351](https://github.com/JiRaska/open-bank-oss/issues/2351)) ([7694897](https://github.com/JiRaska/open-bank-oss/commit/7694897b8f282fdd529175d24e0cb56139655839)), closes [#2342](https://github.com/JiRaska/open-bank-oss/issues/2342)
* **sanctions:** enable outbox dispatch so screening events publish ([#2315](https://github.com/JiRaska/open-bank-oss/issues/2315)) ([2b81792](https://github.com/JiRaska/open-bank-oss/commit/2b8179232fccc2ef403ff5001f7d417f6931f8d1))

## [0.5.1](https://github.com/JiRaska/open-bank-oss/compare/sanctions-service-v0.5.0...sanctions-service-v0.5.1) (2026-06-28)


### Bug Fixes

* **sanctions:** enable outbox dispatch so screening events publish ([#2315](https://github.com/JiRaska/open-bank-oss/issues/2315)) ([fcfd3f9](https://github.com/JiRaska/open-bank-oss/commit/fcfd3f949a042db32b6fe7f40c074d295e64db03))

## [0.5.0](https://github.com/JiRaska/open-bank-oss/compare/sanctions-service-v0.4.0...sanctions-service-v0.5.0) (2026-06-27)


### Features

* **sanctions,aml,psd2,card-issuance:** inject Clock for DST determinism (ADR-0100 Layer 1, Refs [#1612](https://github.com/JiRaska/open-bank-oss/issues/1612)) ([#2118](https://github.com/JiRaska/open-bank-oss/issues/2118)) ([bbd0da0](https://github.com/JiRaska/open-bank-oss/commit/bbd0da0dfd269d3c5ac5af8d5bac9d754c48a2d0))
* **sanctions:** inject Clock for DST determinism (ADR-0100 Layer 1) ([#2125](https://github.com/JiRaska/open-bank-oss/issues/2125)) ([61da7c2](https://github.com/JiRaska/open-bank-oss/commit/61da7c24c384a4ec70674f95ba95f401a4817c18))


### Bug Fixes

* **fleet:** resolve ktlint violations and sepa-payment compile error after ADR-0100 Clock sweep ([#2272](https://github.com/JiRaska/open-bank-oss/issues/2272)) ([3cd3637](https://github.com/JiRaska/open-bank-oss/commit/3cd3637372c52025cfac6f29d23129bab4d3919b))
* **sanctions:** raise HIT_THRESHOLD 0.55→0.85, POTENTIAL_HIT 0.35→0.65 ([#2226](https://github.com/JiRaska/open-bank-oss/issues/2226)) ([990a311](https://github.com/JiRaska/open-bank-oss/commit/990a3112030f28d22f7b00d1a4447c289795f576))

## [0.4.0](https://github.com/JiRaska/open-bank-oss/compare/sanctions-service-v0.3.0...sanctions-service-v0.4.0) (2026-06-25)


### Features

* **c2-kover:** Kover coverage gate + anacredit oidc boot fix + AML FT interceptor fix (18 services) ([ad26ca7](https://github.com/JiRaska/open-bank-oss/commit/ad26ca7d58e62c8822e11f66f346926acc453058))
* **libs:** flip authz.enforce to true for non-money-path services (ADR-0034 D5) ([#1365](https://github.com/JiRaska/open-bank-oss/issues/1365)) ([6a4df3d](https://github.com/JiRaska/open-bank-oss/commit/6a4df3d763b026f66c683b161e1160d22a2a89e6))


### Bug Fixes

* **sanctions:** align openapi info.version major to API v1 (ADR-0048) ([#1399](https://github.com/JiRaska/open-bank-oss/issues/1399)) ([bfb0048](https://github.com/JiRaska/open-bank-oss/commit/bfb0048c6931fa7c85c671034432387b9a1d9e1b))

## [0.3.0](https://github.com/JiRaska/open-bank-oss/compare/sanctions-service-v0.2.0...sanctions-service-v0.3.0) (2026-06-12)


### Features

* **domestic-payment:** wire DomainMetrics counters (ADR-0077 Phase 2 sweep) ([#684](https://github.com/JiRaska/open-bank-oss/issues/684)) ([7bc6633](https://github.com/JiRaska/open-bank-oss/commit/7bc663347fd81e5fe0f49076e7eb64055b4baa5e))
* **sanctions:** outbox backlog gauge + countProcessable override (ADR-0077/0079) ([#820](https://github.com/JiRaska/open-bank-oss/issues/820)) ([88198cb](https://github.com/JiRaska/open-bank-oss/commit/88198cb0e56c0b60bd0c0e90ff5336bc59fcf54b))

## [0.2.0](https://github.com/JiRaska/open-bank-oss/compare/sanctions-service-v0.1.0...sanctions-service-v0.2.0) (2026-06-08)


### Features

* **admin-ui:** derive governance manifest from governance.yaml (ADR-0071 phase 2) ([#498](https://github.com/JiRaska/open-bank-oss/issues/498)) ([46c85e9](https://github.com/JiRaska/open-bank-oss/commit/46c85e98fe1e887eb82e2110efb5286fe0220d12))
* **admin-ui:** quality dashboard — Pact contract tests, pitest mutation, composite score (ADR-0063) ([#360](https://github.com/JiRaska/open-bank-oss/issues/360)) ([00b25bc](https://github.com/JiRaska/open-bank-oss/commit/00b25bcc934fea8728bb4b404166cd21c273495b))
* **build-logic:** convention plugin openbank.quarkus-service (ADR-0049 D1) ([#344](https://github.com/JiRaska/open-bank-oss/issues/344)) ([da71b7e](https://github.com/JiRaska/open-bank-oss/commit/da71b7e1705649c453b252c32fa06dc098210d63))
* **sanctions:** list-scope selector in manual screening ([a2560dd](https://github.com/JiRaska/open-bank-oss/commit/a2560dd2f23fecf6cbcc50c5b750b36a92e1ac2a))
* **sanctions:** real entry storage + pg_trgm screening + import service ([dbe8bc1](https://github.com/JiRaska/open-bank-oss/commit/dbe8bc1f7d2203ba699761f1803406088259bb71))


### Bug Fixes

* **gitops:** add Kafka value.deserializer env vars for payment services ([#366](https://github.com/JiRaska/open-bank-oss/issues/366)) ([b578775](https://github.com/JiRaska/open-bank-oss/commit/b57877557a04f6d4b7fe19bba90db3494eb6d6de))
* **gitops:** single-owner ArgoCD apps for product-catalog and audit-oidc ([#609](https://github.com/JiRaska/open-bank-oss/issues/609)) ([48959b1](https://github.com/JiRaska/open-bank-oss/commit/48959b1459fe696b05f0ec983a4daec3fce24207))
* **infra:** restore Keycloak login theme to dark blue/cyan ([#358](https://github.com/JiRaska/open-bank-oss/issues/358)) ([2e56cbc](https://github.com/JiRaska/open-bank-oss/commit/2e56cbc39dab44a2a7c6ed66edea533aebdca317))
* **sanctions:** add PEP mock data with diacritic normalization ([429e1ed](https://github.com/JiRaska/open-bank-oss/commit/429e1ed4f3754daa438fe9d7116880d8c58c2f75))
* **sanctions:** add PEP_GLOBAL to SanctionsListType enum ([5c7ecc5](https://github.com/JiRaska/open-bank-oss/commit/5c7ecc5a68b4bc51ac7b661cf6f718bed4f864d1))
* **sanctions:** SAX streaming OFAC + OpenSanctions CSV import for EU/UN/HM/PEP ([#479](https://github.com/JiRaska/open-bank-oss/issues/479)) ([1fb09de](https://github.com/JiRaska/open-bank-oss/commit/1fb09dea5df07437fb6c1febd8191d6f3ca4e5cb))
* **sanctions:** use word_similarity for pg_trgm search ([eeb13c0](https://github.com/JiRaska/open-bank-oss/commit/eeb13c035cdd2bc8d2418c3a5618407eab354066))


### Security

* **libs:** harden shared config + DB constraints + logging (beta pentest) ([#342](https://github.com/JiRaska/open-bank-oss/issues/342)) ([e368296](https://github.com/JiRaska/open-bank-oss/commit/e3682965a4f7df3b7328e8a741e4809604706390))
