# Changelog

## [0.14.0](https://github.com/JiRaska/open-bank-oss/compare/psd2-service-v0.13.0...psd2-service-v0.14.0) (2027-01-02)


### Features

* **psd2:** confirm the availability of funds for card issuers ([#21148](https://github.com/JiRaska/open-bank-oss/issues/21148)) ([9b47890](https://github.com/JiRaska/open-bank-oss/commit/9b47890790294c3c3179d8d79af591db272ee02c))
* **psd2:** initiate payments through the real payment services ([#21033](https://github.com/JiRaska/open-bank-oss/issues/21033)) ([9d18c4c](https://github.com/JiRaska/open-bank-oss/commit/9d18c4c5efc7a15bb6dd08174a13ef847d6055e3))

## [0.13.0](https://github.com/JiRaska/open-bank-oss/compare/psd2-service-v0.12.1...psd2-service-v0.13.0) (2026-12-28)


### Features

* **psd2:** run the consent lifecycle on consent-service and sca-service ([#20359](https://github.com/JiRaska/open-bank-oss/issues/20359)) ([b9f70b8](https://github.com/JiRaska/open-bank-oss/commit/b9f70b8539868c3b08078e9c0264de98f056ab36))
* **psd2:** serve XS2A over TLS with a trust store of TPP issuers ([#20339](https://github.com/JiRaska/open-bank-oss/issues/20339)) ([8d7ca7d](https://github.com/JiRaska/open-bank-oss/commit/8d7ca7d85e4e394abcc34e593ea2099b60b75078))

## [0.12.1](https://github.com/JiRaska/open-bank-oss/compare/psd2-service-v0.12.0...psd2-service-v0.12.1) (2026-12-27)


### Bug Fixes

* **psd2:** limit the date range and require a TPP trust store ([#20663](https://github.com/JiRaska/open-bank-oss/issues/20663)) ([f2cba9a](https://github.com/JiRaska/open-bank-oss/commit/f2cba9a9aa913f6cf196f278003a381688335d09))

## [0.12.0](https://github.com/JiRaska/open-bank-oss/compare/psd2-service-v0.11.13...psd2-service-v0.12.0) (2026-12-27)


### Features

* **psd2:** read accounts, balances and transactions from the real services ([#20332](https://github.com/JiRaska/open-bank-oss/issues/20332)) ([d1fe283](https://github.com/JiRaska/open-bank-oss/commit/d1fe2830347c6af1e1a8a658e2d1e4de3e73de31))

## [0.11.13](https://github.com/JiRaska/open-bank-oss/compare/psd2-service-v0.11.12...psd2-service-v0.11.13) (2026-12-08)


### Bug Fixes

* **fleet:** apply trace sampling ratios to PSD2, TPP and VoP ([#17944](https://github.com/JiRaska/open-bank-oss/issues/17944)) ([6b4aab2](https://github.com/JiRaska/open-bank-oss/commit/6b4aab2deac0530c4342f21896be1241106602f2))

## [0.11.12](https://github.com/JiRaska/open-bank-oss/compare/psd2-service-v0.11.11...psd2-service-v0.11.12) (2026-11-20)


### Bug Fixes

* **psd2:** refuse malformed VS/SS/KS before consent ([#16781](https://github.com/JiRaska/open-bank-oss/issues/16781)) ([d40b9ff](https://github.com/JiRaska/open-bank-oss/commit/d40b9ffc0e09d8b1dea55b2d4efa8442bca2c1e3))

## [0.11.11](https://github.com/JiRaska/open-bank-oss/compare/psd2-service-v0.11.10...psd2-service-v0.11.11) (2026-11-02)


### Bug Fixes

* **psd2:** distinguish TPP registry denial from an outage ([#14201](https://github.com/JiRaska/open-bank-oss/issues/14201)) ([618bc93](https://github.com/JiRaska/open-bank-oss/commit/618bc931b908b58f03a7e48500579f17670f9822))

## [0.11.10](https://github.com/JiRaska/open-bank-oss/compare/psd2-service-v0.11.9...psd2-service-v0.11.10) (2026-10-14)


### Bug Fixes

* audit follow-ups 4-12 — live rules.yaml reads, timeout/pool gates, ADR staleness gate, coverage floors ([#12773](https://github.com/JiRaska/open-bank-oss/issues/12773)) ([09377e6](https://github.com/JiRaska/open-bank-oss/commit/09377e6fe51a06df94b5ad8040c5cc1478c3d416))

## [0.11.9](https://github.com/JiRaska/open-bank-oss/compare/psd2-service-v0.11.8...psd2-service-v0.11.9) (2026-10-09)


### Bug Fixes

* **psd2:** reject non-CZK domestic-cz initiation and fix the v2 request schema ([#12307](https://github.com/JiRaska/open-bank-oss/issues/12307)) ([9162be0](https://github.com/JiRaska/open-bank-oss/commit/9162be0368bcf6b106a7a5c539e57b9846276035))

## [0.11.8](https://github.com/JiRaska/open-bank-oss/compare/psd2-service-v0.11.7...psd2-service-v0.11.8) (2026-09-29)


### Bug Fixes

* **admin-ui:** restore trustworthy Test Intelligence evidence ([#10276](https://github.com/JiRaska/open-bank-oss/issues/10276)) ([2c05c91](https://github.com/JiRaska/open-bank-oss/commit/2c05c9161431f3122001c701f24650333ceb4456))

## [0.11.7](https://github.com/JiRaska/open-bank-oss/compare/psd2-service-v0.11.6...psd2-service-v0.11.7) (2026-09-28)


### Security

* **psd2:** bind PIS and consent idempotency keys to a request fingerprint ([#10996](https://github.com/JiRaska/open-bank-oss/issues/10996)) ([9967779](https://github.com/JiRaska/open-bank-oss/commit/996777987be19da4b4380e87f57d81c0af522bbf))

## [0.11.6](https://github.com/JiRaska/open-bank-oss/compare/psd2-service-v0.11.5...psd2-service-v0.11.6) (2026-09-28)


### Bug Fixes

* **psd2:** offload eIDAS/QSEAL filter blocking work off the IO thread ([#11346](https://github.com/JiRaska/open-bank-oss/issues/11346)) ([dcbb251](https://github.com/JiRaska/open-bank-oss/commit/dcbb251f96b6007a592f5c1cd3c4fccfef3b12d6))

## [0.11.5](https://github.com/JiRaska/open-bank-oss/compare/psd2-service-v0.11.4...psd2-service-v0.11.5) (2026-09-28)


### Bug Fixes

* **psd2:** normalise the leading slash so the eIDAS, QSEAL and deprecation filters run ([#11008](https://github.com/JiRaska/open-bank-oss/issues/11008)) ([4190c2c](https://github.com/JiRaska/open-bank-oss/commit/4190c2c252f082e316fe62a300709dbb28b8209d))

## [0.11.4](https://github.com/JiRaska/open-bank-oss/compare/psd2-service-v0.11.3...psd2-service-v0.11.4) (2026-09-26)


### Security

* **fleet:** scope OIDC TLS verification=none to %dev in 23 money-path services ([#10869](https://github.com/JiRaska/open-bank-oss/issues/10869)) ([5bfbdb1](https://github.com/JiRaska/open-bank-oss/commit/5bfbdb1f53fdc9a72b2e2812548537d5840fbe68))

## [0.11.3](https://github.com/JiRaska/open-bank-oss/compare/psd2-service-v0.11.2...psd2-service-v0.11.3) (2026-09-13)


### Bug Fixes

* **psd2:** declare the default datasource so the api-fuzz harness can provision its DB ([#9260](https://github.com/JiRaska/open-bank-oss/issues/9260)) ([1dbfd8e](https://github.com/JiRaska/open-bank-oss/commit/1dbfd8e04c0508ef3a8c01d60d08df1ffc0a9484)), closes [#9257](https://github.com/JiRaska/open-bank-oss/issues/9257)

## [0.11.2](https://github.com/JiRaska/open-bank-oss/compare/psd2-service-v0.11.1...psd2-service-v0.11.2) (2026-09-08)


### Bug Fixes

* **psd2:** declare the enforced Idempotency-Key on all four v2 PIS endpoints ([#8772](https://github.com/JiRaska/open-bank-oss/issues/8772)) ([ed9addd](https://github.com/JiRaska/open-bank-oss/commit/ed9addd8a3d7aa7901d973dd76102dd4647d719e)), closes [#8351](https://github.com/JiRaska/open-bank-oss/issues/8351)

## [0.11.1](https://github.com/JiRaska/open-bank-oss/compare/psd2-service-v0.11.0...psd2-service-v0.11.1) (2026-09-03)


### Bug Fixes

* **psd2,sanctions:** a null JSON array element is a 400, not a 500 ([#7867](https://github.com/JiRaska/open-bank-oss/issues/7867)) ([#8003](https://github.com/JiRaska/open-bank-oss/issues/8003)) ([28eb8a3](https://github.com/JiRaska/open-bank-oss/commit/28eb8a3dee81237b6f07b5bf9e6e0f4dbe4e8f0f))

## [0.11.0](https://github.com/JiRaska/open-bank-oss/compare/psd2-service-v0.10.0...psd2-service-v0.11.0) (2026-08-24)


### Features

* **libs:** persist synthetic outbox taint ([#6731](https://github.com/JiRaska/open-bank-oss/issues/6731)) ([f8d165d](https://github.com/JiRaska/open-bank-oss/commit/f8d165dd695cc63ad0181ac97f4303b26c4ded18))

## [0.10.0](https://github.com/JiRaska/open-bank-oss/compare/psd2-service-v0.9.0...psd2-service-v0.10.0) (2026-08-24)


### Features

* **testing:** enforce synthetic taint REST boundaries ([#6724](https://github.com/JiRaska/open-bank-oss/issues/6724)) ([569c856](https://github.com/JiRaska/open-bank-oss/commit/569c85624aa3d6f1933865ae7ebcb69589d7d60d))

## [0.9.0](https://github.com/JiRaska/open-bank-oss/compare/psd2-service-v0.8.14...psd2-service-v0.9.0) (2026-08-18)


### Features

* **ci:** isolate provider-pact verification from main-push build (ADR-0250 Phase 2) ([#5462](https://github.com/JiRaska/open-bank-oss/issues/5462)) ([deca231](https://github.com/JiRaska/open-bank-oss/commit/deca23153b0785265e421fa3c86bde64bf80f222))


### Bug Fixes

* **libs-runtime:** switch AbstractOutboxDispatcher.metrics to constructor injection ([#5199](https://github.com/JiRaska/open-bank-oss/issues/5199)) ([1d07563](https://github.com/JiRaska/open-bank-oss/commit/1d075635ef70004e8b9b50475cd97aa31c9beafd)), closes [#5128](https://github.com/JiRaska/open-bank-oss/issues/5128)

## [0.8.14](https://github.com/JiRaska/open-bank-oss/compare/psd2-service-v0.8.13...psd2-service-v0.8.14) (2026-08-17)


### Bug Fixes

* **libs-domain:** read markFailed's persisted status instead of predicting it ([#5203](https://github.com/JiRaska/open-bank-oss/issues/5203)) ([14fae69](https://github.com/JiRaska/open-bank-oss/commit/14fae6995e78bfa47f18aba75a6da056b2f62a7a)), closes [#5128](https://github.com/JiRaska/open-bank-oss/issues/5128)

## [0.8.13](https://github.com/JiRaska/open-bank-oss/compare/psd2-service-v0.8.12...psd2-service-v0.8.13) (2026-08-07)


### Bug Fixes

* **psd2:** answer 400, not 500, for a missing required query/header parameter ([#3658](https://github.com/JiRaska/open-bank-oss/issues/3658)) ([0abed33](https://github.com/JiRaska/open-bank-oss/commit/0abed33edb9d9748058573d3352c0a2daf825d74))

## [0.8.12](https://github.com/JiRaska/open-bank-oss/compare/psd2-service-v0.8.11...psd2-service-v0.8.12) (2026-08-02)


### Bug Fixes

* **infra:** make the per-service Dockerfiles honest, and keep them that way ([#3392](https://github.com/JiRaska/open-bank-oss/issues/3392)) ([21f2ff4](https://github.com/JiRaska/open-bank-oss/commit/21f2ff497fffb782162a5f8333ac6fff97d6c171)), closes [#3016](https://github.com/JiRaska/open-bank-oss/issues/3016)

## [0.8.11](https://github.com/JiRaska/open-bank-oss/compare/psd2-service-v0.8.10...psd2-service-v0.8.11) (2026-07-31)


### Bug Fixes

* **governance:** correct 21 specs' dev port and gate it against quarkus.http.port ([#2697](https://github.com/JiRaska/open-bank-oss/issues/2697)) ([1d2f830](https://github.com/JiRaska/open-bank-oss/commit/1d2f8301d8b55664eed36860a0ec78717375a66b))

## [0.8.10](https://github.com/JiRaska/open-bank-oss/compare/psd2-service-v0.8.9...psd2-service-v0.8.10) (2026-07-26)


### Bug Fixes

* **authz:** grant ROLE_API to the M2M account, sweep the dead ROLE_SERVICE name, enforce parity ([#2442](https://github.com/JiRaska/open-bank-oss/issues/2442)) ([#2475](https://github.com/JiRaska/open-bank-oss/issues/2475)) ([9f138c1](https://github.com/JiRaska/open-bank-oss/commit/9f138c133051a44c13790578a2864a703bda3425))

## [0.8.9](https://github.com/JiRaska/open-bank-oss/compare/psd2-service-v0.8.8...psd2-service-v0.8.9) (2026-07-23)


### Bug Fixes

* **psd2:** back the consent gate with a real consent-service client ([#1500](https://github.com/JiRaska/open-bank-oss/issues/1500)) ([#1897](https://github.com/JiRaska/open-bank-oss/issues/1897)) ([34fbfc5](https://github.com/JiRaska/open-bank-oss/commit/34fbfc5db89e1eccd0b01d63be6936ba902e089f))

## [0.8.8](https://github.com/JiRaska/open-bank-oss/compare/psd2-service-v0.8.7...psd2-service-v0.8.8) (2026-07-17)


### Bug Fixes

* **psd2:** atomic FOR UPDATE SKIP LOCKED outbox claim ([#1201](https://github.com/JiRaska/open-bank-oss/issues/1201)) ([#1461](https://github.com/JiRaska/open-bank-oss/issues/1461)) ([3dd2f0b](https://github.com/JiRaska/open-bank-oss/commit/3dd2f0b391c68301255e5076438ed55887029a9c))

## [0.8.7](https://github.com/JiRaska/open-bank-oss/compare/psd2-service-v0.8.6...psd2-service-v0.8.7) (2026-07-11)


### Bug Fixes

* **ledger,psd2:** dedicated exception types, no more mapper collision ([#526](https://github.com/JiRaska/open-bank-oss/issues/526)) ([#752](https://github.com/JiRaska/open-bank-oss/issues/752)) ([e15464c](https://github.com/JiRaska/open-bank-oss/commit/e15464c58a43c514f3a33c67751c3a75de667e1a))

## [0.8.6](https://github.com/JiRaska/open-bank-oss/compare/psd2-service-v0.8.5...psd2-service-v0.8.6) (2026-07-07)


### Bug Fixes

* **account:** ktlintFormat AccountServiceLifecycleTest — Fleet lint red on main ([#480](https://github.com/JiRaska/open-bank-oss/issues/480)) ([37d303e](https://github.com/JiRaska/open-bank-oss/commit/37d303ef3e804f4cc30b79d8f0632ccfc2d942e7)), closes [#479](https://github.com/JiRaska/open-bank-oss/issues/479)

## [0.8.5](https://github.com/JiRaska/open-bank-oss/compare/psd2-service-v0.8.4...psd2-service-v0.8.5) (2026-07-06)


### Bug Fixes

* set real koverVerify floors for sanctions/finrep/psd2-service ([#288](https://github.com/JiRaska/open-bank-oss/issues/288)) ([b49c139](https://github.com/JiRaska/open-bank-oss/commit/b49c13968c67b34352512b6d10690bab772b2d67))

## [0.8.4](https://github.com/JiRaska/open-bank-oss/compare/psd2-service-v0.8.3...psd2-service-v0.8.4) (2026-07-03)


### Security

* **docker-svc:** pin all Dockerfile base images to digest (Scorecard Pinned-Dependencies) ([#103](https://github.com/JiRaska/open-bank-oss/issues/103)) ([27c2dab](https://github.com/JiRaska/open-bank-oss/commit/27c2dabe6b9f9440532edf29a73c6e48e677206b))
* **psd2:** sanitize request-derived values before logging (CodeQL java/log-injection) ([#108](https://github.com/JiRaska/open-bank-oss/issues/108)) ([71e6211](https://github.com/JiRaska/open-bank-oss/commit/71e6211d37f5823285aba0c1235fd703a9f9fdb4))

## [0.8.3](https://github.com/JiRaska/open-bank-oss/compare/psd2-service-v0.8.2...psd2-service-v0.8.3) (2026-06-30)


### Security

* **psd2:** Kafka mTLS migration — tls:9093 + KafkaUser + cert projection (ADR-0137 [#2665](https://github.com/JiRaska/open-bank-oss/issues/2665) Tier 2c) ([#2760](https://github.com/JiRaska/open-bank-oss/issues/2760)) ([5dda851](https://github.com/JiRaska/open-bank-oss/commit/5dda851fa5443998f9f17581c1ec193479d673fa))

## [0.8.2](https://github.com/JiRaska/open-bank-oss/compare/psd2-service-v0.8.1...psd2-service-v0.8.2) (2026-06-29)


### Bug Fixes

* **admin-ui:** build deps+build stages on native arch to avoid QEMU SIGILL on x86 ([#2344](https://github.com/JiRaska/open-bank-oss/issues/2344)) ([b6fb6d5](https://github.com/JiRaska/open-bank-oss/commit/b6fb6d5a86a040f0dcc5f489d0b4c8d778c6ec50))
* **admin-ui:** build deps+build stages on native arch to avoid QEMU SIGILL on x86 ([#2358](https://github.com/JiRaska/open-bank-oss/issues/2358)) ([fab840a](https://github.com/JiRaska/open-bank-oss/commit/fab840aafcbc7b63782c8709f9d1bb34e3f4b0cd))
* **customer-edge:** add per-party rate-limit config key (ADR-0132) ([#2501](https://github.com/JiRaska/open-bank-oss/issues/2501)) ([213f528](https://github.com/JiRaska/open-bank-oss/commit/213f52818238585840a7dd18ad98066aebd135bb))
* **domestic-payment:** use ISO_LOCAL_DATE for valueDate in settlement ([#2237](https://github.com/JiRaska/open-bank-oss/issues/2237)) ([7295494](https://github.com/JiRaska/open-bank-oss/commit/72954940743f27bf7e49fede185ff20bc3e40060))
* **fleet:** resolve ktlint violations and sepa-payment compile error after ADR-0100 Clock sweep ([#2272](https://github.com/JiRaska/open-bank-oss/issues/2272)) ([ce39af7](https://github.com/JiRaska/open-bank-oss/commit/ce39af7c5b02ff3fef226f34e78c7e726b149ebd))
* **notification:** ROLE_CUSTOMER on DELETE, lastUsedAt sweep, IDOR scope ([#2485](https://github.com/JiRaska/open-bank-oss/issues/2485) follow-up) ([#2490](https://github.com/JiRaska/open-bank-oss/issues/2490)) ([4277222](https://github.com/JiRaska/open-bank-oss/commit/4277222937a768f0c3890ed7f57757d726ffa8a5))
* **psd2:** suppress LongMethod and LongParameterList detekt violations ([#2274](https://github.com/JiRaska/open-bank-oss/issues/2274)) ([4828b2d](https://github.com/JiRaska/open-bank-oss/commit/4828b2d7e603a15f38e1767e29fbf91ae3776a67)), closes [#2084](https://github.com/JiRaska/open-bank-oss/issues/2084)
* **release:** restore transaction-service entry in release-please manifest ([#2351](https://github.com/JiRaska/open-bank-oss/issues/2351)) ([7694897](https://github.com/JiRaska/open-bank-oss/commit/7694897b8f282fdd529175d24e0cb56139655839)), closes [#2342](https://github.com/JiRaska/open-bank-oss/issues/2342)

## [0.8.1](https://github.com/JiRaska/open-bank-oss/compare/psd2-service-v0.8.0...psd2-service-v0.8.1) (2026-06-27)


### Bug Fixes

* **domestic-payment:** use ISO_LOCAL_DATE for valueDate in settlement ([#2237](https://github.com/JiRaska/open-bank-oss/issues/2237)) ([98f4e50](https://github.com/JiRaska/open-bank-oss/commit/98f4e502b116027bb12525b9c853044c39d30c53))
* **fleet:** resolve ktlint violations and sepa-payment compile error after ADR-0100 Clock sweep ([#2272](https://github.com/JiRaska/open-bank-oss/issues/2272)) ([3cd3637](https://github.com/JiRaska/open-bank-oss/commit/3cd3637372c52025cfac6f29d23129bab4d3919b))
* **psd2:** suppress LongMethod and LongParameterList detekt violations ([#2274](https://github.com/JiRaska/open-bank-oss/issues/2274)) ([96ffa0e](https://github.com/JiRaska/open-bank-oss/commit/96ffa0e4d6dce4eed55e412f360f0280eff8ab63)), closes [#2084](https://github.com/JiRaska/open-bank-oss/issues/2084)

## [0.8.0](https://github.com/JiRaska/open-bank-oss/compare/psd2-service-v0.7.0...psd2-service-v0.8.0) (2026-06-25)


### Features

* **product-catalog,libs:** inject Clock for DST determinism (ADR-0100 Layer 1, Refs [#1612](https://github.com/JiRaska/open-bank-oss/issues/1612)) ([#2165](https://github.com/JiRaska/open-bank-oss/issues/2165)) ([4956fc3](https://github.com/JiRaska/open-bank-oss/commit/4956fc3eca24ea884281d09cd5c667c9f2f0dfb3))

## [0.7.0](https://github.com/JiRaska/open-bank-oss/compare/psd2-service-v0.6.0...psd2-service-v0.7.0) (2026-06-25)


### Features

* **psd2:** inject Clock for DST determinism (ADR-0100 Layer 1) ([#2089](https://github.com/JiRaska/open-bank-oss/issues/2089)) ([5740caf](https://github.com/JiRaska/open-bank-oss/commit/5740caf8d1e59c4d40b72c5ec5fcd82d67395f44)), closes [#1612](https://github.com/JiRaska/open-bank-oss/issues/1612)

## [0.6.0](https://github.com/JiRaska/open-bank-oss/compare/psd2-service-v0.5.0...psd2-service-v0.6.0) (2026-06-25)


### Features

* **c2-kover:** Kover coverage gate + anacredit oidc boot fix + AML FT interceptor fix (18 services) ([ad26ca7](https://github.com/JiRaska/open-bank-oss/commit/ad26ca7d58e62c8822e11f66f346926acc453058))


### Bug Fixes

* **customer-edge:** fix SCA challenge 400 — switch body from String to JsonNode ([213e577](https://github.com/JiRaska/open-bank-oss/commit/213e577b9fb53a83f2fe8a28d294c5380381c0bf))

## [0.5.0](https://github.com/JiRaska/open-bank-oss/compare/psd2-service-v0.4.0...psd2-service-v0.5.0) (2026-06-15)


### Features

* **psd2:** Berlin Group XS2A consent + AIS endpoints (ADR-0090 P1) ([#1117](https://github.com/JiRaska/open-bank-oss/issues/1117)) ([970c0c7](https://github.com/JiRaska/open-bank-oss/commit/970c0c71a3803e0fb819c142c3e9c60fd8f48df2))
* **psd2:** Berlin Group XS2A payment initiation (ADR-0090 P2) ([#1120](https://github.com/JiRaska/open-bank-oss/issues/1120)) ([20e1b3b](https://github.com/JiRaska/open-bank-oss/commit/20e1b3b4ebecfc25aaa710654ecf75f92f0e690d)), closes [#1118](https://github.com/JiRaska/open-bank-oss/issues/1118)
* **psd2:** ČOBS Czech payment products on Berlin /v1 (ADR-0090 P3) ([#1121](https://github.com/JiRaska/open-bank-oss/issues/1121)) ([43ad9b8](https://github.com/JiRaska/open-bank-oss/commit/43ad9b8047df2249750ddd6f1da14fcd4488c30a)), closes [#1118](https://github.com/JiRaska/open-bank-oss/issues/1118)
* **psd2:** eIDAS QSEAL message signing + deprecate bespoke API (ADR-0090 P4) ([#1123](https://github.com/JiRaska/open-bank-oss/issues/1123)) ([7c901dc](https://github.com/JiRaska/open-bank-oss/commit/7c901dc3bb22b5663548dc87c69bb93a53363999)), closes [#1118](https://github.com/JiRaska/open-bank-oss/issues/1118)

## [0.4.0](https://github.com/JiRaska/open-bank-oss/compare/psd2-service-v0.3.0...psd2-service-v0.4.0) (2026-06-12)


### Features

* **domestic-payment:** wire DomainMetrics counters (ADR-0077 Phase 2 sweep) ([#684](https://github.com/JiRaska/open-bank-oss/issues/684)) ([7bc6633](https://github.com/JiRaska/open-bank-oss/commit/7bc663347fd81e5fe0f49076e7eb64055b4baa5e))
* **psd2:** outbox backlog gauge + countProcessable (ADR-0077/0079) ([#807](https://github.com/JiRaska/open-bank-oss/issues/807)) ([428c661](https://github.com/JiRaska/open-bank-oss/commit/428c6617efb65b3b9d584420c666a4a3b4407001))

## [0.3.0](https://github.com/JiRaska/open-bank-oss/compare/psd2-service-v0.2.0...psd2-service-v0.3.0) (2026-06-09)


### Features

* **admin-ui:** derive governance manifest from governance.yaml (ADR-0071 phase 2) ([#498](https://github.com/JiRaska/open-bank-oss/issues/498)) ([46c85e9](https://github.com/JiRaska/open-bank-oss/commit/46c85e98fe1e887eb82e2110efb5286fe0220d12))


### Bug Fixes

* **gitops:** single-owner ArgoCD apps for product-catalog and audit-oidc ([#609](https://github.com/JiRaska/open-bank-oss/issues/609)) ([48959b1](https://github.com/JiRaska/open-bank-oss/commit/48959b1459fe696b05f0ec983a4daec3fce24207))

## [0.2.0](https://github.com/JiRaska/open-bank-oss/compare/psd2-service-v0.1.0...psd2-service-v0.2.0) (2026-06-06)


### Features

* **build-logic:** convention plugin openbank.quarkus-service (ADR-0049 D1) ([#344](https://github.com/JiRaska/open-bank-oss/issues/344)) ([da71b7e](https://github.com/JiRaska/open-bank-oss/commit/da71b7e1705649c453b252c32fa06dc098210d63))


### Bug Fixes

* **gitops:** add Kafka value.deserializer env vars for payment services ([#366](https://github.com/JiRaska/open-bank-oss/issues/366)) ([b578775](https://github.com/JiRaska/open-bank-oss/commit/b57877557a04f6d4b7fe19bba90db3494eb6d6de))
* **infra:** restore Keycloak login theme to dark blue/cyan ([#358](https://github.com/JiRaska/open-bank-oss/issues/358)) ([2e56cbc](https://github.com/JiRaska/open-bank-oss/commit/2e56cbc39dab44a2a7c6ed66edea533aebdca317))


### Security

* **libs:** harden shared config + DB constraints + logging (beta pentest) ([#342](https://github.com/JiRaska/open-bank-oss/issues/342)) ([e368296](https://github.com/JiRaska/open-bank-oss/commit/e3682965a4f7df3b7328e8a741e4809604706390))
