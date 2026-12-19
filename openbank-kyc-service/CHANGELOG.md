# Changelog

## [0.20.0](https://github.com/JiRaska/open-bank-oss/compare/kyc-service-v0.19.2...kyc-service-v0.20.0) (2026-12-19)


### Features

* **kyc:** record terminal decision path in lifecycle events ([#19169](https://github.com/JiRaska/open-bank-oss/issues/19169)) ([122c776](https://github.com/JiRaska/open-bank-oss/commit/122c7763959698b1a9610ccbd48707b04c3df9e9))

## [0.19.2](https://github.com/JiRaska/open-bank-oss/compare/kyc-service-v0.19.1...kyc-service-v0.19.2) (2026-12-09)


### Security

* **kyc:** authenticate sanctions and party calls as kyc-service's own client ([#18404](https://github.com/JiRaska/open-bank-oss/issues/18404)) ([9eb5538](https://github.com/JiRaska/open-bank-oss/commit/9eb5538f7b1a7f6945145a343b4e80d5b57a99af))

## [0.19.1](https://github.com/JiRaska/open-bank-oss/compare/kyc-service-v0.19.0...kyc-service-v0.19.1) (2026-11-13)


### Bug Fixes

* **kyc:** one master switch for the re-screening loop; record list changes while off ([#16032](https://github.com/JiRaska/open-bank-oss/issues/16032)) ([5f71ca9](https://github.com/JiRaska/open-bank-oss/commit/5f71ca9b0bd5720f9408f4d9ef4a2a5c1babf2ee))

## [0.19.0](https://github.com/JiRaska/open-bank-oss/compare/kyc-service-v0.18.1...kyc-service-v0.19.0) (2026-11-13)


### Features

* **kyc:** measure and alert on the re-screening backlog ([#16021](https://github.com/JiRaska/open-bank-oss/issues/16021)) ([5320f60](https://github.com/JiRaska/open-bank-oss/commit/5320f6003697bc105b55c753b5d0e26f576fe564))

## [0.18.1](https://github.com/JiRaska/open-bank-oss/compare/kyc-service-v0.18.0...kyc-service-v0.18.1) (2026-11-12)


### Bug Fixes

* **kyc:** dispatch sanctions list-change events on the ce-type header ([#15901](https://github.com/JiRaska/open-bank-oss/issues/15901)) ([71b5570](https://github.com/JiRaska/open-bank-oss/commit/71b5570becfddffae4f53f0cebeeaf46a7bd7c25)), closes [#15900](https://github.com/JiRaska/open-bank-oss/issues/15900)

## [0.18.0](https://github.com/JiRaska/open-bank-oss/compare/kyc-service-v0.17.1...kyc-service-v0.18.0) (2026-11-12)


### Features

* **kyc:** screen new customers automatically and gate sandbox auto-approval on it ([#15736](https://github.com/JiRaska/open-bank-oss/issues/15736)) ([08d28df](https://github.com/JiRaska/open-bank-oss/commit/08d28df4ea0530c9c7ad6c8e66fd3a7f96551b7f))

## [0.17.1](https://github.com/JiRaska/open-bank-oss/compare/kyc-service-v0.17.0...kyc-service-v0.17.1) (2026-10-26)


### Bug Fixes

* **kyc:** classify mapped coordinator responses inside retry boundary ([#13738](https://github.com/JiRaska/open-bank-oss/issues/13738)) ([dedeffc](https://github.com/JiRaska/open-bank-oss/commit/dedeffc307d3e972e58bb3d6d131be7d31f940a8))

## [0.17.0](https://github.com/JiRaska/open-bank-oss/compare/kyc-service-v0.16.4...kyc-service-v0.17.0) (2026-10-14)


### Features

* **kyc:** ADR-0256 sanctions-list-changed trigger loop to case coordinator ([#12767](https://github.com/JiRaska/open-bank-oss/issues/12767)) ([7df92cf](https://github.com/JiRaska/open-bank-oss/commit/7df92cf1b690f990d213912252de8413bdaf8f83))

## [0.16.4](https://github.com/JiRaska/open-bank-oss/compare/kyc-service-v0.16.3...kyc-service-v0.16.4) (2026-10-14)


### Bug Fixes

* audit follow-ups 4-12 — live rules.yaml reads, timeout/pool gates, ADR staleness gate, coverage floors ([#12773](https://github.com/JiRaska/open-bank-oss/issues/12773)) ([09377e6](https://github.com/JiRaska/open-bank-oss/commit/09377e6fe51a06df94b5ad8040c5cc1478c3d416))

## [0.16.3](https://github.com/JiRaska/open-bank-oss/compare/kyc-service-v0.16.2...kyc-service-v0.16.3) (2026-10-03)


### Performance

* **party,dispute,document,kyc,pid,tpp-registry:** kernel outbox v2 repository (ADR-0327 phase 2) ([#11753](https://github.com/JiRaska/open-bank-oss/issues/11753)) ([51294c7](https://github.com/JiRaska/open-bank-oss/commit/51294c727517168bd6d78a0462c05e887fc0236e))

## [0.16.2](https://github.com/JiRaska/open-bank-oss/compare/kyc-service-v0.16.1...kyc-service-v0.16.2) (2026-10-02)


### Bug Fixes

* **kyc:** record missing adverse-media coverage and bind checks to their case ([#11760](https://github.com/JiRaska/open-bank-oss/issues/11760)) ([66b0cff](https://github.com/JiRaska/open-bank-oss/commit/66b0cffe70636e119c20731554f763cf04fa59da)), closes [#10041](https://github.com/JiRaska/open-bank-oss/issues/10041) [#4459](https://github.com/JiRaska/open-bank-oss/issues/4459)

## [0.16.1](https://github.com/JiRaska/open-bank-oss/compare/kyc-service-v0.16.0...kyc-service-v0.16.1) (2026-09-29)


### Security

* **fleet:** scope OIDC TLS verification=none to %dev and gate it ([#10870](https://github.com/JiRaska/open-bank-oss/issues/10870)) ([cf7aa55](https://github.com/JiRaska/open-bank-oss/commit/cf7aa5528809917ccb7e4a94d80f25b2d136c7b4))

## [0.16.0](https://github.com/JiRaska/open-bank-oss/compare/kyc-service-v0.15.2...kyc-service-v0.16.0) (2026-09-17)


### Features

* **kyc:** route a risky AML self-declaration to enhanced due diligence ([#10208](https://github.com/JiRaska/open-bank-oss/issues/10208)) ([aa7ccde](https://github.com/JiRaska/open-bank-oss/commit/aa7ccde76a41ccbd53037ede7f1f845249c9fa4d)), closes [#10200](https://github.com/JiRaska/open-bank-oss/issues/10200)

## [0.15.2](https://github.com/JiRaska/open-bank-oss/compare/kyc-service-v0.15.1...kyc-service-v0.15.2) (2026-09-13)


### Bug Fixes

* **kyc:** exclude parties that predate the auto-open consumer from the orphan gauge ([#9853](https://github.com/JiRaska/open-bank-oss/issues/9853)) ([e587fdb](https://github.com/JiRaska/open-bank-oss/commit/e587fdb6cda554712a90137b43145aa5df5b95dc)), closes [#9726](https://github.com/JiRaska/open-bank-oss/issues/9726)

## [0.15.1](https://github.com/JiRaska/open-bank-oss/compare/kyc-service-v0.15.0...kyc-service-v0.15.1) (2026-09-13)


### Bug Fixes

* **kyc:** guard kyc_outbox created_at plausibility at INSERT ([#9312](https://github.com/JiRaska/open-bank-oss/issues/9312)) ([280dae2](https://github.com/JiRaska/open-bank-oss/commit/280dae2b4fdead9a8d6e74437c299f03a52b1a66))
* **kyc:** unparseable status filter is a 400, never the unfiltered list ([#9411](https://github.com/JiRaska/open-bank-oss/issues/9411)) ([a78d9c4](https://github.com/JiRaska/open-bank-oss/commit/a78d9c42dd9ad1dd27c8e24c7b9ad6b0ad4f8b2d))
* **pid:** publish the request schemas the resources actually parse (14 services, 100 findings → 0) ([#8838](https://github.com/JiRaska/open-bank-oss/issues/8838)) ([9720f8f](https://github.com/JiRaska/open-bank-oss/commit/9720f8fb1763ce9706a0a72b1968e70d0ed9d00c))

## [0.15.0](https://github.com/JiRaska/open-bank-oss/compare/kyc-service-v0.14.1...kyc-service-v0.15.0) (2026-09-08)


### Features

* **kyb:** legal-entity onboarding, representation mandates and profile switching (ADR-0284) ([#8863](https://github.com/JiRaska/open-bank-oss/issues/8863)) ([3766d3d](https://github.com/JiRaska/open-bank-oss/commit/3766d3de2281dbeb17e0b7a6a4e6c754988d1145))
* **kyc:** adverse-media port with an explicit not-configured state ([#5893](https://github.com/JiRaska/open-bank-oss/issues/5893)) ([636331e](https://github.com/JiRaska/open-bank-oss/commit/636331e76fd1b2f9321331f20d7944555bac9787))
* **kyc:** expire abandoned OPEN cases so the party can be KYC'd again ([#8562](https://github.com/JiRaska/open-bank-oss/issues/8562)) ([ccafc32](https://github.com/JiRaska/open-bank-oss/commit/ccafc32d390dd7d6e1772170deefa35da475a710))


### Bug Fixes

* **domestic-payment:** disambiguate SOURCE_SERVICE const collisions + gate budget repair ([#8823](https://github.com/JiRaska/open-bank-oss/issues/8823)) ([2e92438](https://github.com/JiRaska/open-bank-oss/commit/2e9243887b7311b46cd4365c5112b8be1cd21c8c))
* **kyc:** replay the published case-page contract and consume it in the Admin UI ([#8482](https://github.com/JiRaska/open-bank-oss/issues/8482)) ([68c2c69](https://github.com/JiRaska/open-bank-oss/commit/68c2c69428c6b7d4f7cceddc983039dffc55b3ba))

## [0.14.1](https://github.com/JiRaska/open-bank-oss/compare/kyc-service-v0.14.0...kyc-service-v0.14.1) (2026-09-03)


### Bug Fixes

* **kyc:** publish actual case page response ([#8164](https://github.com/JiRaska/open-bank-oss/issues/8164)) ([e5c7f54](https://github.com/JiRaska/open-bank-oss/commit/e5c7f547245c08c17808ebe1820dfd724acb38a4))

## [0.14.0](https://github.com/JiRaska/open-bank-oss/compare/kyc-service-v0.13.0...kyc-service-v0.14.0) (2026-08-24)


### Features

* **libs:** persist synthetic outbox taint ([#6731](https://github.com/JiRaska/open-bank-oss/issues/6731)) ([f8d165d](https://github.com/JiRaska/open-bank-oss/commit/f8d165dd695cc63ad0181ac97f4303b26c4ded18))

## [0.13.0](https://github.com/JiRaska/open-bank-oss/compare/kyc-service-v0.12.0...kyc-service-v0.13.0) (2026-08-24)


### Features

* **testing:** enforce synthetic taint REST boundaries ([#6724](https://github.com/JiRaska/open-bank-oss/issues/6724)) ([569c856](https://github.com/JiRaska/open-bank-oss/commit/569c85624aa3d6f1933865ae7ebcb69589d7d60d))

## [0.12.0](https://github.com/JiRaska/open-bank-oss/compare/kyc-service-v0.11.2...kyc-service-v0.12.0) (2026-08-22)


### Features

* **kyc:** detect parties with no KYC case via reconciler ([#5698](https://github.com/JiRaska/open-bank-oss/issues/5698)) ([#5748](https://github.com/JiRaska/open-bank-oss/issues/5748)) ([dcef87f](https://github.com/JiRaska/open-bank-oss/commit/dcef87f9ee7a5cb101adde1e262f5cd8dd62a4c0))


### Bug Fixes

* **fleet:** stop event handlers acking work they did not do, and gate it ([#5719](https://github.com/JiRaska/open-bank-oss/issues/5719)) ([7b1c78d](https://github.com/JiRaska/open-bank-oss/commit/7b1c78d5b6a7223a05ad9b52860f5e0aac7db9d3))

## [0.11.2](https://github.com/JiRaska/open-bank-oss/compare/kyc-service-v0.11.1...kyc-service-v0.11.2) (2026-08-22)


### Bug Fixes

* **fleet:** wire the dead-letter queue the rethrow depends on ([#5745](https://github.com/JiRaska/open-bank-oss/issues/5745)) ([#5751](https://github.com/JiRaska/open-bank-oss/issues/5751)) ([21049ae](https://github.com/JiRaska/open-bank-oss/commit/21049aef887668f2828bd1e719bd05ea32aa48b4))

## [0.11.1](https://github.com/JiRaska/open-bank-oss/compare/kyc-service-v0.11.0...kyc-service-v0.11.1) (2026-08-21)


### Bug Fixes

* **transaction:** publish the full TransactionType and TransactionStatus vocabularies ([#5982](https://github.com/JiRaska/open-bank-oss/issues/5982)) ([11baea4](https://github.com/JiRaska/open-bank-oss/commit/11baea4482c50d838f8c913d4ae466ccc198a53c))

## [0.11.0](https://github.com/JiRaska/open-bank-oss/compare/kyc-service-v0.10.12...kyc-service-v0.11.0) (2026-08-18)


### Features

* **ci:** isolate provider-pact verification from main-push build (ADR-0250 Phase 2) ([#5462](https://github.com/JiRaska/open-bank-oss/issues/5462)) ([deca231](https://github.com/JiRaska/open-bank-oss/commit/deca23153b0785265e421fa3c86bde64bf80f222))


### Bug Fixes

* **libs-runtime:** switch AbstractOutboxDispatcher.metrics to constructor injection ([#5199](https://github.com/JiRaska/open-bank-oss/issues/5199)) ([1d07563](https://github.com/JiRaska/open-bank-oss/commit/1d075635ef70004e8b9b50475cd97aa31c9beafd)), closes [#5128](https://github.com/JiRaska/open-bank-oss/issues/5128)

## [0.10.12](https://github.com/JiRaska/open-bank-oss/compare/kyc-service-v0.10.11...kyc-service-v0.10.12) (2026-08-18)


### Bug Fixes

* **kyc:** add sourceService to KycEvents for audit attribution ([#5336](https://github.com/JiRaska/open-bank-oss/issues/5336)) ([3aa5e63](https://github.com/JiRaska/open-bank-oss/commit/3aa5e63af6335f04c2f773a9eae1a3429054910d)), closes [#5256](https://github.com/JiRaska/open-bank-oss/issues/5256)

## [0.10.11](https://github.com/JiRaska/open-bank-oss/compare/kyc-service-v0.10.10...kyc-service-v0.10.11) (2026-08-17)


### Bug Fixes

* **libs-domain:** read markFailed's persisted status instead of predicting it ([#5203](https://github.com/JiRaska/open-bank-oss/issues/5203)) ([14fae69](https://github.com/JiRaska/open-bank-oss/commit/14fae6995e78bfa47f18aba75a6da056b2f62a7a)), closes [#5128](https://github.com/JiRaska/open-bank-oss/issues/5128)

## [0.10.10](https://github.com/JiRaska/open-bank-oss/compare/kyc-service-v0.10.9...kyc-service-v0.10.10) (2026-08-13)


### Bug Fixes

* **kyc:** record retention workflow liveness ([#4627](https://github.com/JiRaska/open-bank-oss/issues/4627)) ([61dfabb](https://github.com/JiRaska/open-bank-oss/commit/61dfabb16f42d7c27245dd786de6dcb60899c489))

## [0.10.9](https://github.com/JiRaska/open-bank-oss/compare/kyc-service-v0.10.8...kyc-service-v0.10.9) (2026-08-10)


### Bug Fixes

* **audit:** give the unattributed producers a real actor, and a way to say nobody did it ([#4424](https://github.com/JiRaska/open-bank-oss/issues/4424)) ([0cadda3](https://github.com/JiRaska/open-bank-oss/commit/0cadda3725280119a86dba722efa692e1f783fc9))

## [0.10.8](https://github.com/JiRaska/open-bank-oss/compare/kyc-service-v0.10.7...kyc-service-v0.10.8) (2026-08-09)


### Bug Fixes

* **kyc:** write KYC case events to the outbox, retire the direct emitter ([#4378](https://github.com/JiRaska/open-bank-oss/issues/4378)) ([78be93d](https://github.com/JiRaska/open-bank-oss/commit/78be93d1d60ee909606acb531a434b5efe7a4c47)), closes [#4007](https://github.com/JiRaska/open-bank-oss/issues/4007)

## [0.10.7](https://github.com/JiRaska/open-bank-oss/compare/kyc-service-v0.10.6...kyc-service-v0.10.7) (2026-08-09)


### Bug Fixes

* **libs:** stamp ApiError.timestamp at construction instead of serving 1970 ([#3880](https://github.com/JiRaska/open-bank-oss/issues/3880)) ([b3e6672](https://github.com/JiRaska/open-bank-oss/commit/b3e6672c9e13470fc6353ad8a5483e4075875b1f))

## [0.10.6](https://github.com/JiRaska/open-bank-oss/compare/kyc-service-v0.10.5...kyc-service-v0.10.6) (2026-08-02)


### Bug Fixes

* **infra:** make the per-service Dockerfiles honest, and keep them that way ([#3392](https://github.com/JiRaska/open-bank-oss/issues/3392)) ([21f2ff4](https://github.com/JiRaska/open-bank-oss/commit/21f2ff497fffb782162a5f8333ac6fff97d6c171)), closes [#3016](https://github.com/JiRaska/open-bank-oss/issues/3016)

## [0.10.5](https://github.com/JiRaska/open-bank-oss/compare/kyc-service-v0.10.4...kyc-service-v0.10.5) (2026-07-31)


### Bug Fixes

* **governance:** correct 21 specs' dev port and gate it against quarkus.http.port ([#2697](https://github.com/JiRaska/open-bank-oss/issues/2697)) ([1d2f830](https://github.com/JiRaska/open-bank-oss/commit/1d2f8301d8b55664eed36860a0ec78717375a66b))

## [0.10.4](https://github.com/JiRaska/open-bank-oss/compare/kyc-service-v0.10.3...kyc-service-v0.10.4) (2026-07-26)


### Bug Fixes

* **authz:** grant ROLE_API to the M2M account, sweep the dead ROLE_SERVICE name, enforce parity ([#2442](https://github.com/JiRaska/open-bank-oss/issues/2442)) ([#2475](https://github.com/JiRaska/open-bank-oss/issues/2475)) ([9f138c1](https://github.com/JiRaska/open-bank-oss/commit/9f138c133051a44c13790578a2864a703bda3425))

## [0.10.3](https://github.com/JiRaska/open-bank-oss/compare/kyc-service-v0.10.2...kyc-service-v0.10.3) (2026-07-17)


### Bug Fixes

* **kyc:** atomic FOR UPDATE SKIP LOCKED outbox claim ([#1201](https://github.com/JiRaska/open-bank-oss/issues/1201)) ([#1494](https://github.com/JiRaska/open-bank-oss/issues/1494)) ([cd9fafb](https://github.com/JiRaska/open-bank-oss/commit/cd9fafb2249aa9473ee9c78fcc0b86f4241a93d4))

## [0.10.2](https://github.com/JiRaska/open-bank-oss/compare/kyc-service-v0.10.1...kyc-service-v0.10.2) (2026-07-16)


### Bug Fixes

* **party-service:** restore @PactBroker on provider verification (unblocks auto-deploy) ([#1166](https://github.com/JiRaska/open-bank-oss/issues/1166)) ([f9f28e5](https://github.com/JiRaska/open-bank-oss/commit/f9f28e5c700d5e98df59416aba4ac669e62e47a3))

## [0.10.1](https://github.com/JiRaska/open-bank-oss/compare/kyc-service-v0.10.0...kyc-service-v0.10.1) (2026-07-09)


### Bug Fixes

* **kyc-service:** fix silent Kafka group.id/auto.offset.reset config bug ([#694](https://github.com/JiRaska/open-bank-oss/issues/694)) ([7b9681f](https://github.com/JiRaska/open-bank-oss/commit/7b9681f5274d3dd0eca04db83b39e4cd198a8c4d)), closes [#686](https://github.com/JiRaska/open-bank-oss/issues/686)

## [0.10.0](https://github.com/JiRaska/open-bank-oss/compare/kyc-service-v0.9.1...kyc-service-v0.10.0) (2026-07-09)


### Features

* **kyc:** add first-increment PEP screening via sanctions-service PEP_GLOBAL list ([#634](https://github.com/JiRaska/open-bank-oss/issues/634)) ([9a2a31b](https://github.com/JiRaska/open-bank-oss/commit/9a2a31bc8aef91209c184005018eb36bb241cac1)), closes [#626](https://github.com/JiRaska/open-bank-oss/issues/626)

## [0.9.1](https://github.com/JiRaska/open-bank-oss/compare/kyc-service-v0.9.0...kyc-service-v0.9.1) (2026-07-07)


### Bug Fixes

* **account:** ktlintFormat AccountServiceLifecycleTest — Fleet lint red on main ([#480](https://github.com/JiRaska/open-bank-oss/issues/480)) ([37d303e](https://github.com/JiRaska/open-bank-oss/commit/37d303ef3e804f4cc30b79d8f0632ccfc2d942e7)), closes [#479](https://github.com/JiRaska/open-bank-oss/issues/479)

## [0.9.0](https://github.com/JiRaska/open-bank-oss/compare/kyc-service-v0.8.1...kyc-service-v0.9.0) (2026-07-07)


### Features

* **gdpr:** add kyc/card export coverage and disabled-by-default session-log retention ([#356](https://github.com/JiRaska/open-bank-oss/issues/356)) ([d627e0a](https://github.com/JiRaska/open-bank-oss/commit/d627e0a0d9c7514f65b53f8d253c2ae5394e5386))

## [0.8.1](https://github.com/JiRaska/open-bank-oss/compare/kyc-service-v0.8.0...kyc-service-v0.8.1) (2026-07-03)


### Security

* **docker-svc:** pin all Dockerfile base images to digest (Scorecard Pinned-Dependencies) ([#103](https://github.com/JiRaska/open-bank-oss/issues/103)) ([27c2dab](https://github.com/JiRaska/open-bank-oss/commit/27c2dabe6b9f9440532edf29a73c6e48e677206b))

## [0.8.0](https://github.com/JiRaska/open-bank-oss/compare/kyc-service-v0.7.1...kyc-service-v0.8.0) (2026-06-30)


### Features

* **kyc:** enforce maker-checker via ROLE_KYC_OPENER / ROLE_KYC_REVIEWER (ADR-0116) ([#13](https://github.com/JiRaska/open-bank-oss/issues/13)) ([6f24b9f](https://github.com/JiRaska/open-bank-oss/commit/6f24b9f8deb8da8b367052c3952666a16e13d496))

## [0.7.1](https://github.com/JiRaska/open-bank-oss/compare/kyc-service-v0.7.0...kyc-service-v0.7.1) (2026-06-30)


### Security

* **kyc:** Kafka mTLS migration — tls:9093 + KafkaUser + cert projection (ADR-0137 [#2665](https://github.com/JiRaska/open-bank-oss/issues/2665) Tier 2c) ([#2751](https://github.com/JiRaska/open-bank-oss/issues/2751)) ([89a246d](https://github.com/JiRaska/open-bank-oss/commit/89a246d0218a0cae15c441270bcaf9f5d512ffcc))

## [0.7.0](https://github.com/JiRaska/open-bank-oss/compare/kyc-service-v0.6.0...kyc-service-v0.7.0) (2026-06-29)


### Features

* **kyc:** GDPR Art.5 KYC case deletion after AML hold period (ADR-0118 §5) ([#2480](https://github.com/JiRaska/open-bank-oss/issues/2480)) ([abe6e17](https://github.com/JiRaska/open-bank-oss/commit/abe6e1704c36c97aa79c06bcfae03ee936a643df))


### Bug Fixes

* **admin-ui:** build deps+build stages on native arch to avoid QEMU SIGILL on x86 ([#2344](https://github.com/JiRaska/open-bank-oss/issues/2344)) ([b6fb6d5](https://github.com/JiRaska/open-bank-oss/commit/b6fb6d5a86a040f0dcc5f489d0b4c8d778c6ec50))
* **admin-ui:** build deps+build stages on native arch to avoid QEMU SIGILL on x86 ([#2358](https://github.com/JiRaska/open-bank-oss/issues/2358)) ([fab840a](https://github.com/JiRaska/open-bank-oss/commit/fab840aafcbc7b63782c8709f9d1bb34e3f4b0cd))
* **customer-edge:** add per-party rate-limit config key (ADR-0132) ([#2501](https://github.com/JiRaska/open-bank-oss/issues/2501)) ([213f528](https://github.com/JiRaska/open-bank-oss/commit/213f52818238585840a7dd18ad98066aebd135bb))
* **domestic-payment:** use ISO_LOCAL_DATE for valueDate in settlement ([#2237](https://github.com/JiRaska/open-bank-oss/issues/2237)) ([7295494](https://github.com/JiRaska/open-bank-oss/commit/72954940743f27bf7e49fede185ff20bc3e40060))
* **infra:** route docker.io CI pulls through ECR pull-through cache — zero NAT ([#2221](https://github.com/JiRaska/open-bank-oss/issues/2221)) ([52caaf2](https://github.com/JiRaska/open-bank-oss/commit/52caaf21097311e077e6ac011d388a7256769d89))
* **kyc:** handle PARTY_ERASED event to anonymise PII (GDPR Art. 17) ([fba1ffc](https://github.com/JiRaska/open-bank-oss/commit/fba1ffc417ea649dcf68a1a69d32189e9d391a7e))
* **notification:** ROLE_CUSTOMER on DELETE, lastUsedAt sweep, IDOR scope ([#2485](https://github.com/JiRaska/open-bank-oss/issues/2485) follow-up) ([#2490](https://github.com/JiRaska/open-bank-oss/issues/2490)) ([4277222](https://github.com/JiRaska/open-bank-oss/commit/4277222937a768f0c3890ed7f57757d726ffa8a5))
* **release:** restore transaction-service entry in release-please manifest ([#2351](https://github.com/JiRaska/open-bank-oss/issues/2351)) ([7694897](https://github.com/JiRaska/open-bank-oss/commit/7694897b8f282fdd529175d24e0cb56139655839)), closes [#2342](https://github.com/JiRaska/open-bank-oss/issues/2342)

## [0.6.0](https://github.com/JiRaska/open-bank-oss/compare/kyc-service-v0.5.2...kyc-service-v0.6.0) (2026-06-29)


### Features

* **kyc:** GDPR Art.5 KYC case deletion after AML hold period (ADR-0118 §5) ([#2480](https://github.com/JiRaska/open-bank-oss/issues/2480)) ([77d299f](https://github.com/JiRaska/open-bank-oss/commit/77d299f58c33083a2f288fbea881d30989d54291))

## [0.5.2](https://github.com/JiRaska/open-bank-oss/compare/kyc-service-v0.5.1...kyc-service-v0.5.2) (2026-06-28)


### Bug Fixes

* **kyc:** handle PARTY_ERASED event to anonymise PII (GDPR Art. 17) ([033753c](https://github.com/JiRaska/open-bank-oss/commit/033753c3d036faa36a3d05c95c4800c577857e5e))

## [0.5.1](https://github.com/JiRaska/open-bank-oss/compare/kyc-service-v0.5.0...kyc-service-v0.5.1) (2026-06-27)


### Bug Fixes

* **domestic-payment:** use ISO_LOCAL_DATE for valueDate in settlement ([#2237](https://github.com/JiRaska/open-bank-oss/issues/2237)) ([98f4e50](https://github.com/JiRaska/open-bank-oss/commit/98f4e502b116027bb12525b9c853044c39d30c53))

## [0.5.0](https://github.com/JiRaska/open-bank-oss/compare/kyc-service-v0.4.1...kyc-service-v0.5.0) (2026-06-25)


### Features

* **kyc:** inject Clock for DST determinism (ADR-0100 Layer 1, Refs [#1612](https://github.com/JiRaska/open-bank-oss/issues/1612)) ([#2133](https://github.com/JiRaska/open-bank-oss/issues/2133)) ([2c0e68c](https://github.com/JiRaska/open-bank-oss/commit/2c0e68cfcd1b68dd7162b31b362b295dea140307))

## [0.4.1](https://github.com/JiRaska/open-bank-oss/compare/kyc-service-v0.4.0...kyc-service-v0.4.1) (2026-06-23)


### Bug Fixes

* **infra:** commit swift-service-db Pod Identity association for WAL backups (ADR-0104 D4) ([#1793](https://github.com/JiRaska/open-bank-oss/issues/1793)) ([49fc6dd](https://github.com/JiRaska/open-bank-oss/commit/49fc6ddf988952f6281b4689f8c7eee1670a03f9))

## [0.4.0](https://github.com/JiRaska/open-bank-oss/compare/kyc-service-v0.3.1...kyc-service-v0.4.0) (2026-06-21)


### Features

* **c2-kover:** Kover coverage gate + anacredit oidc boot fix + AML FT interceptor fix (18 services) ([ad26ca7](https://github.com/JiRaska/open-bank-oss/commit/ad26ca7d58e62c8822e11f66f346926acc453058))
* **kyc:** approve/reject with SecurityContext identity and mandatory reason (ADR-0068) ([#1292](https://github.com/JiRaska/open-bank-oss/issues/1292)) ([12cd679](https://github.com/JiRaska/open-bank-oss/commit/12cd67970386db722555c2d7a8488392c0fad00c))
* **libs:** flip authz.enforce to true for non-money-path services (ADR-0034 D5) ([#1365](https://github.com/JiRaska/open-bank-oss/issues/1365)) ([6a4df3d](https://github.com/JiRaska/open-bank-oss/commit/6a4df3d763b026f66c683b161e1160d22a2a89e6))

## [0.3.1](https://github.com/JiRaska/open-bank-oss/compare/kyc-service-v0.3.0...kyc-service-v0.3.1) (2026-06-15)


### Bug Fixes

* **kyc:** 409 on duplicate active case + active-status lookup + reuse log ([#972](https://github.com/JiRaska/open-bank-oss/issues/972)) ([5846fee](https://github.com/JiRaska/open-bank-oss/commit/5846feeea6396e9229377d4fd7dbda087afae8c1)), closes [#536](https://github.com/JiRaska/open-bank-oss/issues/536)
* **kyc:** remove duplicate V5 Flyway migration (crashed startup) ([#1069](https://github.com/JiRaska/open-bank-oss/issues/1069)) ([c28f690](https://github.com/JiRaska/open-bank-oss/commit/c28f690416ba811f8a20ff1b93fb8d4a057d33d7))

## [0.3.0](https://github.com/JiRaska/open-bank-oss/compare/kyc-service-v0.2.0...kyc-service-v0.3.0) (2026-06-12)


### Features

* **account,party,onboarding:** sprint 2 — sanctions persistence, GDPR erasure, doc download, AbandonedCleaner fix ([#475](https://github.com/JiRaska/open-bank-oss/issues/475)) ([05b20d7](https://github.com/JiRaska/open-bank-oss/commit/05b20d764a6373d0ffd96ca84ab5a9a6ed54291f))
* **domestic-payment:** wire DomainMetrics counters (ADR-0077 Phase 2 sweep) ([#684](https://github.com/JiRaska/open-bank-oss/issues/684)) ([7bc6633](https://github.com/JiRaska/open-bank-oss/commit/7bc663347fd81e5fe0f49076e7eb64055b4baa5e))
* **kyc:** KYC metrics + outbox backlog gauge (ADR-0077/0079) ([#792](https://github.com/JiRaska/open-bank-oss/issues/792)) ([1a4e119](https://github.com/JiRaska/open-bank-oss/commit/1a4e11987aa02a1aa4d568e0fc744ce1b059b494))

## [0.2.0](https://github.com/JiRaska/open-bank-oss/compare/kyc-service-v0.1.1...kyc-service-v0.2.0) (2026-06-09)


### Features

* **admin-ui:** derive governance manifest from governance.yaml (ADR-0071 phase 2) ([#498](https://github.com/JiRaska/open-bank-oss/issues/498)) ([46c85e9](https://github.com/JiRaska/open-bank-oss/commit/46c85e98fe1e887eb82e2110efb5286fe0220d12))
* **build-logic:** convention plugin openbank.quarkus-service (ADR-0049 D1) ([#344](https://github.com/JiRaska/open-bank-oss/issues/344)) ([da71b7e](https://github.com/JiRaska/open-bank-oss/commit/da71b7e1705649c453b252c32fa06dc098210d63))
* **kyc:** auto-open a KYC case on PARTY_CREATED ([#534](https://github.com/JiRaska/open-bank-oss/issues/534)) ([0935320](https://github.com/JiRaska/open-bank-oss/commit/09353204d58b819a64b388c3fb4f61ce9d3c9658))
* **kyc:** sandbox straight-through auto-approve on PARTY_CREATED (ADR-0073 ph3, re-do) ([#541](https://github.com/JiRaska/open-bank-oss/issues/541)) ([f8c5f1f](https://github.com/JiRaska/open-bank-oss/commit/f8c5f1fee24c982fedf4e39d12f526ec399761aa))
* **party,kyc:** add ?status= filter to list endpoints for onboarding cockpit ([#420](https://github.com/JiRaska/open-bank-oss/issues/420)) ([3c3cee8](https://github.com/JiRaska/open-bank-oss/commit/3c3cee8cec1ca4896f9e30a1da5ff1c180e2a05f))


### Bug Fixes

* **gitops:** add Kafka value.deserializer env vars for payment services ([#366](https://github.com/JiRaska/open-bank-oss/issues/366)) ([b578775](https://github.com/JiRaska/open-bank-oss/commit/b57877557a04f6d4b7fe19bba90db3494eb6d6de))
* **gitops:** single-owner ArgoCD apps for product-catalog and audit-oidc ([#609](https://github.com/JiRaska/open-bank-oss/issues/609)) ([48959b1](https://github.com/JiRaska/open-bank-oss/commit/48959b1459fe696b05f0ec983a4daec3fce24207))
* **infra:** restore Keycloak login theme to dark blue/cyan ([#358](https://github.com/JiRaska/open-bank-oss/issues/358)) ([2e56cbc](https://github.com/JiRaska/open-bank-oss/commit/2e56cbc39dab44a2a7c6ed66edea533aebdca317))
