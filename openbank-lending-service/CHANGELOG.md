# Changelog

## [0.61.0](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.60.0...lending-service-v0.61.0) (2027-01-02)


### Features

* **lending:** publish loan allowance movements by stage for FINREP F 12 ([#20977](https://github.com/JiRaska/open-bank-oss/issues/20977)) ([e26a6a5](https://github.com/JiRaska/open-bank-oss/commit/e26a6a50d2f620119d572928fe442fdd872fc15b))


### Bug Fixes

* **observability:** report lost product shadow evidence from account and lending ([#21145](https://github.com/JiRaska/open-bank-oss/issues/21145)) ([bb157b9](https://github.com/JiRaska/open-bank-oss/commit/bb157b98fa09b7a6fad31bb647c638c438098b8b))

## [0.60.0](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.59.0...lending-service-v0.60.0) (2027-01-01)


### Features

* **lending:** state the outstanding principal on a customer's loans ([#20942](https://github.com/JiRaska/open-bank-oss/issues/20942)) ([565c738](https://github.com/JiRaska/open-bank-oss/commit/565c738b59a05651a7425e252814b52b9da9f193))

## [0.59.0](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.58.0...lending-service-v0.59.0) (2026-12-31)


### Features

* **lending:** compare repayment splits with the signed product IR ([#20425](https://github.com/JiRaska/open-bank-oss/issues/20425)) ([ae8a9c4](https://github.com/JiRaska/open-bank-oss/commit/ae8a9c4eaf71faa30059d9d7fb93eb2a58770246))

## [0.58.0](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.57.0...lending-service-v0.58.0) (2026-12-30)


### Features

* **gdpr:** prepare retention reports for lending and dispute tests ([#20342](https://github.com/JiRaska/open-bank-oss/issues/20342)) ([204d86b](https://github.com/JiRaska/open-bank-oss/commit/204d86b0c455d7d82a54757eca11a30a280a37a1))

## [0.57.0](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.56.0...lending-service-v0.57.0) (2026-12-28)


### Features

* **finrep:** derive F 18.00 and F 19.00 from recorded credit quality ([#20649](https://github.com/JiRaska/open-bank-oss/issues/20649)) ([80fe6c5](https://github.com/JiRaska/open-bank-oss/commit/80fe6c5bcf212d5ec66d6b53078efe0b22fd4e73))
* **lending:** repay an amount by the loan's pinned allocation order ([#20365](https://github.com/JiRaska/open-bank-oss/issues/20365)) ([4131b71](https://github.com/JiRaska/open-bank-oss/commit/4131b71602a2c3ee4cb703d10c8a7764e7e32f25))

## [0.56.0](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.55.3...lending-service-v0.56.0) (2026-12-26)


### Features

* **lending:** let party-service ask whether a party has open credit ([#20334](https://github.com/JiRaska/open-bank-oss/issues/20334)) ([e7c2eb3](https://github.com/JiRaska/open-bank-oss/commit/e7c2eb35a6f646c7cdb4007eade45f93ad29a195))

## [0.55.3](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.55.2...lending-service-v0.55.3) (2026-12-25)


### Bug Fixes

* **lending:** take the quote party from the verified customer scope ([#20266](https://github.com/JiRaska/open-bank-oss/issues/20266)) ([9351b26](https://github.com/JiRaska/open-bank-oss/commit/9351b26f7c46adfd597b23a143ed5c3e5eaf87f7))

## [0.55.2](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.55.1...lending-service-v0.55.2) (2026-12-23)


### Bug Fixes

* **engagement:** keep the arrears exclusion until every loan is cured ([#20216](https://github.com/JiRaska/open-bank-oss/issues/20216)) ([9883e69](https://github.com/JiRaska/open-bank-oss/commit/9883e69a0f7eb341a4a1f4f9384685ea766f5776))

## [0.55.1](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.55.0...lending-service-v0.55.1) (2026-12-18)


### Bug Fixes

* **interest:** propagate fatal close participation failures ([#19015](https://github.com/JiRaska/open-bank-oss/issues/19015)) ([57c7bf4](https://github.com/JiRaska/open-bank-oss/commit/57c7bf464a1a61fca9a94ecf7c728cf3f129e51a))
* **lending:** commit checker decision with outbox evidence ([#19152](https://github.com/JiRaska/open-bank-oss/issues/19152)) ([14180f4](https://github.com/JiRaska/open-bank-oss/commit/14180f44c8fb4c2eaeeee32c09744b5db3604e5a))
* **lending:** emit loan.stage_changed eventType and close trace and Pact evidence gaps ([#19034](https://github.com/JiRaska/open-bank-oss/issues/19034)) ([ca08969](https://github.com/JiRaska/open-bank-oss/commit/ca089694441c62b57a52c89030dfcd420dfa50be))
* **lending:** scope decline review idempotency to the applicant ([#19058](https://github.com/JiRaska/open-bank-oss/issues/19058)) ([5027f6b](https://github.com/JiRaska/open-bank-oss/commit/5027f6ba06b325a21acf9b3ea054e6cc81f38c40))

## [0.55.0](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.54.0...lending-service-v0.55.0) (2026-12-16)


### Features

* **agent:** add read-only credit officer copilot ([#19020](https://github.com/JiRaska/open-bank-oss/issues/19020)) ([788a16a](https://github.com/JiRaska/open-bank-oss/commit/788a16a3a3225781e50b11a2541886df29e6fb73))

## [0.54.0](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.53.0...lending-service-v0.54.0) (2026-12-08)


### Features

* **lending:** recover branch loan disbursement with verified ledger receipts ([#16594](https://github.com/JiRaska/open-bank-oss/issues/16594)) ([ee70e96](https://github.com/JiRaska/open-bank-oss/commit/ee70e960b7e69bfdebd8883fa8510c78fa1306bc))

## [0.53.0](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.52.0...lending-service-v0.53.0) (2026-11-22)


### Features

* **lending,product-catalog:** fence and recover branch loan commitments ([#16587](https://github.com/JiRaska/open-bank-oss/issues/16587)) ([504a164](https://github.com/JiRaska/open-bank-oss/commit/504a16408662f92403944fcc5015ffb5a07b18f2))

## [0.52.0](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.51.0...lending-service-v0.52.0) (2026-11-22)


### Features

* **lending,product-catalog:** recover FOS signing and disbursement ([#16539](https://github.com/JiRaska/open-bank-oss/issues/16539)) ([491fd26](https://github.com/JiRaska/open-bank-oss/commit/491fd26e456954b41a0959306b8bd031f35626d5))

## [0.51.0](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.50.0...lending-service-v0.51.0) (2026-11-22)


### Features

* **lending:** recover durable catalogue-backed signatures ([#16490](https://github.com/JiRaska/open-bank-oss/issues/16490)) ([a1b662e](https://github.com/JiRaska/open-bank-oss/commit/a1b662e07712b216c3145acd0a77e62f93b6c83a))

## [0.50.0](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.49.2...lending-service-v0.50.0) (2026-11-22)


### Features

* **lending:** enforce catalogue market scope at domestic application ([#16408](https://github.com/JiRaska/open-bank-oss/issues/16408)) ([8bc49c9](https://github.com/JiRaska/open-bank-oss/commit/8bc49c9dadafc7e859d4173f75914545d02331e0))

## [0.49.2](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.49.1...lending-service-v0.49.2) (2026-11-16)


### Bug Fixes

* **lending,notification,pension-fund:** reload outbound mTLS client certificates ([#16415](https://github.com/JiRaska/open-bank-oss/issues/16415)) ([6ca4700](https://github.com/JiRaska/open-bank-oss/commit/6ca470012614bd5b0d4f5497352088d25655464a))

## [0.49.1](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.49.0...lending-service-v0.49.1) (2026-11-13)


### Bug Fixes

* **lending:** require completed borrower credit for cash evidence ([#15730](https://github.com/JiRaska/open-bank-oss/issues/15730)) ([5bc2f06](https://github.com/JiRaska/open-bank-oss/commit/5bc2f06d4a62063199de0654551e5aaf55d62836))

## [0.49.0](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.48.0...lending-service-v0.49.0) (2026-11-13)


### Features

* **lending:** retain the recorded loan signature time ([#15693](https://github.com/JiRaska/open-bank-oss/issues/15693)) ([8aabf3b](https://github.com/JiRaska/open-bank-oss/commit/8aabf3b723ce354d8e3ebeb9d6ac3d17e88babc7))

## [0.48.0](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.47.0...lending-service-v0.48.0) (2026-11-13)


### Features

* **lending:** let staff confirm or overturn a requested decline review ([#15801](https://github.com/JiRaska/open-bank-oss/issues/15801)) ([8f83583](https://github.com/JiRaska/open-bank-oss/commit/8f83583f764fc5e982c23c2f578f2d201a055864))

## [0.47.0](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.46.0...lending-service-v0.47.0) (2026-11-12)


### Features

* **lending:** let a customer request human review of an engine decline ([#15786](https://github.com/JiRaska/open-bank-oss/issues/15786)) ([22e6a4e](https://github.com/JiRaska/open-bank-oss/commit/22e6a4ef36d5bab2f896902fc2253c3f401efbcb))

## [0.46.0](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.45.0...lending-service-v0.46.0) (2026-11-12)


### Features

* **lending,anacredit:** retain dated loan exposure lifecycle facts ([#15658](https://github.com/JiRaska/open-bank-oss/issues/15658)) ([2cd9dec](https://github.com/JiRaska/open-bank-oss/commit/2cd9decb7442f0d3c9fb3987f43bf4fe90ab6c1e))

## [0.45.0](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.44.4...lending-service-v0.45.0) (2026-11-09)


### Features

* **lending:** deliver lending, billing and treasury close evidence ([#14181](https://github.com/JiRaska/open-bank-oss/issues/14181)) ([458d4dd](https://github.com/JiRaska/open-bank-oss/commit/458d4dd972dfe37baf3f4da4fed608a8924fa3a1))

## [0.44.4](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.44.3...lending-service-v0.44.4) (2026-11-06)


### Bug Fixes

* **lending:** read the product catalog as openbank-lending, not the shared client ([#14828](https://github.com/JiRaska/open-bank-oss/issues/14828)) ([975d9d6](https://github.com/JiRaska/open-bank-oss/commit/975d9d693377b657e1dfdb90e453ace8c8fb570c))

## [0.44.3](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.44.2...lending-service-v0.44.3) (2026-11-02)


### Bug Fixes

* **lending:** align outbox id default with the pooled sequence; origination journey E2E ([#14551](https://github.com/JiRaska/open-bank-oss/issues/14551)) ([3f72999](https://github.com/JiRaska/open-bank-oss/commit/3f7299937869f150c26c3d28ab3508c9d88ac451)), closes [#14366](https://github.com/JiRaska/open-bank-oss/issues/14366)

## [0.44.2](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.44.1...lending-service-v0.44.2) (2026-10-30)


### Bug Fixes

* **lending:** align response Money schemas with the shipped wire shape ([#14265](https://github.com/JiRaska/open-bank-oss/issues/14265)) ([3ce683e](https://github.com/JiRaska/open-bank-oss/commit/3ce683e74337bc1ec5de8db195cfb5310987ea1d))

## [0.44.1](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.44.0...lending-service-v0.44.1) (2026-10-28)


### Performance

* **lending:** shorten replica convergence test startup wait ([#13038](https://github.com/JiRaska/open-bank-oss/issues/13038)) ([8e77235](https://github.com/JiRaska/open-bank-oss/commit/8e772356e6976b53fcecdbaca2ddbfc9d53a6c79))

## [0.44.0](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.43.2...lending-service-v0.44.0) (2026-10-26)


### Features

* **lending:** day-close participant — report accrual and provisioning per accounting day (ADR-0342) ([#13708](https://github.com/JiRaska/open-bank-oss/issues/13708)) ([bde7d38](https://github.com/JiRaska/open-bank-oss/commit/bde7d3842a8e2272b0d2ce15ea726b7927a5645b))

## [0.43.2](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.43.1...lending-service-v0.43.2) (2026-10-21)


### Bug Fixes

* **customer-edge:** prefix unprefixed metrics with openbank. and gate new ones ([#13193](https://github.com/JiRaska/open-bank-oss/issues/13193)) ([ca69f24](https://github.com/JiRaska/open-bank-oss/commit/ca69f2451fee91827db7fb179bde3b4244b0455c))

## [0.43.1](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.43.0...lending-service-v0.43.1) (2026-10-16)


### Bug Fixes

* **lending:** record provisioning-cycle attempts across restart and rollover ([#12315](https://github.com/JiRaska/open-bank-oss/issues/12315)) ([8fb8d99](https://github.com/JiRaska/open-bank-oss/commit/8fb8d994ae9d8987ca3750e1a6d1d15c5dec25b0))

## [0.43.0](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.42.0...lending-service-v0.43.0) (2026-10-16)


### Features

* **approval:** ADR-0227 D1 canonical ApprovalItem + D3 inbox amount/risk/age filters ([#12768](https://github.com/JiRaska/open-bank-oss/issues/12768)) ([5cc84e1](https://github.com/JiRaska/open-bank-oss/commit/5cc84e195a86d8453e3af84d73d70329940cd006))

## [0.42.0](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.41.2...lending-service-v0.42.0) (2026-10-16)


### Features

* **lending:** ADR-0211 explicit origination commands, KYC/four-eyes timer branches, jqwik property tests ([#12769](https://github.com/JiRaska/open-bank-oss/issues/12769)) ([c319e97](https://github.com/JiRaska/open-bank-oss/commit/c319e970d2b70307bace6402e371f94b82b610a0))

## [0.41.2](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.41.1...lending-service-v0.41.2) (2026-10-14)


### Bug Fixes

* audit follow-ups 4-12 — live rules.yaml reads, timeout/pool gates, ADR staleness gate, coverage floors ([#12773](https://github.com/JiRaska/open-bank-oss/issues/12773)) ([09377e6](https://github.com/JiRaska/open-bank-oss/commit/09377e6fe51a06df94b5ad8040c5cc1478c3d416))

## [0.41.1](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.41.0...lending-service-v0.41.1) (2026-10-14)


### Security

* **libs-runtime:** send OPA a verified service_account flag (phase 1 of 2) ([#12538](https://github.com/JiRaska/open-bank-oss/issues/12538)) ([3a8493a](https://github.com/JiRaska/open-bank-oss/commit/3a8493a7d8640b0baf252a879c1a908bd19587e2))

## [0.41.0](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.40.3...lending-service-v0.41.0) (2026-10-13)


### Features

* **lending:** read the loan evidence bundle from the audit chain and let lending_outbox purge ([#11962](https://github.com/JiRaska/open-bank-oss/issues/11962)) ([08bf6d9](https://github.com/JiRaska/open-bank-oss/commit/08bf6d910755fc16f9d3b8ce8e02eb39b6805d7f))

## [0.40.3](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.40.2...lending-service-v0.40.3) (2026-10-13)


### Security

* **lending:** authenticate the API by bearer only on the mTLS listener ([#12532](https://github.com/JiRaska/open-bank-oss/issues/12532)) ([a489ca6](https://github.com/JiRaska/open-bank-oss/commit/a489ca6571c59ea468baf6048c8c1097a38f662d))

## [0.40.2](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.40.1...lending-service-v0.40.2) (2026-10-07)


### Bug Fixes

* **approval:** preserve verified maker actor kind ([#12159](https://github.com/JiRaska/open-bank-oss/issues/12159)) ([74cba34](https://github.com/JiRaska/open-bank-oss/commit/74cba348b75c0b318902c033bf81356ddba32393))

## [0.40.1](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.40.0...lending-service-v0.40.1) (2026-10-04)


### Bug Fixes

* **lending:** require a decision to leave the four-eyes state ([#12081](https://github.com/JiRaska/open-bank-oss/issues/12081)) ([9ea7d14](https://github.com/JiRaska/open-bank-oss/commit/9ea7d1494450d9a1522bfbce9c6da65dc0e35c8f))

## [0.40.0](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.39.3...lending-service-v0.40.0) (2026-10-02)


### Features

* **context:** investigate authority, AML, complaints and incident scope ([#11734](https://github.com/JiRaska/open-bank-oss/issues/11734)) ([ac9d433](https://github.com/JiRaska/open-bank-oss/commit/ac9d4335af112e9154d52340225ffacd89bfb813))
* **lending,risk-engine,admin-ui:** immutable human loan contract number ([#11722](https://github.com/JiRaska/open-bank-oss/issues/11722)) ([f19ab46](https://github.com/JiRaska/open-bank-oss/commit/f19ab4629b01673c29c8d4c1f1f8b01a6db89915))


### Bug Fixes

* **lending:** book a disbursement's local writes in one transaction ([#11631](https://github.com/JiRaska/open-bank-oss/issues/11631)) ([c45be81](https://github.com/JiRaska/open-bank-oss/commit/c45be811eaadd328ec1389af4c5c54d2c6445649)), closes [#11626](https://github.com/JiRaska/open-bank-oss/issues/11626)
* **lending:** verify provisioning coverage without truncating the cycle ([#9903](https://github.com/JiRaska/open-bank-oss/issues/9903)) ([8bdfc4f](https://github.com/JiRaska/open-bank-oss/commit/8bdfc4fe690543498d88ea7c7a6b68d9fa2e38f1))
* **libs:** bound amount magnitude and canonicalise Money scale and JSON form ([#11642](https://github.com/JiRaska/open-bank-oss/issues/11642)) ([66ba1af](https://github.com/JiRaska/open-bank-oss/commit/66ba1af4b1176f5bfc2675d0bddd509fb16a9f63))

## [0.39.3](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.39.2...lending-service-v0.39.3) (2026-09-30)


### Bug Fixes

* **lending:** book the backfill void's mirrors as reversals the ledger accepts ([#11582](https://github.com/JiRaska/open-bank-oss/issues/11582)) ([b4787fd](https://github.com/JiRaska/open-bank-oss/commit/b4787fdfc71de5ea596854253456e9f3005f772e)), closes [#11487](https://github.com/JiRaska/open-bank-oss/issues/11487)

## [0.39.2](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.39.1...lending-service-v0.39.2) (2026-09-29)


### Bug Fixes

* **lending:** debit the borrower's account when a repayment is recorded ([#11505](https://github.com/JiRaska/open-bank-oss/issues/11505)) ([d990f8c](https://github.com/JiRaska/open-bank-oss/commit/d990f8ce37c6d6963b9d33c592c5c42de2656b37))

## [0.39.1](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.39.0...lending-service-v0.39.1) (2026-09-29)


### Bug Fixes

* **admin-ui:** restore trustworthy Test Intelligence evidence ([#10276](https://github.com/JiRaska/open-bank-oss/issues/10276)) ([2c05c91](https://github.com/JiRaska/open-bank-oss/commit/2c05c9161431f3122001c701f24650333ceb4456))

## [0.39.0](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.38.0...lending-service-v0.39.0) (2026-09-28)


### Features

* **lending:** bind Idempotency-Key to a request fingerprint ([#10958](https://github.com/JiRaska/open-bank-oss/issues/10958)) ([4d0ba3d](https://github.com/JiRaska/open-bank-oss/commit/4d0ba3d4ef50bc0f4ec24f89363999611eb8f081))

## [0.38.0](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.37.1...lending-service-v0.38.0) (2026-09-26)


### Features

* **lending:** four-eyes void of an executed backfill's synthetic loans ([#10972](https://github.com/JiRaska/open-bank-oss/issues/10972)) ([30e2049](https://github.com/JiRaska/open-bank-oss/commit/30e2049acc41af80bb3aa6857cb212b8f3f97490))


### Security

* **fleet:** scope OIDC TLS verification=none to %dev in 23 money-path services ([#10869](https://github.com/JiRaska/open-bank-oss/issues/10869)) ([5bfbdb1](https://github.com/JiRaska/open-bank-oss/commit/5bfbdb1f53fdc9a72b2e2812548537d5840fbe68))

## [0.37.1](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.37.0...lending-service-v0.37.1) (2026-09-26)


### Bug Fixes

* **lending:** stop counting idempotent replays as posted in the ledger backfill ([#10938](https://github.com/JiRaska/open-bank-oss/issues/10938)) ([a28de17](https://github.com/JiRaska/open-bank-oss/commit/a28de17cd76c5203622236b02b2bb005c840f098))

## [0.37.0](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.36.0...lending-service-v0.37.0) (2026-09-25)


### Features

* **admin-ui:** balance sheet & risk workspace, with the four-eyes ledger backfill ([#10618](https://github.com/JiRaska/open-bank-oss/issues/10618)) ([#10842](https://github.com/JiRaska/open-bank-oss/issues/10842)) ([5499e3a](https://github.com/JiRaska/open-bank-oss/commit/5499e3a11cd22f7b0c0e00b987b7622c935ffb7f))

## [0.36.0](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.35.2...lending-service-v0.36.0) (2026-09-25)


### Features

* **infra:** risk, finance and treasury department roles ([#10618](https://github.com/JiRaska/open-bank-oss/issues/10618)) ([#10833](https://github.com/JiRaska/open-bank-oss/issues/10833)) ([43a94a2](https://github.com/JiRaska/open-bank-oss/commit/43a94a2cfb0267d53c7573a33b592df9b474d77c))

## [0.35.2](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.35.1...lending-service-v0.35.2) (2026-09-24)


### Bug Fixes

* **lending:** four-eyes ledger backfill for the 44 loans that never posted ([#10746](https://github.com/JiRaska/open-bank-oss/issues/10746)) ([#10765](https://github.com/JiRaska/open-bank-oss/issues/10765)) ([c86b350](https://github.com/JiRaska/open-bank-oss/commit/c86b350bf0531f429722988b93946307b1572512))

## [0.35.1](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.35.0...lending-service-v0.35.1) (2026-09-24)


### Security

* **lending:** open the east-west mTLS listener on 8443 ([#10732](https://github.com/JiRaska/open-bank-oss/issues/10732)) ([2741836](https://github.com/JiRaska/open-bank-oss/commit/274183675bf72f837a3df13e66b5739f4a632935)), closes [#10618](https://github.com/JiRaska/open-bank-oss/issues/10618)

## [0.35.0](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.34.0...lending-service-v0.35.0) (2026-09-24)


### Features

* **risk-engine:** loans as contract-level instruments, with a read-only lending loan book (ADR-0314 D4) ([#10729](https://github.com/JiRaska/open-bank-oss/issues/10729)) ([5cee641](https://github.com/JiRaska/open-bank-oss/commit/5cee641635fcbd0d3cd1a8bada5021bdbcd60859))

## [0.34.0](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.33.9...lending-service-v0.34.0) (2026-09-24)


### Features

* **lending:** record fixed or floating rate terms on loans ([#10693](https://github.com/JiRaska/open-bank-oss/issues/10693)) ([bd41c32](https://github.com/JiRaska/open-bank-oss/commit/bd41c3206138ecbc1255732736e818450e12ad08)), closes [#10618](https://github.com/JiRaska/open-bank-oss/issues/10618)

## [0.33.9](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.33.8...lending-service-v0.33.9) (2026-09-23)


### Security

* **card-issuance:** named machine callers for the RBAC-only reads ([#10486](https://github.com/JiRaska/open-bank-oss/issues/10486) batch 6) ([#10550](https://github.com/JiRaska/open-bank-oss/issues/10550)) ([3b97193](https://github.com/JiRaska/open-bank-oss/commit/3b9719319a1363979555ffb110e1517b14a8ee42))

## [0.33.8](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.33.7...lending-service-v0.33.8) (2026-09-23)


### Security

* **fx:** admit ROLE_API on machine-read endpoints and add the final-step runbook ([#10486](https://github.com/JiRaska/open-bank-oss/issues/10486) batch 4) ([#10544](https://github.com/JiRaska/open-bank-oss/issues/10544)) ([3fb9575](https://github.com/JiRaska/open-bank-oss/commit/3fb9575e6c68d7a7670f2ead8a6b6909f1cffe54))

## [0.33.7](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.33.6...lending-service-v0.33.7) (2026-09-23)


### Security

* **account:** own M2M identities for the account and transaction reads ([#10486](https://github.com/JiRaska/open-bank-oss/issues/10486) batch 5) ([#10549](https://github.com/JiRaska/open-bank-oss/issues/10549)) ([f1fe313](https://github.com/JiRaska/open-bank-oss/commit/f1fe313996eeecb9a83ae2a6405c340dcadeeaaa))

## [0.33.6](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.33.5...lending-service-v0.33.6) (2026-09-21)


### Security

* **transaction:** own M2M identities for six money-path writers ([#10486](https://github.com/JiRaska/open-bank-oss/issues/10486) batch 1) ([#10513](https://github.com/JiRaska/open-bank-oss/issues/10513)) ([5d5a109](https://github.com/JiRaska/open-bank-oss/commit/5d5a109bdcd8e4d2b9dc73ff161dd6638ff5aaa5))

## [0.33.5](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.33.4...lending-service-v0.33.5) (2026-09-20)


### Bug Fixes

* **consent:** add an mTLS listener and point lending + copilot at it ([#10400](https://github.com/JiRaska/open-bank-oss/issues/10400)) ([4de039d](https://github.com/JiRaska/open-bank-oss/commit/4de039d0fdb285b79df402ec3e68aa71b5524112))

## [0.33.4](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.33.3...lending-service-v0.33.4) (2026-09-17)


### Bug Fixes

* **lending:** inject demonstration risk flag into CDI adapter ([#10170](https://github.com/JiRaska/open-bank-oss/issues/10170)) ([de1c479](https://github.com/JiRaska/open-bank-oss/commit/de1c479b6869adfa893e2052938d7c8af4f58e47)), closes [#9464](https://github.com/JiRaska/open-bank-oss/issues/9464)

## [0.33.3](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.33.2...lending-service-v0.33.3) (2026-09-16)


### Bug Fixes

* **lending:** bind risk model environment flag ([#10125](https://github.com/JiRaska/open-bank-oss/issues/10125)) ([7dd034b](https://github.com/JiRaska/open-bank-oss/commit/7dd034b322e48d44c4a8f88f18bc2a969f326c68)), closes [#9464](https://github.com/JiRaska/open-bank-oss/issues/9464)

## [0.33.2](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.33.1...lending-service-v0.33.2) (2026-09-16)


### Bug Fixes

* **lending:** bind pessimistic loan lock ([#10117](https://github.com/JiRaska/open-bank-oss/issues/10117)) ([57bd6de](https://github.com/JiRaska/open-bank-oss/commit/57bd6de40095c9fdb6038e7ff7c860af14e569a4)), closes [#9464](https://github.com/JiRaska/open-bank-oss/issues/9464)
* **lending:** preserve credit risk evidence and reconcile allowances ([#9466](https://github.com/JiRaska/open-bank-oss/issues/9466)) ([1f8b96c](https://github.com/JiRaska/open-bank-oss/commit/1f8b96c7d7f00c3900392dd080b1c9d34e886179)), closes [#9464](https://github.com/JiRaska/open-bank-oss/issues/9464)

## [0.33.1](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.33.0...lending-service-v0.33.1) (2026-09-13)


### Bug Fixes

* **lending:** replay-safe applications/collateral/compliance proposals + ADR-0297 ([#8351](https://github.com/JiRaska/open-bank-oss/issues/8351)) ([#9077](https://github.com/JiRaska/open-bank-oss/issues/9077)) ([4219b4e](https://github.com/JiRaska/open-bank-oss/commit/4219b4e1b407293e2afe262e1177b2b8a4395fa8))
* **pid:** publish the request schemas the resources actually parse (14 services, 100 findings → 0) ([#8838](https://github.com/JiRaska/open-bank-oss/issues/8838)) ([9720f8f](https://github.com/JiRaska/open-bank-oss/commit/9720f8fb1763ce9706a0a72b1968e70d0ed9d00c))

## [0.33.0](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.32.2...lending-service-v0.33.0) (2026-09-08)


### Features

* **lending:** credit-risk & decisioning console — and the engine evidence that was never persisted ([#8898](https://github.com/JiRaska/open-bank-oss/issues/8898)) ([e8a085f](https://github.com/JiRaska/open-bank-oss/commit/e8a085f4bac736226e408b5febd6e2d28bfedf79))
* **lending:** expose the credit-offer eligibility decision to push surfaces ([#8918](https://github.com/JiRaska/open-bank-oss/issues/8918)) ([#8956](https://github.com/JiRaska/open-bank-oss/issues/8956)) ([b79e499](https://github.com/JiRaska/open-bank-oss/commit/b79e49901af64f98648254b2ad255ea88d6dce8b))
* **lending:** version IFRS 9 risk parameters end-to-end with calibration replay ([#8681](https://github.com/JiRaska/open-bank-oss/issues/8681)) ([76b5ff0](https://github.com/JiRaska/open-bank-oss/commit/76b5ff01d6e01a4553b92f29010a9dc8146cdc3e))


### Bug Fixes

* **lending:** add sourceService to loan.withdrawn and loan.accelerated ([#5894](https://github.com/JiRaska/open-bank-oss/issues/5894)) ([a54c9f6](https://github.com/JiRaska/open-bank-oss/commit/a54c9f6042f713b43f30fa1798c4c482fdee3671)), closes [#5256](https://github.com/JiRaska/open-bank-oss/issues/5256)
* **lending:** correct the 44 epoch-stamped outbox rows and guard the column ([#9079](https://github.com/JiRaska/open-bank-oss/issues/9079)) ([c0678e8](https://github.com/JiRaska/open-bank-oss/commit/c0678e899a5fcfa0bf551cd4a637c9fd20300424)), closes [#9003](https://github.com/JiRaska/open-bank-oss/issues/9003)
* **lending:** every event settles its own aggregate identity, and four gain partyId ([#8928](https://github.com/JiRaska/open-bank-oss/issues/8928)) ([222e332](https://github.com/JiRaska/open-bank-oss/commit/222e3325ec8cb6d0b43d87d6806f5a8d4102732a)), closes [#8893](https://github.com/JiRaska/open-bank-oss/issues/8893)
* **lending:** order pending pack proposals by the entity property, not the column ([#5948](https://github.com/JiRaska/open-bank-oss/issues/5948)) ([e1d9906](https://github.com/JiRaska/open-bank-oss/commit/e1d9906c2117afc64420b5e03c58578e9f92b7cf))

## [0.32.2](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.32.1...lending-service-v0.32.2) (2026-09-03)


### Bug Fixes

* **lending:** rename worker switch to openbank.lending.worker.enabled ([#8374](https://github.com/JiRaska/open-bank-oss/issues/8374)) ([1bd8471](https://github.com/JiRaska/open-bank-oss/commit/1bd84712836abf92ba0d73e41f3fab163028a690))

## [0.32.1](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.32.0...lending-service-v0.32.1) (2026-09-01)


### Bug Fixes

* **lending:** distinguish an unconfigured court register from a clear one ([#7595](https://github.com/JiRaska/open-bank-oss/issues/7595)) ([3144e07](https://github.com/JiRaska/open-bank-oss/commit/3144e073e9dc5391190861402c8944257a9a9ae7))

## [0.32.0](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.31.0...lending-service-v0.32.0) (2026-08-27)


### Features

* **lending:** ADR-0269 platform — quotes, credit profile, AI levels, consent surface, financial health, funnel ([#6235](https://github.com/JiRaska/open-bank-oss/issues/6235)) ([3b62a4a](https://github.com/JiRaska/open-bank-oss/commit/3b62a4a5d42a80d0726c8018ca1af58599fb371b))

## [0.31.0](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.30.0...lending-service-v0.31.0) (2026-08-26)


### Features

* **admin-ui:** enrich operator cockpit ([#5905](https://github.com/JiRaska/open-bank-oss/issues/5905)) ([9a2207a](https://github.com/JiRaska/open-bank-oss/commit/9a2207aa5e66797f7f33789df2846da049113a9d))

## [0.30.0](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.29.0...lending-service-v0.30.0) (2026-08-24)


### Features

* **libs:** persist synthetic outbox taint ([#6731](https://github.com/JiRaska/open-bank-oss/issues/6731)) ([f8d165d](https://github.com/JiRaska/open-bank-oss/commit/f8d165dd695cc63ad0181ac97f4303b26c4ded18))

## [0.29.0](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.28.0...lending-service-v0.29.0) (2026-08-24)


### Features

* **testing:** enforce synthetic taint REST boundaries ([#6724](https://github.com/JiRaska/open-bank-oss/issues/6724)) ([569c856](https://github.com/JiRaska/open-bank-oss/commit/569c85624aa3d6f1933865ae7ebcb69589d7d60d))

## [0.28.0](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.27.0...lending-service-v0.28.0) (2026-08-22)


### Features

* **lending:** ADR-0269 slice 1 — one credit journey, three product shapes, customer-readable projection ([#6230](https://github.com/JiRaska/open-bank-oss/issues/6230)) ([a969810](https://github.com/JiRaska/open-bank-oss/commit/a969810df5541832f63580dfa828efaec81a3ba4))

## [0.27.0](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.26.1...lending-service-v0.27.0) (2026-08-21)


### Features

* **lending:** ADR-0269 slice 0 — credit-offer consent and the distress suppression floor ([#6226](https://github.com/JiRaska/open-bank-oss/issues/6226)) ([bf87d31](https://github.com/JiRaska/open-bank-oss/commit/bf87d314745d72eae965a256e6f68f34e8bf01b2))

## [0.26.1](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.26.0...lending-service-v0.26.1) (2026-08-21)


### Bug Fixes

* **lending:** bind the real GL-posting and credit adapters, and refuse to boot when they are not ([#6081](https://github.com/JiRaska/open-bank-oss/issues/6081)) ([2875938](https://github.com/JiRaska/open-bank-oss/commit/2875938dc5e50a872fd60a952bdf0439ec198ac0))

## [0.26.0](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.25.0...lending-service-v0.26.0) (2026-08-20)


### Features

* **product-catalog:** govern downstream product terms ([#5841](https://github.com/JiRaska/open-bank-oss/issues/5841)) ([932d639](https://github.com/JiRaska/open-bank-oss/commit/932d63921fb3b8a8c63741deaeb4214a6e8fa142))

## [0.25.0](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.24.5...lending-service-v0.25.0) (2026-08-18)


### Features

* **ci:** isolate provider-pact verification from main-push build (ADR-0250 Phase 2) ([#5462](https://github.com/JiRaska/open-bank-oss/issues/5462)) ([deca231](https://github.com/JiRaska/open-bank-oss/commit/deca23153b0785265e421fa3c86bde64bf80f222))


### Bug Fixes

* **lending:** add sourceService to remaining event types for audit attribution ([#5399](https://github.com/JiRaska/open-bank-oss/issues/5399)) ([1de3bff](https://github.com/JiRaska/open-bank-oss/commit/1de3bffdbacc242e13cf5635a2637995a822584a)), closes [#5256](https://github.com/JiRaska/open-bank-oss/issues/5256)
* **libs-runtime:** switch AbstractOutboxDispatcher.metrics to constructor injection ([#5199](https://github.com/JiRaska/open-bank-oss/issues/5199)) ([1d07563](https://github.com/JiRaska/open-bank-oss/commit/1d075635ef70004e8b9b50475cd97aa31c9beafd)), closes [#5128](https://github.com/JiRaska/open-bank-oss/issues/5128)

## [0.24.5](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.24.4...lending-service-v0.24.5) (2026-08-17)


### Bug Fixes

* **lending:** actually pay the borrower on disbursement ([#3931](https://github.com/JiRaska/open-bank-oss/issues/3931)) ([#5231](https://github.com/JiRaska/open-bank-oss/issues/5231)) ([0d664f0](https://github.com/JiRaska/open-bank-oss/commit/0d664f078df84a07be659ea50659bc68b340c51f))

## [0.24.4](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.24.3...lending-service-v0.24.4) (2026-08-17)


### Bug Fixes

* **libs-domain:** read markFailed's persisted status instead of predicting it ([#5203](https://github.com/JiRaska/open-bank-oss/issues/5203)) ([14fae69](https://github.com/JiRaska/open-bank-oss/commit/14fae6995e78bfa47f18aba75a6da056b2f62a7a)), closes [#5128](https://github.com/JiRaska/open-bank-oss/issues/5128)

## [0.24.3](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.24.2...lending-service-v0.24.3) (2026-08-13)


### Bug Fixes

* **lending:** converge the compliance-pack registry across replicas ([#3644](https://github.com/JiRaska/open-bank-oss/issues/3644)) ([9e8fa86](https://github.com/JiRaska/open-bank-oss/commit/9e8fa8683f4d24311bd8e744084daffb952755df))

## [0.24.2](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.24.1...lending-service-v0.24.2) (2026-08-10)


### Bug Fixes

* **lending:** stamp business event time on the money-path audit producers ([#4412](https://github.com/JiRaska/open-bank-oss/issues/4412)) ([6e43ccc](https://github.com/JiRaska/open-bank-oss/commit/6e43ccc78ac8cd4f4a8af63743f6a530056a7510)), closes [#3914](https://github.com/JiRaska/open-bank-oss/issues/3914)

## [0.24.1](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.24.0...lending-service-v0.24.1) (2026-08-09)


### Bug Fixes

* **lending:** make origination state transitions atomic ([#3876](https://github.com/JiRaska/open-bank-oss/issues/3876)) ([cff2570](https://github.com/JiRaska/open-bank-oss/commit/cff2570e52c5d5281005c73f752f6a2f39162aef)), closes [#3850](https://github.com/JiRaska/open-bank-oss/issues/3850)

## [0.24.0](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.23.1...lending-service-v0.24.0) (2026-08-08)


### Features

* **engagement:** materialise ARREARS + ERASURE_REQUESTED for the D3.5 targeting exclusion ([#4106](https://github.com/JiRaska/open-bank-oss/issues/4106)) ([fb5c455](https://github.com/JiRaska/open-bank-oss/commit/fb5c455bc69fc5749c05c2798d7bcf9358a1b7fd))

## [0.23.1](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.23.0...lending-service-v0.23.1) (2026-08-07)


### Bug Fixes

* **lending:** make the compliance-pack four-eyes decision atomic ([#3837](https://github.com/JiRaska/open-bank-oss/issues/3837)) ([51b07b0](https://github.com/JiRaska/open-bank-oss/commit/51b07b08230194ee4524659c4c423a7351bd2648))

## [0.23.0](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.22.2...lending-service-v0.23.0) (2026-08-07)


### Features

* **lending:** register workflow liveness on the accrual and provisioning schedulers (ADR-0237) ([#3647](https://github.com/JiRaska/open-bank-oss/issues/3647)) ([ed03676](https://github.com/JiRaska/open-bank-oss/commit/ed036760800efdd5db8ee444989aaa547dd23d98)), closes [#3345](https://github.com/JiRaska/open-bank-oss/issues/3345)

## [0.22.2](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.22.1...lending-service-v0.22.2) (2026-08-03)


### Bug Fixes

* **lending:** customer intake was never on — @ConfigProperty ignored on 93 constructor params fleet-wide ([#3534](https://github.com/JiRaska/open-bank-oss/issues/3534)) ([e5796ea](https://github.com/JiRaska/open-bank-oss/commit/e5796ea72496b170f302958fb6e5ca6ef8553367))

## [0.22.1](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.22.0...lending-service-v0.22.1) (2026-08-02)


### Bug Fixes

* **lending:** compliance-pack activation never worked — three defects behind one 403 ([#3448](https://github.com/JiRaska/open-bank-oss/issues/3448)) ([ffabe8b](https://github.com/JiRaska/open-bank-oss/commit/ffabe8b65c697e8866ebbfa5ba907b0a103803be))

## [0.22.0](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.21.0...lending-service-v0.22.0) (2026-08-02)


### Features

* **lending:** per-state and per-status totals for the whole book ([#3309](https://github.com/JiRaska/open-bank-oss/issues/3309)) ([c50795a](https://github.com/JiRaska/open-bank-oss/commit/c50795a62be54ceac6ed375a5d62b559d10928ac))

## [0.21.0](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.20.3...lending-service-v0.21.0) (2026-08-02)


### Features

* **lending:** customer self-service loan application intake (ADR-0211) ([#3197](https://github.com/JiRaska/open-bank-oss/issues/3197)) ([3848b5c](https://github.com/JiRaska/open-bank-oss/commit/3848b5c25ab638765c355414fd04c773997d43c5))

## [0.20.3](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.20.2...lending-service-v0.20.3) (2026-08-02)


### Bug Fixes

* **lending,domestic:** align the entities with the DDL their own migrations create ([#3211](https://github.com/JiRaska/open-bank-oss/issues/3211)) ([0fbd745](https://github.com/JiRaska/open-bank-oss/commit/0fbd74595bd7b1401de5e67838b3cb0e7eed0722))

## [0.20.2](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.20.1...lending-service-v0.20.2) (2026-08-01)


### Bug Fixes

* **lending:** document the fail-closed input contract of the decision evaluation ([#3168](https://github.com/JiRaska/open-bank-oss/issues/3168)) ([9052f5f](https://github.com/JiRaska/open-bank-oss/commit/9052f5f17477d72da595660a25cfa569a5c69b95))

## [0.20.1](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.20.0...lending-service-v0.20.1) (2026-08-01)


### Bug Fixes

* **approvals:** a null JSON body on the four-eyes decide endpoint returned 500 ([#3029](https://github.com/JiRaska/open-bank-oss/issues/3029)) ([#3032](https://github.com/JiRaska/open-bank-oss/issues/3032)) ([36ff2ac](https://github.com/JiRaska/open-bank-oss/commit/36ff2ac571df954a408f80fa7d661967953d6144))

## [0.20.0](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.19.0...lending-service-v0.20.0) (2026-07-31)


### Features

* **lending:** deterministic decision engine wired into ASSESSMENT (ADR-0213) ([fa61b32](https://github.com/JiRaska/open-bank-oss/commit/fa61b32cfa78058b5fc3d94ddcf25403830d4338))

## [0.19.0](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.18.0...lending-service-v0.19.0) (2026-07-31)


### Features

* **lending:** termination and early-exit lifecycle (ADR-0215) ([816a409](https://github.com/JiRaska/open-bank-oss/commit/816a409f8f5c33bdeaa3bbc529dc826196ffabcd))

## [0.18.0](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.17.0...lending-service-v0.18.0) (2026-07-31)


### Features

* **lending:** credit evidence emission into the audit chain (ADR-0214) ([2759397](https://github.com/JiRaska/open-bank-oss/commit/2759397b629f42f9893f2d44724d488cfd34456a))

## [0.17.0](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.16.0...lending-service-v0.17.0) (2026-07-31)


### Features

* **lending:** Temporal durable origination timers (ADR-0211 D2) ([35980f4](https://github.com/JiRaska/open-bank-oss/commit/35980f429cee132664eec58fa0ecf1354ebb2134))

## [0.16.0](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.15.0...lending-service-v0.16.0) (2026-07-31)


### Features

* **lending:** canonical origination graph wired into apply/decide/disburse (ADR-0211) ([2b6cf67](https://github.com/JiRaska/open-bank-oss/commit/2b6cf676e25a75bfec3b0e82cfb6fcf0db013c2d))

## [0.15.0](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.14.0...lending-service-v0.15.0) (2026-07-31)


### Features

* **lending:** CZ reference compliance pack + activation runbook (ADR-0212 bootstrap) ([86d07e6](https://github.com/JiRaska/open-bank-oss/commit/86d07e688e965e87b8d910d8db5d3c1f30a61c72))

## [0.14.0](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.13.0...lending-service-v0.14.0) (2026-07-31)


### Features

* **lending:** compliance pack four-eyes activation + fail-closed origination guard (ADR-0212) ([d97b3c5](https://github.com/JiRaska/open-bank-oss/commit/d97b3c57a2376ceb5c1c5009fe49854b086722e5))

## [0.13.0](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.12.0...lending-service-v0.13.0) (2026-07-31)


### Features

* **lending:** backoffice read queues — recent applications + active loans (ADR-0230 D1) ([#2793](https://github.com/JiRaska/open-bank-oss/issues/2793)) ([0544f37](https://github.com/JiRaska/open-bank-oss/commit/0544f3770312d222fee32594a61dc7e0661db9b1))

## [0.12.0](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.11.5...lending-service-v0.12.0) (2026-07-31)


### Features

* **lending:** pending-approvals list endpoint — first inbox federation source (ADR-0227 D2) ([#2791](https://github.com/JiRaska/open-bank-oss/issues/2791)) ([36e5d3a](https://github.com/JiRaska/open-bank-oss/commit/36e5d3a8ab97eb5db81c1e840f5df67bb77c53d0))

## [0.11.5](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.11.4...lending-service-v0.11.5) (2026-07-23)


### Bug Fixes

* **lending:** select GL accounts by loan currency, seed EUR/USD/GBP ([#1275](https://github.com/JiRaska/open-bank-oss/issues/1275)) ([#1898](https://github.com/JiRaska/open-bank-oss/issues/1898)) ([768a6f7](https://github.com/JiRaska/open-bank-oss/commit/768a6f736ff578b90196628e300205fa4d8982ce))

## [0.11.4](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.11.3...lending-service-v0.11.4) (2026-07-19)


### Bug Fixes

* **lending:** point funding-clearing at the account ledger actually seeded ([#1731](https://github.com/JiRaska/open-bank-oss/issues/1731)) ([a5f6acc](https://github.com/JiRaska/open-bank-oss/commit/a5f6acc8a051462aeaa03067625f799aa039ecab)), closes [#1720](https://github.com/JiRaska/open-bank-oss/issues/1720)

## [0.11.3](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.11.2...lending-service-v0.11.3) (2026-07-19)


### Bug Fixes

* **lending:** let the customer-edge read a customer's own loans ([#1694](https://github.com/JiRaska/open-bank-oss/issues/1694)) ([3add309](https://github.com/JiRaska/open-bank-oss/commit/3add309f2092bce6c158467fd5909c19fff0ed4b))

## [0.11.2](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.11.1...lending-service-v0.11.2) (2026-07-17)


### Bug Fixes

* **lending:** atomic FOR UPDATE SKIP LOCKED outbox claim ([#1201](https://github.com/JiRaska/open-bank-oss/issues/1201)) ([#1469](https://github.com/JiRaska/open-bank-oss/issues/1469)) ([6b02825](https://github.com/JiRaska/open-bank-oss/commit/6b02825cbccd5d11f0788c3574e1f51ba4a4141e))

## [0.11.1](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.11.0...lending-service-v0.11.1) (2026-07-16)


### Bug Fixes

* **lending:** capitalize accrued interest on reschedule, derecognize it on write-off ([#1253](https://github.com/JiRaska/open-bank-oss/issues/1253)) ([5e14908](https://github.com/JiRaska/open-bank-oss/commit/5e14908a9440eb8614a0c33da0eff4a116e9e666))
* **lending:** reverse accrued interest on reschedule, derecognize it on write-off ([#1236](https://github.com/JiRaska/open-bank-oss/issues/1236)) ([b18c74e](https://github.com/JiRaska/open-bank-oss/commit/b18c74e8bd3e3d13f11f1d0225c7757d91f2b733)), closes [#470](https://github.com/JiRaska/open-bank-oss/issues/470)

## [0.11.0](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.10.1...lending-service-v0.11.0) (2026-07-11)


### Features

* **lending:** loan rescheduling/restructuring with optional forgiveness (issue [#667](https://github.com/JiRaska/open-bank-oss/issues/667)/[#668](https://github.com/JiRaska/open-bank-oss/issues/668)) ([#711](https://github.com/JiRaska/open-bank-oss/issues/711)) ([202f5c4](https://github.com/JiRaska/open-bank-oss/commit/202f5c4c0cc348898a0d77d155293c9a6991a6cb))

## [0.10.1](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.10.0...lending-service-v0.10.1) (2026-07-09)


### Bug Fixes

* **lending:** wire real outbox-writing adapter for loan domain events ([#652](https://github.com/JiRaska/open-bank-oss/issues/652)) ([59a6a48](https://github.com/JiRaska/open-bank-oss/commit/59a6a48db77a1236803513c271390087109f8817)), closes [#651](https://github.com/JiRaska/open-bank-oss/issues/651)

## [0.10.0](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.9.0...lending-service-v0.10.0) (2026-07-09)


### Features

* **lending:** four-eyes gate for collateral registration (ADR-0028 follow-up) ([#631](https://github.com/JiRaska/open-bank-oss/issues/631)) ([0b2ddab](https://github.com/JiRaska/open-bank-oss/commit/0b2ddabea0afcc184b6c8845c22d7022ae0e3c30)), closes [#621](https://github.com/JiRaska/open-bank-oss/issues/621)

## [0.9.0](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.8.0...lending-service-v0.9.0) (2026-07-09)


### Features

* **lending, anacredit:** loan.stage_changed event integration ([#642](https://github.com/JiRaska/open-bank-oss/issues/642)) ([d456578](https://github.com/JiRaska/open-bank-oss/commit/d456578a94dcad64ccf11ba36dc1d3886cc7cbc0))

## [0.8.0](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.7.0...lending-service-v0.8.0) (2026-07-08)


### Features

* **lending:** collateral-adjusted LGD in IFRS 9 ECL (ADR-0028 D1) ([#607](https://github.com/JiRaska/open-bank-oss/issues/607)) ([7a5b639](https://github.com/JiRaska/open-bank-oss/commit/7a5b63925c07f460c13dc9285c09578801bb88c4)), closes [#604](https://github.com/JiRaska/open-bank-oss/issues/604)
* **lending:** IFRS 9 provisioning first increment — stage bucketing, delta ECL, ledger posting ([#535](https://github.com/JiRaska/open-bank-oss/issues/535)) ([31c2490](https://github.com/JiRaska/open-bank-oss/commit/31c249055de124e628c445c372c2dca798aed51f)), closes [#532](https://github.com/JiRaska/open-bank-oss/issues/532)

## [0.7.0](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.6.6...lending-service-v0.7.0) (2026-07-08)


### Features

* **lending:** wire four-eyes enforcement mechanism (ADR-0155) ([#563](https://github.com/JiRaska/open-bank-oss/issues/563)) ([df5e2ce](https://github.com/JiRaska/open-bank-oss/commit/df5e2cee5c63194553b7a7865a5f44b35d63d9cb)), closes [#413](https://github.com/JiRaska/open-bank-oss/issues/413)

## [0.6.6](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.6.5...lending-service-v0.6.6) (2026-07-07)


### Bug Fixes

* **account:** ktlintFormat AccountServiceLifecycleTest — Fleet lint red on main ([#480](https://github.com/JiRaska/open-bank-oss/issues/480)) ([37d303e](https://github.com/JiRaska/open-bank-oss/commit/37d303ef3e804f4cc30b79d8f0632ccfc2d942e7)), closes [#479](https://github.com/JiRaska/open-bank-oss/issues/479)

## [0.6.5](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.6.4...lending-service-v0.6.5) (2026-07-07)


### Security

* **lending:** enforce OPA authorization on lending endpoints (ADR-0034 Phase 5) ([#392](https://github.com/JiRaska/open-bank-oss/issues/392)) ([a3ab024](https://github.com/JiRaska/open-bank-oss/commit/a3ab02462e32f95b63b1427032f0b9bcb20af056))

## [0.6.4](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.6.3...lending-service-v0.6.4) (2026-06-30)


### Security

* **lending:** Kafka mTLS migration — tls:9093 + KafkaUser + cert projection (ADR-0137 [#2665](https://github.com/JiRaska/open-bank-oss/issues/2665) Tier 2a) ([#2746](https://github.com/JiRaska/open-bank-oss/issues/2746)) ([b96cc8a](https://github.com/JiRaska/open-bank-oss/commit/b96cc8a139f786c9e426122934d4a68293565c03))

## [0.6.3](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.6.2...lending-service-v0.6.3) (2026-06-29)


### Bug Fixes

* **admin-ui:** build deps+build stages on native arch to avoid QEMU SIGILL on x86 ([#2344](https://github.com/JiRaska/open-bank-oss/issues/2344)) ([b6fb6d5](https://github.com/JiRaska/open-bank-oss/commit/b6fb6d5a86a040f0dcc5f489d0b4c8d778c6ec50))
* **admin-ui:** build deps+build stages on native arch to avoid QEMU SIGILL on x86 ([#2358](https://github.com/JiRaska/open-bank-oss/issues/2358)) ([fab840a](https://github.com/JiRaska/open-bank-oss/commit/fab840aafcbc7b63782c8709f9d1bb34e3f4b0cd))
* **customer-edge:** add per-party rate-limit config key (ADR-0132) ([#2501](https://github.com/JiRaska/open-bank-oss/issues/2501)) ([213f528](https://github.com/JiRaska/open-bank-oss/commit/213f52818238585840a7dd18ad98066aebd135bb))
* **domestic-payment:** use ISO_LOCAL_DATE for valueDate in settlement ([#2237](https://github.com/JiRaska/open-bank-oss/issues/2237)) ([7295494](https://github.com/JiRaska/open-bank-oss/commit/72954940743f27bf7e49fede185ff20bc3e40060))
* **infra:** route docker.io CI pulls through ECR pull-through cache — zero NAT ([#2221](https://github.com/JiRaska/open-bank-oss/issues/2221)) ([52caaf2](https://github.com/JiRaska/open-bank-oss/commit/52caaf21097311e077e6ac011d388a7256769d89))
* **notification:** ROLE_CUSTOMER on DELETE, lastUsedAt sweep, IDOR scope ([#2485](https://github.com/JiRaska/open-bank-oss/issues/2485) follow-up) ([#2490](https://github.com/JiRaska/open-bank-oss/issues/2490)) ([4277222](https://github.com/JiRaska/open-bank-oss/commit/4277222937a768f0c3890ed7f57757d726ffa8a5))
* **release:** restore transaction-service entry in release-please manifest ([#2351](https://github.com/JiRaska/open-bank-oss/issues/2351)) ([7694897](https://github.com/JiRaska/open-bank-oss/commit/7694897b8f282fdd529175d24e0cb56139655839)), closes [#2342](https://github.com/JiRaska/open-bank-oss/issues/2342)

## [0.6.2](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.6.1...lending-service-v0.6.2) (2026-06-27)


### Bug Fixes

* **domestic-payment:** use ISO_LOCAL_DATE for valueDate in settlement ([#2237](https://github.com/JiRaska/open-bank-oss/issues/2237)) ([98f4e50](https://github.com/JiRaska/open-bank-oss/commit/98f4e502b116027bb12525b9c853044c39d30c53))

## [0.6.1](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.6.0...lending-service-v0.6.1) (2026-06-25)


### Bug Fixes

* **interest,dispute,lending:** complete Clock injection (ADR-0100 Layer 1, Refs [#1612](https://github.com/JiRaska/open-bank-oss/issues/1612)) ([#2136](https://github.com/JiRaska/open-bank-oss/issues/2136)) ([41a2921](https://github.com/JiRaska/open-bank-oss/commit/41a2921b9b89cc06025cc71a4b428cb019fb499f))

## [0.6.0](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.5.0...lending-service-v0.6.0) (2026-06-25)


### Features

* **lending:** inject Clock for DST determinism (ADR-0100 Layer 1) ([#2086](https://github.com/JiRaska/open-bank-oss/issues/2086)) ([dc118ec](https://github.com/JiRaska/open-bank-oss/commit/dc118ecefe2f9bd36d86cf2461c0f9715b128c0d))

## [0.5.0](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.4.0...lending-service-v0.5.0) (2026-06-25)


### Features

* **lending:** add @Authorize resource-gate on REST endpoints (ADR-0034 D3) ([#1278](https://github.com/JiRaska/open-bank-oss/issues/1278)) ([cfafdb4](https://github.com/JiRaska/open-bank-oss/commit/cfafdb4cc9b8c2b887cf0ee7dfb4b5b748e885bb))


### Bug Fixes

* **ci:** can-i-deploy --latest main — avoid 'No pacts' on path-scoped SHA ([4ea2731](https://github.com/JiRaska/open-bank-oss/commit/4ea273195d038704acc6341f684c0f1cb039ce82))
* **lending:** align openapi info.version major to API v1 (ADR-0048) ([#1397](https://github.com/JiRaska/open-bank-oss/issues/1397)) ([9713355](https://github.com/JiRaska/open-bank-oss/commit/97133558d854c3a79ebb523b264359b82151beb4))

## [0.4.0](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.3.0...lending-service-v0.4.0) (2026-06-12)


### Features

* **domestic-payment:** wire DomainMetrics counters (ADR-0077 Phase 2 sweep) ([#684](https://github.com/JiRaska/open-bank-oss/issues/684)) ([7bc6633](https://github.com/JiRaska/open-bank-oss/commit/7bc663347fd81e5fe0f49076e7eb64055b4baa5e))
* **lending:** outbox backlog gauge + countProcessable (ADR-0077/0079) ([#804](https://github.com/JiRaska/open-bank-oss/issues/804)) ([df39f9a](https://github.com/JiRaska/open-bank-oss/commit/df39f9a15db7a5aea4b0f8f8dc7642c98a22e6b1))

## [0.3.0](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.2.0...lending-service-v0.3.0) (2026-06-10)


### Features

* **admin-ui:** derive governance manifest from governance.yaml (ADR-0071 phase 2) ([#498](https://github.com/JiRaska/open-bank-oss/issues/498)) ([46c85e9](https://github.com/JiRaska/open-bank-oss/commit/46c85e98fe1e887eb82e2110efb5286fe0220d12))


### Bug Fixes

* **gitops:** single-owner ArgoCD apps for product-catalog and audit-oidc ([#609](https://github.com/JiRaska/open-bank-oss/issues/609)) ([48959b1](https://github.com/JiRaska/open-bank-oss/commit/48959b1459fe696b05f0ec983a4daec3fce24207))

## [0.2.0](https://github.com/JiRaska/open-bank-oss/compare/lending-service-v0.1.0...lending-service-v0.2.0) (2026-06-06)


### Features

* **build-logic:** convention plugin openbank.quarkus-service (ADR-0049 D1) ([#344](https://github.com/JiRaska/open-bank-oss/issues/344)) ([da71b7e](https://github.com/JiRaska/open-bank-oss/commit/da71b7e1705649c453b252c32fa06dc098210d63))
* **coverage:** enforce kover 40% floor on all 13 money-path services ([#338](https://github.com/JiRaska/open-bank-oss/issues/338)) ([6e5f132](https://github.com/JiRaska/open-bank-oss/commit/6e5f132ab1f0c3723104276d373307f76076d483))


### Bug Fixes

* **gitops:** add Kafka value.deserializer env vars for payment services ([#366](https://github.com/JiRaska/open-bank-oss/issues/366)) ([b578775](https://github.com/JiRaska/open-bank-oss/commit/b57877557a04f6d4b7fe19bba90db3494eb6d6de))
* **infra:** restore Keycloak login theme to dark blue/cyan ([#358](https://github.com/JiRaska/open-bank-oss/issues/358)) ([2e56cbc](https://github.com/JiRaska/open-bank-oss/commit/2e56cbc39dab44a2a7c6ed66edea533aebdca317))


### Security

* **libs:** harden shared config + DB constraints + logging (beta pentest) ([#342](https://github.com/JiRaska/open-bank-oss/issues/342)) ([e368296](https://github.com/JiRaska/open-bank-oss/commit/e3682965a4f7df3b7328e8a741e4809604706390))
