# Changelog

## [0.17.0](https://github.com/JiRaska/open-bank-oss/compare/swift-service-v0.16.0...swift-service-v0.17.0) (2026-12-28)


### Features

* **swift:** let two people resolve held MT103 messages ([#20678](https://github.com/JiRaska/open-bank-oss/issues/20678)) ([80d7881](https://github.com/JiRaska/open-bank-oss/commit/80d788108eece7715b9aa661fd9fd95d238798d2))

## [0.16.0](https://github.com/JiRaska/open-bank-oss/compare/swift-service-v0.15.0...swift-service-v0.16.0) (2026-12-27)


### Features

* **swift:** tell the customer when an MT103 is rejected ([#20630](https://github.com/JiRaska/open-bank-oss/issues/20630)) ([f2f6308](https://github.com/JiRaska/open-bank-oss/commit/f2f6308fcfcb2787d3e132d072fa7c2079b9bc75))

## [0.15.0](https://github.com/JiRaska/open-bank-oss/compare/swift-service-v0.14.5...swift-service-v0.15.0) (2026-12-26)


### Features

* **swift:** confirm the debtor account may be debited before an MT103 is sent ([#20387](https://github.com/JiRaska/open-bank-oss/issues/20387)) ([7bea637](https://github.com/JiRaska/open-bank-oss/commit/7bea637861cf59a63e4a991352957b8fb435ffbc))

## [0.14.5](https://github.com/JiRaska/open-bank-oss/compare/swift-service-v0.14.4...swift-service-v0.14.5) (2026-12-23)


### Bug Fixes

* **swift:** claim an MT103 before submitting it to the scheme ([#20211](https://github.com/JiRaska/open-bank-oss/issues/20211)) ([c712160](https://github.com/JiRaska/open-bank-oss/commit/c712160778c18938bf61dca66e2f14c0a8efaa2a)), refs [#19437](https://github.com/JiRaska/open-bank-oss/issues/19437)

## [0.14.4](https://github.com/JiRaska/open-bank-oss/compare/swift-service-v0.14.3...swift-service-v0.14.4) (2026-11-20)


### Bug Fixes

* **swift:** validate released-payment IBANs with the shared Iban validator ([#16763](https://github.com/JiRaska/open-bank-oss/issues/16763)) ([07002c6](https://github.com/JiRaska/open-bank-oss/commit/07002c6cd4d07052fdb3e7831dd4212924289f0c))

## [0.14.3](https://github.com/JiRaska/open-bank-oss/compare/swift-service-v0.14.2...swift-service-v0.14.3) (2026-11-16)


### Bug Fixes

* **statement,swift,tax-reporting:** reload outbound mTLS client certificates ([#16418](https://github.com/JiRaska/open-bank-oss/issues/16418)) ([037fffa](https://github.com/JiRaska/open-bank-oss/commit/037fffa983a283517805c7858c3fb01c2219468a))

## [0.14.2](https://github.com/JiRaska/open-bank-oss/compare/swift-service-v0.14.1...swift-service-v0.14.2) (2026-11-15)


### Bug Fixes

* **swift:** screen debtor and beneficiary against sanctions before MT103 release ([#16219](https://github.com/JiRaska/open-bank-oss/issues/16219)) ([1936798](https://github.com/JiRaska/open-bank-oss/commit/19367984d9c563abd7e71a69ca7dd326655eb0bf))

## [0.14.1](https://github.com/JiRaska/open-bank-oss/compare/swift-service-v0.14.0...swift-service-v0.14.1) (2026-10-28)


### Bug Fixes

* **swift:** preserve institution transfer safeguards on current main ([#13838](https://github.com/JiRaska/open-bank-oss/issues/13838)) ([a9d9549](https://github.com/JiRaska/open-bank-oss/commit/a9d954930bf32a32340faece398777838ded4992))

## [0.14.0](https://github.com/JiRaska/open-bank-oss/compare/swift-service-v0.13.4...swift-service-v0.14.0) (2026-10-26)


### Features

* **swift:** bank-own institution transfers over the clearing rails ([#13904](https://github.com/JiRaska/open-bank-oss/issues/13904)) ([71a4532](https://github.com/JiRaska/open-bank-oss/commit/71a4532011239330fd12f6387777b5f2a6657864))

## [0.13.4](https://github.com/JiRaska/open-bank-oss/compare/swift-service-v0.13.3...swift-service-v0.13.4) (2026-10-24)


### Bug Fixes

* **swift:** re-drive an accepted MT103 whose settlement booking is unproven ([#13696](https://github.com/JiRaska/open-bank-oss/issues/13696)) ([2bf26c9](https://github.com/JiRaska/open-bank-oss/commit/2bf26c915898e624056fec3d0f471968de5783e3))

## [0.13.3](https://github.com/JiRaska/open-bank-oss/compare/swift-service-v0.13.2...swift-service-v0.13.3) (2026-10-23)


### Bug Fixes

* **swift:** alert on an unbooked MT103 the scheme accepted ([#13689](https://github.com/JiRaska/open-bank-oss/issues/13689)) ([7228d8f](https://github.com/JiRaska/open-bank-oss/commit/7228d8f107ce0f790196afcb69faf374ddf03781)), closes [#13623](https://github.com/JiRaska/open-bank-oss/issues/13623)

## [0.13.2](https://github.com/JiRaska/open-bank-oss/compare/swift-service-v0.13.1...swift-service-v0.13.2) (2026-10-23)


### Bug Fixes

* **swift:** settle only a COMPLETED 201 that matches the request ([#13622](https://github.com/JiRaska/open-bank-oss/issues/13622)) ([fad71f4](https://github.com/JiRaska/open-bank-oss/commit/fad71f4593cbd0f39cb852529f96b6e3a6802bea))

## [0.13.1](https://github.com/JiRaska/open-bank-oss/compare/swift-service-v0.13.0...swift-service-v0.13.1) (2026-10-19)


### Bug Fixes

* **swift:** send valueDate as ISO so MT103 settlement can book ([#13232](https://github.com/JiRaska/open-bank-oss/issues/13232)) ([220e2b5](https://github.com/JiRaska/open-bank-oss/commit/220e2b536fd890a406ef4f93086d1eabf6aa9c11))

## [0.13.0](https://github.com/JiRaska/open-bank-oss/compare/swift-service-v0.12.3...swift-service-v0.13.0) (2026-10-16)


### Features

* **approval:** ADR-0227 D1 canonical ApprovalItem + D3 inbox amount/risk/age filters ([#12768](https://github.com/JiRaska/open-bank-oss/issues/12768)) ([5cc84e1](https://github.com/JiRaska/open-bank-oss/commit/5cc84e195a86d8453e3af84d73d70329940cd006))

## [0.12.3](https://github.com/JiRaska/open-bank-oss/compare/swift-service-v0.12.2...swift-service-v0.12.3) (2026-10-14)


### Bug Fixes

* audit follow-ups 4-12 — live rules.yaml reads, timeout/pool gates, ADR staleness gate, coverage floors ([#12773](https://github.com/JiRaska/open-bank-oss/issues/12773)) ([09377e6](https://github.com/JiRaska/open-bank-oss/commit/09377e6fe51a06df94b5ad8040c5cc1478c3d416))

## [0.12.2](https://github.com/JiRaska/open-bank-oss/compare/swift-service-v0.12.1...swift-service-v0.12.2) (2026-10-07)


### Bug Fixes

* **approval:** preserve verified maker actor kind ([#12159](https://github.com/JiRaska/open-bank-oss/issues/12159)) ([74cba34](https://github.com/JiRaska/open-bank-oss/commit/74cba348b75c0b318902c033bf81356ddba32393))

## [0.12.1](https://github.com/JiRaska/open-bank-oss/compare/swift-service-v0.12.0...swift-service-v0.12.1) (2026-10-04)


### Bug Fixes

* **swift:** describe error responses as the ProblemDetail the service sends ([#12079](https://github.com/JiRaska/open-bank-oss/issues/12079)) ([12ec893](https://github.com/JiRaska/open-bank-oss/commit/12ec893fd3c6037d69306a8bfe0e384bf855b3e3))

## [0.12.0](https://github.com/JiRaska/open-bank-oss/compare/swift-service-v0.11.7...swift-service-v0.12.0) (2026-10-03)


### Features

* **swift:** build kernel Money at the submit boundary ([#11971](https://github.com/JiRaska/open-bank-oss/issues/11971)) ([d5c8c73](https://github.com/JiRaska/open-bank-oss/commit/d5c8c73cf5f935c55d0b59bfbe3a2af46d5a6937)), closes [#11604](https://github.com/JiRaska/open-bank-oss/issues/11604)

## [0.11.7](https://github.com/JiRaska/open-bank-oss/compare/swift-service-v0.11.6...swift-service-v0.11.7) (2026-10-03)


### Performance

* **swift:** move the outbox onto the kernel v2 repository (ADR-0327 phase 3 pilot) ([#11871](https://github.com/JiRaska/open-bank-oss/issues/11871)) ([e2dd5a7](https://github.com/JiRaska/open-bank-oss/commit/e2dd5a71828478b1db5aaaa28f035393bfb03e9b)), closes [#11652](https://github.com/JiRaska/open-bank-oss/issues/11652)

## [0.11.6](https://github.com/JiRaska/open-bank-oss/compare/swift-service-v0.11.5...swift-service-v0.11.6) (2026-09-29)


### Bug Fixes

* **admin-ui:** restore trustworthy Test Intelligence evidence ([#10276](https://github.com/JiRaska/open-bank-oss/issues/10276)) ([2c05c91](https://github.com/JiRaska/open-bank-oss/commit/2c05c9161431f3122001c701f24650333ceb4456))

## [0.11.5](https://github.com/JiRaska/open-bank-oss/compare/swift-service-v0.11.4...swift-service-v0.11.5) (2026-09-26)


### Security

* **fleet:** scope OIDC TLS verification=none to %dev in 23 money-path services ([#10869](https://github.com/JiRaska/open-bank-oss/issues/10869)) ([5bfbdb1](https://github.com/JiRaska/open-bank-oss/commit/5bfbdb1f53fdc9a72b2e2812548537d5840fbe68))

## [0.11.4](https://github.com/JiRaska/open-bank-oss/compare/swift-service-v0.11.3...swift-service-v0.11.4) (2026-09-22)


### Security

* **transaction:** own M2M identities for batch-2 money-path writers ([#10486](https://github.com/JiRaska/open-bank-oss/issues/10486) batch 2) ([#10525](https://github.com/JiRaska/open-bank-oss/issues/10525)) ([c5a7270](https://github.com/JiRaska/open-bank-oss/commit/c5a7270804c6a0104b50a4d204671a84c08e8444))

## [0.11.3](https://github.com/JiRaska/open-bank-oss/compare/swift-service-v0.11.2...swift-service-v0.11.3) (2026-09-13)


### Bug Fixes

* **pid:** publish the request schemas the resources actually parse (14 services, 100 findings → 0) ([#8838](https://github.com/JiRaska/open-bank-oss/issues/8838)) ([9720f8f](https://github.com/JiRaska/open-bank-oss/commit/9720f8fb1763ce9706a0a72b1968e70d0ed9d00c))
* **swift:** guard swift_outbox created_at plausibility at INSERT ([#9295](https://github.com/JiRaska/open-bank-oss/issues/9295)) ([8ab87a9](https://github.com/JiRaska/open-bank-oss/commit/8ab87a93d4a29f91e1c14b505c40cadbcc09cc7d))

## [0.11.2](https://github.com/JiRaska/open-bank-oss/compare/swift-service-v0.11.1...swift-service-v0.11.2) (2026-09-08)


### Bug Fixes

* **swift:** give the test JVM the same 2g ceiling account and lending already run ([#8934](https://github.com/JiRaska/open-bank-oss/issues/8934)) ([f7020af](https://github.com/JiRaska/open-bank-oss/commit/f7020aff16bc108706cfc548030763ca0feb3800))
* **swift:** publish COMPLETED, the terminal status the pact already asserts ([#6016](https://github.com/JiRaska/open-bank-oss/issues/6016)) ([65b5110](https://github.com/JiRaska/open-bank-oss/commit/65b5110575c4d896e39fc2d0a48f397d81aea7e5))
* **swift:** publish operator acknowledge and reject through the outbox ([#8752](https://github.com/JiRaska/open-bank-oss/issues/8752)) ([cf193f0](https://github.com/JiRaska/open-bank-oss/commit/cf193f04c637156debb573b78d1e4d2b3e0f8514))
* **swift:** raise test-worker heap to 3g — 2g still OOMs the full suite on CI ([#8970](https://github.com/JiRaska/open-bank-oss/issues/8970)) ([1ee7280](https://github.com/JiRaska/open-bank-oss/commit/1ee7280a8db300cbf63b4ac16655238ac584ee98)), closes [#8916](https://github.com/JiRaska/open-bank-oss/issues/8916)

## [0.11.1](https://github.com/JiRaska/open-bank-oss/compare/swift-service-v0.11.0...swift-service-v0.11.1) (2026-09-03)


### Bug Fixes

* **standing-order,swift,tax-reporting:** entity timestamp defaults EPOCH -&gt; Instant.now() ([#8462](https://github.com/JiRaska/open-bank-oss/issues/8462)) ([09119bb](https://github.com/JiRaska/open-bank-oss/commit/09119bbcb2c79c5fda9310060cb97d537c777a93))

## [0.11.0](https://github.com/JiRaska/open-bank-oss/compare/swift-service-v0.10.0...swift-service-v0.11.0) (2026-08-24)


### Features

* **libs:** persist synthetic outbox taint ([#6731](https://github.com/JiRaska/open-bank-oss/issues/6731)) ([f8d165d](https://github.com/JiRaska/open-bank-oss/commit/f8d165dd695cc63ad0181ac97f4303b26c4ded18))

## [0.10.0](https://github.com/JiRaska/open-bank-oss/compare/swift-service-v0.9.0...swift-service-v0.10.0) (2026-08-24)


### Features

* **testing:** enforce synthetic taint REST boundaries ([#6724](https://github.com/JiRaska/open-bank-oss/issues/6724)) ([569c856](https://github.com/JiRaska/open-bank-oss/commit/569c85624aa3d6f1933865ae7ebcb69589d7d60d))

## [0.9.0](https://github.com/JiRaska/open-bank-oss/compare/swift-service-v0.8.0...swift-service-v0.9.0) (2026-08-19)


### Features

* **swift:** expose pending four-eyes approvals via approval inbox ([#5679](https://github.com/JiRaska/open-bank-oss/issues/5679)) ([#5696](https://github.com/JiRaska/open-bank-oss/issues/5696)) ([9824471](https://github.com/JiRaska/open-bank-oss/commit/98244714c936eae8f713cbe6c3b462dc19e5b573))

## [0.8.0](https://github.com/JiRaska/open-bank-oss/compare/swift-service-v0.7.6...swift-service-v0.8.0) (2026-08-18)


### Features

* **ci:** isolate provider-pact verification from main-push build (ADR-0250 Phase 2) ([#5462](https://github.com/JiRaska/open-bank-oss/issues/5462)) ([deca231](https://github.com/JiRaska/open-bank-oss/commit/deca23153b0785265e421fa3c86bde64bf80f222))


### Bug Fixes

* **libs-runtime:** switch AbstractOutboxDispatcher.metrics to constructor injection ([#5199](https://github.com/JiRaska/open-bank-oss/issues/5199)) ([1d07563](https://github.com/JiRaska/open-bank-oss/commit/1d075635ef70004e8b9b50475cd97aa31c9beafd)), closes [#5128](https://github.com/JiRaska/open-bank-oss/issues/5128)

## [0.7.6](https://github.com/JiRaska/open-bank-oss/compare/swift-service-v0.7.5...swift-service-v0.7.6) (2026-08-18)


### Bug Fixes

* **swift:** add sourceService for AuditConsumer attribution ([#5349](https://github.com/JiRaska/open-bank-oss/issues/5349)) ([2c6975c](https://github.com/JiRaska/open-bank-oss/commit/2c6975c09a13c8a5d3454fc6ef5ecf277f30000a)), closes [#5256](https://github.com/JiRaska/open-bank-oss/issues/5256)

## [0.7.5](https://github.com/JiRaska/open-bank-oss/compare/swift-service-v0.7.4...swift-service-v0.7.5) (2026-08-17)


### Bug Fixes

* **libs-domain:** read markFailed's persisted status instead of predicting it ([#5203](https://github.com/JiRaska/open-bank-oss/issues/5203)) ([14fae69](https://github.com/JiRaska/open-bank-oss/commit/14fae6995e78bfa47f18aba75a6da056b2f62a7a)), closes [#5128](https://github.com/JiRaska/open-bank-oss/issues/5128)

## [0.7.4](https://github.com/JiRaska/open-bank-oss/compare/swift-service-v0.7.3...swift-service-v0.7.4) (2026-08-02)


### Bug Fixes

* **infra:** make the per-service Dockerfiles honest, and keep them that way ([#3392](https://github.com/JiRaska/open-bank-oss/issues/3392)) ([21f2ff4](https://github.com/JiRaska/open-bank-oss/commit/21f2ff497fffb782162a5f8333ac6fff97d6c171)), closes [#3016](https://github.com/JiRaska/open-bank-oss/issues/3016)

## [0.7.3](https://github.com/JiRaska/open-bank-oss/compare/swift-service-v0.7.2...swift-service-v0.7.3) (2026-08-01)


### Bug Fixes

* **approvals:** a null JSON body on the four-eyes decide endpoint returned 500 ([#3029](https://github.com/JiRaska/open-bank-oss/issues/3029)) ([#3032](https://github.com/JiRaska/open-bank-oss/issues/3032)) ([36ff2ac](https://github.com/JiRaska/open-bank-oss/commit/36ff2ac571df954a408f80fa7d661967953d6144))
* **money-path:** a null JSON body returned 500 on 12 handlers ([#3038](https://github.com/JiRaska/open-bank-oss/issues/3038)) ([#3050](https://github.com/JiRaska/open-bank-oss/issues/3050)) ([7af4d19](https://github.com/JiRaska/open-bank-oss/commit/7af4d19aac4a0d75e221fbc64a1a24196e61ce8f))

## [0.7.2](https://github.com/JiRaska/open-bank-oss/compare/swift-service-v0.7.1...swift-service-v0.7.2) (2026-07-17)


### Bug Fixes

* **swift:** atomic FOR UPDATE SKIP LOCKED outbox claim ([#1201](https://github.com/JiRaska/open-bank-oss/issues/1201)) ([#1557](https://github.com/JiRaska/open-bank-oss/issues/1557)) ([a3bc10e](https://github.com/JiRaska/open-bank-oss/commit/a3bc10e8323ac627a94d3895b7ea272104965a26))

## [0.7.1](https://github.com/JiRaska/open-bank-oss/compare/swift-service-v0.7.0...swift-service-v0.7.1) (2026-07-12)


### Bug Fixes

* **swift:** fail-closed crash bug + add clearing-simulator pact coverage ([#468](https://github.com/JiRaska/open-bank-oss/issues/468)) ([#871](https://github.com/JiRaska/open-bank-oss/issues/871)) ([175c693](https://github.com/JiRaska/open-bank-oss/commit/175c69307a53da7eeac2639ee6ccff7fa5071a4e))

## [0.7.0](https://github.com/JiRaska/open-bank-oss/compare/swift-service-v0.6.9...swift-service-v0.7.0) (2026-07-08)


### Features

* **swift:** wire four-eyes enforcement mechanism (ADR-0155) ([#564](https://github.com/JiRaska/open-bank-oss/issues/564)) ([b295685](https://github.com/JiRaska/open-bank-oss/commit/b295685ff4af639fd14e1de76f7057ddae6e6f60)), closes [#413](https://github.com/JiRaska/open-bank-oss/issues/413)


### Security

* **swift:** add missing @RolesAllowed guard on the send endpoint ([#568](https://github.com/JiRaska/open-bank-oss/issues/568)) ([e0eb197](https://github.com/JiRaska/open-bank-oss/commit/e0eb1978406d6a568e206e944b212e61ba9a7043))

## [0.6.9](https://github.com/JiRaska/open-bank-oss/compare/swift-service-v0.6.8...swift-service-v0.6.9) (2026-07-07)


### Bug Fixes

* **account:** ktlintFormat AccountServiceLifecycleTest — Fleet lint red on main ([#480](https://github.com/JiRaska/open-bank-oss/issues/480)) ([37d303e](https://github.com/JiRaska/open-bank-oss/commit/37d303ef3e804f4cc30b79d8f0632ccfc2d942e7)), closes [#479](https://github.com/JiRaska/open-bank-oss/issues/479)

## [0.6.8](https://github.com/JiRaska/open-bank-oss/compare/swift-service-v0.6.7...swift-service-v0.6.8) (2026-07-07)


### Security

* **swift:** enforce OPA authorization on SWIFT endpoints (ADR-0034 Phase 5) ([#418](https://github.com/JiRaska/open-bank-oss/issues/418)) ([cf4f060](https://github.com/JiRaska/open-bank-oss/commit/cf4f06089ec728020ad8db545b8b1a78c26066e8))

## [0.6.7](https://github.com/JiRaska/open-bank-oss/compare/swift-service-v0.6.6...swift-service-v0.6.7) (2026-07-03)


### Bug Fixes

* **libs-domain:** carry interbank settlement date through to pacs.008 (IntrBkSttlmDt) ([#195](https://github.com/JiRaska/open-bank-oss/issues/195)) ([62eef5e](https://github.com/JiRaska/open-bank-oss/commit/62eef5ef21626a56099ccfe9ebc6f6e5387a85b6))

## [0.6.6](https://github.com/JiRaska/open-bank-oss/compare/swift-service-v0.6.5...swift-service-v0.6.6) (2026-07-03)


### Security

* **docker-svc:** pin all Dockerfile base images to digest (Scorecard Pinned-Dependencies) ([#103](https://github.com/JiRaska/open-bank-oss/issues/103)) ([27c2dab](https://github.com/JiRaska/open-bank-oss/commit/27c2dabe6b9f9440532edf29a73c6e48e677206b))

## [0.6.5](https://github.com/JiRaska/open-bank-oss/compare/swift-service-v0.6.4...swift-service-v0.6.5) (2026-06-29)


### Security

* **kafka:** mTLS + ACLs for payment.scheme-accepted, no global gate flip (ADR-0137) ([#2602](https://github.com/JiRaska/open-bank-oss/issues/2602)) ([b143022](https://github.com/JiRaska/open-bank-oss/commit/b143022f6ab76c4ff817ddbd4467fc578b8ee193))

## [0.6.4](https://github.com/JiRaska/open-bank-oss/compare/swift-service-v0.6.3...swift-service-v0.6.4) (2026-06-29)


### Bug Fixes

* **admin-ui:** build deps+build stages on native arch to avoid QEMU SIGILL on x86 ([#2344](https://github.com/JiRaska/open-bank-oss/issues/2344)) ([b6fb6d5](https://github.com/JiRaska/open-bank-oss/commit/b6fb6d5a86a040f0dcc5f489d0b4c8d778c6ec50))
* **admin-ui:** build deps+build stages on native arch to avoid QEMU SIGILL on x86 ([#2358](https://github.com/JiRaska/open-bank-oss/issues/2358)) ([fab840a](https://github.com/JiRaska/open-bank-oss/commit/fab840aafcbc7b63782c8709f9d1bb34e3f4b0cd))
* **customer-edge:** add per-party rate-limit config key (ADR-0132) ([#2501](https://github.com/JiRaska/open-bank-oss/issues/2501)) ([213f528](https://github.com/JiRaska/open-bank-oss/commit/213f52818238585840a7dd18ad98066aebd135bb))
* **domestic-payment:** use ISO_LOCAL_DATE for valueDate in settlement ([#2237](https://github.com/JiRaska/open-bank-oss/issues/2237)) ([7295494](https://github.com/JiRaska/open-bank-oss/commit/72954940743f27bf7e49fede185ff20bc3e40060))
* **notification:** ROLE_CUSTOMER on DELETE, lastUsedAt sweep, IDOR scope ([#2485](https://github.com/JiRaska/open-bank-oss/issues/2485) follow-up) ([#2490](https://github.com/JiRaska/open-bank-oss/issues/2490)) ([4277222](https://github.com/JiRaska/open-bank-oss/commit/4277222937a768f0c3890ed7f57757d726ffa8a5))
* **release:** restore transaction-service entry in release-please manifest ([#2351](https://github.com/JiRaska/open-bank-oss/issues/2351)) ([7694897](https://github.com/JiRaska/open-bank-oss/commit/7694897b8f282fdd529175d24e0cb56139655839)), closes [#2342](https://github.com/JiRaska/open-bank-oss/issues/2342)
* **swift:** disable Quarkus JUnit FacadeClassLoader in CI ([#2404](https://github.com/JiRaska/open-bank-oss/issues/2404)) ([#2506](https://github.com/JiRaska/open-bank-oss/issues/2506)) ([7a6294e](https://github.com/JiRaska/open-bank-oss/commit/7a6294e2dd1dd0470d5d3468dc170b7299089d6b))
* **swift:** stop fleet-CI hang — CI-skip boot smoke + disable Kafka devservices ([#2415](https://github.com/JiRaska/open-bank-oss/issues/2415)) ([fb7127e](https://github.com/JiRaska/open-bank-oss/commit/fb7127e456a49f11bdc0b276e9293c4e3fc1c13e))

## [0.6.3](https://github.com/JiRaska/open-bank-oss/compare/swift-service-v0.6.2...swift-service-v0.6.3) (2026-06-29)


### Bug Fixes

* **swift:** disable Quarkus JUnit FacadeClassLoader in CI ([#2404](https://github.com/JiRaska/open-bank-oss/issues/2404)) ([#2506](https://github.com/JiRaska/open-bank-oss/issues/2506)) ([573cf7b](https://github.com/JiRaska/open-bank-oss/commit/573cf7ba86f619269b53f23567cc21b3a776d358))

## [0.6.2](https://github.com/JiRaska/open-bank-oss/compare/swift-service-v0.6.1...swift-service-v0.6.2) (2026-06-29)


### Bug Fixes

* **swift:** stop fleet-CI hang — CI-skip boot smoke + disable Kafka devservices ([#2415](https://github.com/JiRaska/open-bank-oss/issues/2415)) ([6eeb8c9](https://github.com/JiRaska/open-bank-oss/commit/6eeb8c9ba802bee975ad454ac40f50f35d2bff37))

## [0.6.1](https://github.com/JiRaska/open-bank-oss/compare/swift-service-v0.6.0...swift-service-v0.6.1) (2026-06-27)


### Bug Fixes

* **domestic-payment:** use ISO_LOCAL_DATE for valueDate in settlement ([#2237](https://github.com/JiRaska/open-bank-oss/issues/2237)) ([98f4e50](https://github.com/JiRaska/open-bank-oss/commit/98f4e502b116027bb12525b9c853044c39d30c53))

## [0.6.0](https://github.com/JiRaska/open-bank-oss/compare/swift-service-v0.5.0...swift-service-v0.6.0) (2026-06-25)


### Features

* **swift:** inject Clock for DST determinism (ADR-0100 Layer 1, Refs [#1612](https://github.com/JiRaska/open-bank-oss/issues/1612)) ([#2095](https://github.com/JiRaska/open-bank-oss/issues/2095)) ([192d157](https://github.com/JiRaska/open-bank-oss/commit/192d1573c4b3e9bbeb7ad58f90554dddecf68dfe))

## [0.5.0](https://github.com/JiRaska/open-bank-oss/compare/swift-service-v0.4.0...swift-service-v0.5.0) (2026-06-25)


### Features

* **domestic-payment,swift,libs:** ADR-0104 D4 — SchemeGateway fan-out to domestic & swift rails ([331e7dd](https://github.com/JiRaska/open-bank-oss/commit/331e7ddb148c021d951521f570cc39c75aec5a3c))
* **fraud,swift:** add Pact consumer contracts for transaction + SWIFT events (ADR-0092, Refs [#1612](https://github.com/JiRaska/open-bank-oss/issues/1612)) ([#2024](https://github.com/JiRaska/open-bank-oss/issues/2024)) ([2cb470b](https://github.com/JiRaska/open-bank-oss/commit/2cb470bb18db463d9707ca85ed3913ef9c03712e))
* **swift-service:** trigger transaction-service settlement after scheme ACSC (ADR-0108) ([#1872](https://github.com/JiRaska/open-bank-oss/issues/1872)) ([d3fcf2c](https://github.com/JiRaska/open-bank-oss/commit/d3fcf2c18b8771f105481016f4ea241d01aea4ab))
* **swift,transaction:** add Pact provider verification for message contracts (ADR-0092) ([#2063](https://github.com/JiRaska/open-bank-oss/issues/2063)) ([9d0ead6](https://github.com/JiRaska/open-bank-oss/commit/9d0ead608fb576b78cd17f93da5c35232f328d64))
* **transaction,payment:** ADR-0103 D2 — stamp rail + instructionType at settlement (transaction-service + 4 rails) ([#1940](https://github.com/JiRaska/open-bank-oss/issues/1940)) ([785ca02](https://github.com/JiRaska/open-bank-oss/commit/785ca024d434c845dadade0190551fdd18da17a9))


### Bug Fixes

* **swift-service,domestic-payment,sepa-instant:** ADR-0104 D4 remaining — port extraction, repo fix, tests, threat models ([fbce147](https://github.com/JiRaska/open-bank-oss/commit/fbce1475004a90d816aeadf5f049783ffc086e04))
* **swift-service:** add @Version optimistic lock to SwiftMessageEntity (issue [#1833](https://github.com/JiRaska/open-bank-oss/issues/1833)) ([a023932](https://github.com/JiRaska/open-bank-oss/commit/a023932abd351e5150a501826e3d05e4862c885e))
* **swift-service:** migrate value_date to date type and validate YYYYMMDD format ([#1857](https://github.com/JiRaska/open-bank-oss/issues/1857)) ([e4549e3](https://github.com/JiRaska/open-bank-oss/commit/e4549e33b675b91f451e1204409e5a767d4ea291))

## [0.4.0](https://github.com/JiRaska/open-bank-oss/compare/swift-service-v0.3.0...swift-service-v0.4.0) (2026-06-12)


### Features

* **domestic-payment:** wire DomainMetrics counters (ADR-0077 Phase 2 sweep) ([#684](https://github.com/JiRaska/open-bank-oss/issues/684)) ([7bc6633](https://github.com/JiRaska/open-bank-oss/commit/7bc663347fd81e5fe0f49076e7eb64055b4baa5e))
* **swift:** outbox backlog gauge + countProcessable (ADR-0077/0079) ([#808](https://github.com/JiRaska/open-bank-oss/issues/808)) ([d3e5a26](https://github.com/JiRaska/open-bank-oss/commit/d3e5a2675e3a23a5e76f43bec54cbcc011940ddf))

## [0.3.0](https://github.com/JiRaska/open-bank-oss/compare/swift-service-v0.2.0...swift-service-v0.3.0) (2026-06-10)


### Features

* **admin-ui:** derive governance manifest from governance.yaml (ADR-0071 phase 2) ([#498](https://github.com/JiRaska/open-bank-oss/issues/498)) ([46c85e9](https://github.com/JiRaska/open-bank-oss/commit/46c85e98fe1e887eb82e2110efb5286fe0220d12))


### Bug Fixes

* **gitops:** single-owner ArgoCD apps for product-catalog and audit-oidc ([#609](https://github.com/JiRaska/open-bank-oss/issues/609)) ([48959b1](https://github.com/JiRaska/open-bank-oss/commit/48959b1459fe696b05f0ec983a4daec3fce24207))

## [0.2.0](https://github.com/JiRaska/open-bank-oss/compare/swift-service-v0.1.0...swift-service-v0.2.0) (2026-06-06)


### Features

* **build-logic:** convention plugin openbank.quarkus-service (ADR-0049 D1) ([#344](https://github.com/JiRaska/open-bank-oss/issues/344)) ([da71b7e](https://github.com/JiRaska/open-bank-oss/commit/da71b7e1705649c453b252c32fa06dc098210d63))
* **coverage:** enforce kover 40% floor on all 13 money-path services ([#338](https://github.com/JiRaska/open-bank-oss/issues/338)) ([6e5f132](https://github.com/JiRaska/open-bank-oss/commit/6e5f132ab1f0c3723104276d373307f76076d483))


### Bug Fixes

* **gitops:** add Kafka value.deserializer env vars for payment services ([#366](https://github.com/JiRaska/open-bank-oss/issues/366)) ([b578775](https://github.com/JiRaska/open-bank-oss/commit/b57877557a04f6d4b7fe19bba90db3494eb6d6de))
* **infra:** restore Keycloak login theme to dark blue/cyan ([#358](https://github.com/JiRaska/open-bank-oss/issues/358)) ([2e56cbc](https://github.com/JiRaska/open-bank-oss/commit/2e56cbc39dab44a2a7c6ed66edea533aebdca317))
