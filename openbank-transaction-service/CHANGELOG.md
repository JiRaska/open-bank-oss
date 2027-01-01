# Changelog

## [2.7.1](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v2.7.0...transaction-service-v2.7.1) (2027-01-01)


### Bug Fixes

* **transaction:** ask the ledger before a payment is recorded as failed ([#20920](https://github.com/JiRaska/open-bank-oss/issues/20920)) ([5ecc89a](https://github.com/JiRaska/open-bank-oss/commit/5ecc89a546fe5723599dcd2b9ae775789919ead5))

## [2.7.0](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v2.6.1...transaction-service-v2.7.0) (2026-12-28)


### Features

* **swift:** let two people resolve held MT103 messages ([#20678](https://github.com/JiRaska/open-bank-oss/issues/20678)) ([80d7881](https://github.com/JiRaska/open-bank-oss/commit/80d788108eece7715b9aa661fd9fd95d238798d2))

## [2.6.1](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v2.6.0...transaction-service-v2.6.1) (2026-12-27)


### Bug Fixes

* **psd2:** limit the date range and require a TPP trust store ([#20663](https://github.com/JiRaska/open-bank-oss/issues/20663)) ([f2cba9a](https://github.com/JiRaska/open-bank-oss/commit/f2cba9a9aa913f6cf196f278003a381688335d09))

## [2.6.0](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v2.5.8...transaction-service-v2.6.0) (2026-12-26)


### Features

* **transaction:** refund an unauthorised payment decided in a dispute ([#20385](https://github.com/JiRaska/open-bank-oss/issues/20385)) ([686f47a](https://github.com/JiRaska/open-bank-oss/commit/686f47a6bb7f0cc703eb6a40626f4910b0e5f585))


### Bug Fixes

* **libs:** roll back a job that fails under the cluster lock ([#20409](https://github.com/JiRaska/open-bank-oss/issues/20409)) ([12f2b9e](https://github.com/JiRaska/open-bank-oss/commit/12f2b9e178c61eca2f91bc32180667873a54e2b7))
* **transaction:** follow the cursor in the account transaction list ([#20460](https://github.com/JiRaska/open-bank-oss/issues/20460)) ([64029ad](https://github.com/JiRaska/open-bank-oss/commit/64029ada9afb4ec66730b064955fff942bf1fa42))

## [2.5.8](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v2.5.7...transaction-service-v2.5.8) (2026-12-23)


### Bug Fixes

* **balance:** bound the hold lock wait and release expired ordinary holds ([#20220](https://github.com/JiRaska/open-bank-oss/issues/20220)) ([ed77b42](https://github.com/JiRaska/open-bank-oss/commit/ed77b420415c54a42e889019e5407e1a8fc91479))

## [2.5.7](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v2.5.6...transaction-service-v2.5.7) (2026-12-23)


### Bug Fixes

* **payments:** refuse a credit to an account that may not be credited ([#20213](https://github.com/JiRaska/open-bank-oss/issues/20213)) ([140fd2d](https://github.com/JiRaska/open-bank-oss/commit/140fd2dabcd98a7c6ab63aa3a2fee52614694611))
* **transaction:** refuse reversing a two-account booking outside branch mode ([#20209](https://github.com/JiRaska/open-bank-oss/issues/20209)) ([a51d05a](https://github.com/JiRaska/open-bank-oss/commit/a51d05a26702f2a590c1fbcdf4b9b0afe96bd754))

## [2.5.6](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v2.5.5...transaction-service-v2.5.6) (2026-12-20)


### Bug Fixes

* **transaction:** declare the factoring access in Git and bind its records to configured accounts ([#19390](https://github.com/JiRaska/open-bank-oss/issues/19390)) ([ff0ee7a](https://github.com/JiRaska/open-bank-oss/commit/ff0ee7a36f57a7e713474ba04c48ccc44c1d7eb2))

## [2.5.5](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v2.5.4...transaction-service-v2.5.5) (2026-12-19)


### Bug Fixes

* **transaction:** publish the record-only producer as an open vocabulary ([#19339](https://github.com/JiRaska/open-bank-oss/issues/19339)) ([18b8a44](https://github.com/JiRaska/open-bank-oss/commit/18b8a44da7713f33f47595746c6727833e91f3af))

## [2.5.4](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v2.5.3...transaction-service-v2.5.4) (2026-12-18)


### Bug Fixes

* **transaction:** gate synthetic relay on explicit opt-in ([#19120](https://github.com/JiRaska/open-bank-oss/issues/19120)) ([5ca8dd5](https://github.com/JiRaska/open-bank-oss/commit/5ca8dd55a86e8ead44347098ff405d25c313b283))

## [2.5.3](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v2.5.2...transaction-service-v2.5.3) (2026-12-18)


### Bug Fixes

* **transaction:** show both booked FX legs in statements ([#19052](https://github.com/JiRaska/open-bank-oss/issues/19052)) ([8472688](https://github.com/JiRaska/open-bank-oss/commit/84726881a4d56923b768c715f684824ed6ba5d08))

## [2.5.2](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v2.5.1...transaction-service-v2.5.2) (2026-12-15)


### Bug Fixes

* **transaction:** bound V29 outbox migration lock wait ([#18891](https://github.com/JiRaska/open-bank-oss/issues/18891)) ([833a661](https://github.com/JiRaska/open-bank-oss/commit/833a661d60721d6be459e75e83b7c636be6aa09c))

## [2.5.1](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v2.5.0...transaction-service-v2.5.1) (2026-12-13)


### Bug Fixes

* **transaction:** preserve synthetic origin for record-only journals ([#18775](https://github.com/JiRaska/open-bank-oss/issues/18775)) ([70c2d34](https://github.com/JiRaska/open-bank-oss/commit/70c2d342e8f9e848bd704145bfbeaddb6ec74db3))

## [2.5.0](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v2.4.2...transaction-service-v2.5.0) (2026-12-10)


### Features

* **transaction:** adopt claim-fenced outbox v2 ([#15663](https://github.com/JiRaska/open-bank-oss/issues/15663)) ([12df13d](https://github.com/JiRaska/open-bank-oss/commit/12df13d164542ae4672d97315f110d514cbf2c72))

## [2.4.2](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v2.4.1...transaction-service-v2.4.2) (2026-12-10)


### Bug Fixes

* **transaction:** keep original API compatible with migrated schema ([#18542](https://github.com/JiRaska/open-bank-oss/issues/18542)) ([50d5452](https://github.com/JiRaska/open-bank-oss/commit/50d5452412efedfa78a14c0fe4cee432b91598a4))

## [2.4.1](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v2.4.0...transaction-service-v2.4.1) (2026-12-09)


### Bug Fixes

* **transaction:** bound V22 maintenance lock wait ([#18410](https://github.com/JiRaska/open-bank-oss/issues/18410)) ([cb1141e](https://github.com/JiRaska/open-bank-oss/commit/cb1141ed76aa77a0e29387b95c46a91b522a9ce4))

## [2.4.0](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v2.3.0...transaction-service-v2.4.0) (2026-12-08)


### Features

* **finrep:** generate scoped reports from immutable booking sources ([#16693](https://github.com/JiRaska/open-bank-oss/issues/16693)) ([9e826b2](https://github.com/JiRaska/open-bank-oss/commit/9e826b2d53fb906c8d86b475b65d4d66fe6e29eb))

## [2.3.0](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v2.2.4...transaction-service-v2.3.0) (2026-12-05)


### Features

* **transaction:** record-only transactions for journals already posted (ADR-0392) ([#17851](https://github.com/JiRaska/open-bank-oss/issues/17851)) ([c70601c](https://github.com/JiRaska/open-bank-oss/commit/c70601c1a47ec1cdd70ee166673c30119e71797b))

## [2.2.4](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v2.2.3...transaction-service-v2.2.4) (2026-11-22)


### Bug Fixes

* **ledger,transaction:** bound partition DDL lock wait with lock_timeout ([#17125](https://github.com/JiRaska/open-bank-oss/issues/17125)) ([411b33e](https://github.com/JiRaska/open-bank-oss/commit/411b33e3d5712baa3e99f53ad255036c4f971bd6))

## [2.2.3](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v2.2.2...transaction-service-v2.2.3) (2026-11-22)


### Bug Fixes

* **transaction:** roll transactions partitions forward before 2027 ([#17103](https://github.com/JiRaska/open-bank-oss/issues/17103)) ([594756a](https://github.com/JiRaska/open-bank-oss/commit/594756a98ad52b51eab11aea448e56f29996fbf8))

## [2.2.2](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v2.2.1...transaction-service-v2.2.2) (2026-11-17)


### Bug Fixes

* **transaction:** keep outbox claims compatible with additive schema changes ([#15654](https://github.com/JiRaska/open-bank-oss/issues/15654)) ([a9eb09c](https://github.com/JiRaska/open-bank-oss/commit/a9eb09ce192df0251a5c16eca1bd9518e40a8fc3)), closes [#11652](https://github.com/JiRaska/open-bank-oss/issues/11652)

## [2.2.1](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v2.2.0...transaction-service-v2.2.1) (2026-11-16)


### Bug Fixes

* **transaction,treasury:** reload outbound mTLS client certificates ([#16419](https://github.com/JiRaska/open-bank-oss/issues/16419)) ([ce623cf](https://github.com/JiRaska/open-bank-oss/commit/ce623cfa01cb3214502c196bba6dafb7c28546e3))

## [2.2.0](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v2.1.0...transaction-service-v2.2.0) (2026-11-13)


### Features

* **customer-edge,transaction,ledger:** scope synthetic transfer canary ([#15669](https://github.com/JiRaska/open-bank-oss/issues/15669)) ([96f24f2](https://github.com/JiRaska/open-bank-oss/commit/96f24f28f5ac894be0821ef939a0d7019a19abc4))

## [2.1.0](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v2.0.1...transaction-service-v2.1.0) (2026-11-12)


### Features

* **transaction,ledger:** preserve synthetic origin across transfer booking ([#15651](https://github.com/JiRaska/open-bank-oss/issues/15651)) ([598e95a](https://github.com/JiRaska/open-bank-oss/commit/598e95a8b82d024258202d5bd176b57b089c7913))

## [2.0.1](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v2.0.0...transaction-service-v2.0.1) (2026-10-28)


### Bug Fixes

* **transaction:** dial Temporal lazily so reads boot without a frontend ([#14076](https://github.com/JiRaska/open-bank-oss/issues/14076)) ([98e0a1c](https://github.com/JiRaska/open-bank-oss/commit/98e0a1ca988b97e1a566657092b295575adbd69b))

## [2.0.0](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v1.30.2...transaction-service-v2.0.0) (2026-10-26)


### ⚠ BREAKING CHANGES

* **transaction:** SDK 1.40 payment workers require versioning and immutable build identity. Prepare retained workers and disable workers on API replicas before rollout; the independent deployment hold preserves this ordering. SDK downgrade is not routing rollback.

### Features

* **transaction:** pin payment workflows to retained workers ([#13890](https://github.com/JiRaska/open-bank-oss/issues/13890)) ([15165dc](https://github.com/JiRaska/open-bank-oss/commit/15165dc8435139b5800be51d0ee6ecef069d4bc4))

## [1.30.2](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v1.30.1...transaction-service-v1.30.2) (2026-10-19)


### Bug Fixes

* **card-processing:** persist the ledger posting state per clearing and re-drive it ([#13229](https://github.com/JiRaska/open-bank-oss/issues/13229)) ([a3c8c98](https://github.com/JiRaska/open-bank-oss/commit/a3c8c98272b098bb48170e2535ae6e67a6c673c9))

## [1.30.1](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v1.30.0...transaction-service-v1.30.1) (2026-10-18)


### Bug Fixes

* **transaction:** remove the dead payment.scheme-accepted path (ADR-0108) ([#13158](https://github.com/JiRaska/open-bank-oss/issues/13158)) ([0140013](https://github.com/JiRaska/open-bank-oss/commit/014001337a587b8895e88c589212340fa9fbbf3e))

## [1.30.0](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v1.29.0...transaction-service-v1.30.0) (2026-10-18)


### Features

* **sanctions:** workflow-liveness heartbeats for five scheduled jobs ([#13153](https://github.com/JiRaska/open-bank-oss/issues/13153)) ([c352a0e](https://github.com/JiRaska/open-bank-oss/commit/c352a0ec0d75d439a85132070a1e77aa4e8052b4))

## [1.29.0](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v1.28.0...transaction-service-v1.29.0) (2026-10-18)


### Features

* **client-transaction:** generate the ADR-0319 transaction-service client ([#13211](https://github.com/JiRaska/open-bank-oss/issues/13211)) ([024dd79](https://github.com/JiRaska/open-bank-oss/commit/024dd79bd5d464bf7b0550f67bec4e81260c5062))

## [1.28.0](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v1.27.1...transaction-service-v1.28.0) (2026-10-16)


### Features

* **approval:** ADR-0227 D1 canonical ApprovalItem + D3 inbox amount/risk/age filters ([#12768](https://github.com/JiRaska/open-bank-oss/issues/12768)) ([5cc84e1](https://github.com/JiRaska/open-bank-oss/commit/5cc84e195a86d8453e3af84d73d70329940cd006))

## [1.27.1](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v1.27.0...transaction-service-v1.27.1) (2026-10-14)


### Bug Fixes

* audit follow-ups 4-12 — live rules.yaml reads, timeout/pool gates, ADR staleness gate, coverage floors ([#12773](https://github.com/JiRaska/open-bank-oss/issues/12773)) ([09377e6](https://github.com/JiRaska/open-bank-oss/commit/09377e6fe51a06df94b5ad8040c5cc1478c3d416))

## [1.27.0](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v1.26.1...transaction-service-v1.27.0) (2026-10-09)


### Features

* **libs:** purge SENT outbox rows fleet-wide with one shared retention job ([#11899](https://github.com/JiRaska/open-bank-oss/issues/11899)) ([b322ed7](https://github.com/JiRaska/open-bank-oss/commit/b322ed7116137ecc8f132dc79cd79444c995bb2f))

## [1.26.1](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v1.26.0...transaction-service-v1.26.1) (2026-10-07)


### Bug Fixes

* **approval:** preserve verified maker actor kind ([#12159](https://github.com/JiRaska/open-bank-oss/issues/12159)) ([74cba34](https://github.com/JiRaska/open-bank-oss/commit/74cba348b75c0b318902c033bf81356ddba32393))

## [1.26.0](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v1.25.0...transaction-service-v1.26.0) (2026-10-02)


### Features

* **context:** investigate authority, AML, complaints and incident scope ([#11734](https://github.com/JiRaska/open-bank-oss/issues/11734)) ([ac9d433](https://github.com/JiRaska/open-bank-oss/commit/ac9d4335af112e9154d52340225ffacd89bfb813))

## [1.25.0](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v1.24.4...transaction-service-v1.25.0) (2026-09-29)


### Features

* **libs:** lift the spend-category vocabulary out of card-issuance ([#9145](https://github.com/JiRaska/open-bank-oss/issues/9145)) ([194c8d6](https://github.com/JiRaska/open-bank-oss/commit/194c8d6596c4c9295bdafa4c741d05164820dd0c))

## [1.24.4](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v1.24.3...transaction-service-v1.24.4) (2026-09-26)


### Security

* **fleet:** scope OIDC TLS verification=none to %dev in 23 money-path services ([#10869](https://github.com/JiRaska/open-bank-oss/issues/10869)) ([5bfbdb1](https://github.com/JiRaska/open-bank-oss/commit/5bfbdb1f53fdc9a72b2e2812548537d5840fbe68))

## [1.24.3](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v1.24.2...transaction-service-v1.24.3) (2026-09-22)


### Security

* **transaction:** own M2M identities for batch-2 money-path writers ([#10486](https://github.com/JiRaska/open-bank-oss/issues/10486) batch 2) ([#10525](https://github.com/JiRaska/open-bank-oss/issues/10525)) ([c5a7270](https://github.com/JiRaska/open-bank-oss/commit/c5a7270804c6a0104b50a4d204671a84c08e8444))

## [1.24.2](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v1.24.1...transaction-service-v1.24.2) (2026-09-21)


### Security

* **transaction:** own M2M identities for six money-path writers ([#10486](https://github.com/JiRaska/open-bank-oss/issues/10486) batch 1) ([#10513](https://github.com/JiRaska/open-bank-oss/issues/10513)) ([5d5a109](https://github.com/JiRaska/open-bank-oss/commit/5d5a109bdcd8e4d2b9dc73ff161dd6638ff5aaa5))

## [1.24.1](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v1.24.0...transaction-service-v1.24.1) (2026-09-20)


### Bug Fixes

* **fx:** give fx-service an mTLS listener and point transaction-service's rate lookup at it ([#10401](https://github.com/JiRaska/open-bank-oss/issues/10401)) ([2523bfc](https://github.com/JiRaska/open-bank-oss/commit/2523bfccbc3f99843553973c26c06f04fc5eb8ee))

## [1.24.0](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v1.23.0...transaction-service-v1.24.0) (2026-09-14)


### Features

* **context:** deliver controlled P0/P1 banking context investigations ([#9959](https://github.com/JiRaska/open-bank-oss/issues/9959)) ([9f9a84e](https://github.com/JiRaska/open-bank-oss/commit/9f9a84ee09e3570b08d22e3eaabc8a2179ea45e4))

## [1.23.0](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v1.22.0...transaction-service-v1.23.0) (2026-09-13)


### Features

* **transaction:** say what a merchant coordinate can actually answer ([#9115](https://github.com/JiRaska/open-bank-oss/issues/9115)) ([6c01167](https://github.com/JiRaska/open-bank-oss/commit/6c01167cbd64ec75c77738457cecd667f2840a0b))


### Bug Fixes

* **pid:** publish the request schemas the resources actually parse (14 services, 100 findings → 0) ([#8838](https://github.com/JiRaska/open-bank-oss/issues/8838)) ([9720f8f](https://github.com/JiRaska/open-bank-oss/commit/9720f8fb1763ce9706a0a72b1968e70d0ed9d00c))
* **transaction:** bind four-eyes approvals to the request, not the maker ([#5043](https://github.com/JiRaska/open-bank-oss/issues/5043)) ([20ed7a1](https://github.com/JiRaska/open-bank-oss/commit/20ed7a1899c25dd3858a96c4f841db8ee0abcaa7))
* **transaction:** guard transaction_outbox created_at plausibility at INSERT ([#9289](https://github.com/JiRaska/open-bank-oss/issues/9289)) ([e4c6e7c](https://github.com/JiRaska/open-bank-oss/commit/e4c6e7c05143073ac2a1a902310c86c4d1113f58))

## [1.22.0](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v1.21.1...transaction-service-v1.22.0) (2026-09-08)


### Features

* **transactions:** let an operator maintain the merchant catalogue ([#8874](https://github.com/JiRaska/open-bank-oss/issues/8874)) ([7c57855](https://github.com/JiRaska/open-bank-oss/commit/7c578553e45097a61c7cff4b6b5096eb276409f9))


### Bug Fixes

* **libs:** render a 401 as the standard envelope fleet-wide, from one @Provider ([#9025](https://github.com/JiRaska/open-bank-oss/issues/9025)) ([1cff956](https://github.com/JiRaska/open-bank-oss/commit/1cff95640c40d6bbc8a0f096476994a24f67c916))
* **transaction:** announce the COMPLETED to REVERSED transition ([#9066](https://github.com/JiRaska/open-bank-oss/issues/9066)) ([dadae4f](https://github.com/JiRaska/open-bank-oss/commit/dadae4f2c0793dee01bedfb12c06d114e467fe6e))
* **transaction:** reversals record what they reverse ([#9054](https://github.com/JiRaska/open-bank-oss/issues/9054)) ([f3ec567](https://github.com/JiRaska/open-bank-oss/commit/f3ec567a3b5c2ddaf7266cb297d98dc2d8287a3c)), closes [#8841](https://github.com/JiRaska/open-bank-oss/issues/8841)
* **transaction:** unparseable enum inputs are 400, never a silent null ([#9037](https://github.com/JiRaska/open-bank-oss/issues/9037)) ([cb1e809](https://github.com/JiRaska/open-bank-oss/commit/cb1e8090e7ccd9a02eee4b678f09caed197a5d28))

## [1.21.1](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v1.21.0...transaction-service-v1.21.1) (2026-09-03)


### Bug Fixes

* **transaction:** entity timestamp defaults EPOCH -&gt; Instant.now() ([#8463](https://github.com/JiRaska/open-bank-oss/issues/8463)) ([941a93b](https://github.com/JiRaska/open-bank-oss/commit/941a93bf0182c9a9d8ebe32df7d55788e1ca647e))

## [1.21.0](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v1.20.0...transaction-service-v1.21.0) (2026-08-24)


### Features

* **libs:** persist synthetic outbox taint ([#6731](https://github.com/JiRaska/open-bank-oss/issues/6731)) ([f8d165d](https://github.com/JiRaska/open-bank-oss/commit/f8d165dd695cc63ad0181ac97f4303b26c4ded18))

## [1.20.0](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v1.19.2...transaction-service-v1.20.0) (2026-08-24)


### Features

* **testing:** enforce synthetic taint REST boundaries ([#6724](https://github.com/JiRaska/open-bank-oss/issues/6724)) ([569c856](https://github.com/JiRaska/open-bank-oss/commit/569c85624aa3d6f1933865ae7ebcb69589d7d60d))

## [1.19.2](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v1.19.1...transaction-service-v1.19.2) (2026-08-22)


### Bug Fixes

* **fleet:** wire the dead-letter queue the rethrow depends on ([#5745](https://github.com/JiRaska/open-bank-oss/issues/5745)) ([#5751](https://github.com/JiRaska/open-bank-oss/issues/5751)) ([21049ae](https://github.com/JiRaska/open-bank-oss/commit/21049aef887668f2828bd1e719bd05ea32aa48b4))

## [1.19.1](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v1.19.0...transaction-service-v1.19.1) (2026-08-21)


### Bug Fixes

* **transaction:** publish the full TransactionType and TransactionStatus vocabularies ([#5982](https://github.com/JiRaska/open-bank-oss/issues/5982)) ([11baea4](https://github.com/JiRaska/open-bank-oss/commit/11baea4482c50d838f8c913d4ae466ccc198a53c))

## [1.19.0](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v1.18.1...transaction-service-v1.19.0) (2026-08-20)


### Features

* **ci:** isolate provider-pact verification from main-push build (ADR-0250 Phase 2) ([#5462](https://github.com/JiRaska/open-bank-oss/issues/5462)) ([deca231](https://github.com/JiRaska/open-bank-oss/commit/deca23153b0785265e421fa3c86bde64bf80f222))
* **transaction:** expose pending four-eyes approvals via approval inbox ([#5684](https://github.com/JiRaska/open-bank-oss/issues/5684)) ([909b017](https://github.com/JiRaska/open-bank-oss/commit/909b0171666646cce2abe4eaaf84175a57ea5e51))


### Bug Fixes

* **libs-runtime:** switch AbstractOutboxDispatcher.metrics to constructor injection ([#5199](https://github.com/JiRaska/open-bank-oss/issues/5199)) ([1d07563](https://github.com/JiRaska/open-bank-oss/commit/1d075635ef70004e8b9b50475cd97aa31c9beafd)), closes [#5128](https://github.com/JiRaska/open-bank-oss/issues/5128)
* make TransactionSagaStuck able to fire, delete 3 alerts that never could ([#5787](https://github.com/JiRaska/open-bank-oss/issues/5787)) ([55c2cdd](https://github.com/JiRaska/open-bank-oss/commit/55c2cdd0a57fc0dfeebb824194aa315f37f26ae3))
* **transaction:** add sourceService to audit-consumed events ([#5329](https://github.com/JiRaska/open-bank-oss/issues/5329)) ([b83799b](https://github.com/JiRaska/open-bank-oss/commit/b83799b06ded82d524795e12d47cb6e6321c7a14)), closes [#5256](https://github.com/JiRaska/open-bank-oss/issues/5256)

## [1.18.1](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v1.18.0...transaction-service-v1.18.1) (2026-08-20)


### Bug Fixes

* make TransactionSagaStuck able to fire, delete 3 alerts that never could ([#5787](https://github.com/JiRaska/open-bank-oss/issues/5787)) ([55c2cdd](https://github.com/JiRaska/open-bank-oss/commit/55c2cdd0a57fc0dfeebb824194aa315f37f26ae3))

## [1.18.0](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v1.17.0...transaction-service-v1.18.0) (2026-08-19)


### Features

* **transaction:** expose pending four-eyes approvals via approval inbox ([#5684](https://github.com/JiRaska/open-bank-oss/issues/5684)) ([909b017](https://github.com/JiRaska/open-bank-oss/commit/909b0171666646cce2abe4eaaf84175a57ea5e51))

## [1.17.0](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v1.16.4...transaction-service-v1.17.0) (2026-08-18)


### Features

* **ci:** isolate provider-pact verification from main-push build (ADR-0250 Phase 2) ([#5462](https://github.com/JiRaska/open-bank-oss/issues/5462)) ([deca231](https://github.com/JiRaska/open-bank-oss/commit/deca23153b0785265e421fa3c86bde64bf80f222))


### Bug Fixes

* **libs-runtime:** switch AbstractOutboxDispatcher.metrics to constructor injection ([#5199](https://github.com/JiRaska/open-bank-oss/issues/5199)) ([1d07563](https://github.com/JiRaska/open-bank-oss/commit/1d075635ef70004e8b9b50475cd97aa31c9beafd)), closes [#5128](https://github.com/JiRaska/open-bank-oss/issues/5128)
* **transaction:** add sourceService to audit-consumed events ([#5329](https://github.com/JiRaska/open-bank-oss/issues/5329)) ([b83799b](https://github.com/JiRaska/open-bank-oss/commit/b83799b06ded82d524795e12d47cb6e6321c7a14)), closes [#5256](https://github.com/JiRaska/open-bank-oss/issues/5256)

## [1.16.4](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v1.16.3...transaction-service-v1.16.4) (2026-08-17)


### Bug Fixes

* **libs-domain:** read markFailed's persisted status instead of predicting it ([#5203](https://github.com/JiRaska/open-bank-oss/issues/5203)) ([14fae69](https://github.com/JiRaska/open-bank-oss/commit/14fae6995e78bfa47f18aba75a6da056b2f62a7a)), closes [#5128](https://github.com/JiRaska/open-bank-oss/issues/5128)
* **transaction:** a payee of ours settles same-day, whatever the rail says ([#5225](https://github.com/JiRaska/open-bank-oss/issues/5225)) ([aaef8b7](https://github.com/JiRaska/open-bank-oss/commit/aaef8b7d6719faf522d3e09c3c2f0f591810548e))

## [1.16.3](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v1.16.2...transaction-service-v1.16.3) (2026-08-15)


### Bug Fixes

* **transaction:** own-account transfers book and value same-day, always ([#4869](https://github.com/JiRaska/open-bank-oss/issues/4869)) ([79a88b9](https://github.com/JiRaska/open-bank-oss/commit/79a88b931827c447d08f64481f75a13c225521e4))

## [1.16.2](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v1.16.1...transaction-service-v1.16.2) (2026-08-09)


### Bug Fixes

* **transaction:** move the terminal status write inside the payment workflow ([#4306](https://github.com/JiRaska/open-bank-oss/issues/4306)) ([2946fa3](https://github.com/JiRaska/open-bank-oss/commit/2946fa3d971f6033c26974b975e24fe707b61493))

## [1.16.1](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v1.16.0...transaction-service-v1.16.1) (2026-08-08)


### Bug Fixes

* **sanctions:** make the scheduled-refresh de-duplication zone-consistent, and retire two accounting-clock exemptions ([#3889](https://github.com/JiRaska/open-bank-oss/issues/3889)) ([6b0ad07](https://github.com/JiRaska/open-bank-oss/commit/6b0ad078e1fed00599943752f5f3c61c8df55d46))

## [1.16.0](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v1.15.5...transaction-service-v1.16.0) (2026-08-07)


### Features

* **transaction:** resolve card merchants to a name and a shop location (D5) ([#4010](https://github.com/JiRaska/open-bank-oss/issues/4010)) ([78139e0](https://github.com/JiRaska/open-bank-oss/commit/78139e03d49298557ef3385436d7664ab23fd335))

## [1.15.5](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v1.15.4...transaction-service-v1.15.5) (2026-08-02)


### Bug Fixes

* **infra:** make the per-service Dockerfiles honest, and keep them that way ([#3392](https://github.com/JiRaska/open-bank-oss/issues/3392)) ([21f2ff4](https://github.com/JiRaska/open-bank-oss/commit/21f2ff497fffb782162a5f8333ac6fff97d6c171)), closes [#3016](https://github.com/JiRaska/open-bank-oss/issues/3016)

## [1.15.4](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v1.15.3...transaction-service-v1.15.4) (2026-08-02)


### Bug Fixes

* **infra:** give the five money-path services the JDBC datasource Flyway migrates ([#3192](https://github.com/JiRaska/open-bank-oss/issues/3192)) ([d9b31d5](https://github.com/JiRaska/open-bank-oss/commit/d9b31d5d2cccd169ec6ce7e8e971d5853ef952f1)), closes [#3080](https://github.com/JiRaska/open-bank-oss/issues/3080)

## [1.15.3](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v1.15.2...transaction-service-v1.15.3) (2026-08-01)


### Bug Fixes

* **approvals:** a null JSON body on the four-eyes decide endpoint returned 500 ([#3029](https://github.com/JiRaska/open-bank-oss/issues/3029)) ([#3032](https://github.com/JiRaska/open-bank-oss/issues/3032)) ([36ff2ac](https://github.com/JiRaska/open-bank-oss/commit/36ff2ac571df954a408f80fa7d661967953d6144))

## [1.15.2](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v1.15.1...transaction-service-v1.15.2) (2026-07-31)


### Bug Fixes

* **governance:** correct 21 specs' dev port and gate it against quarkus.http.port ([#2697](https://github.com/JiRaska/open-bank-oss/issues/2697)) ([1d2f830](https://github.com/JiRaska/open-bank-oss/commit/1d2f8301d8b55664eed36860a0ec78717375a66b))

## [1.15.1](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v1.15.0...transaction-service-v1.15.1) (2026-07-26)


### Bug Fixes

* **authz:** grant ROLE_API to the M2M account, sweep the dead ROLE_SERVICE name, enforce parity ([#2442](https://github.com/JiRaska/open-bank-oss/issues/2442)) ([#2475](https://github.com/JiRaska/open-bank-oss/issues/2475)) ([9f138c1](https://github.com/JiRaska/open-bank-oss/commit/9f138c133051a44c13790578a2864a703bda3425))

## [1.15.0](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v1.14.2...transaction-service-v1.15.0) (2026-07-19)


### Features

* **transaction:** add the ADR-0179 merge balance sweep ([#1789](https://github.com/JiRaska/open-bank-oss/issues/1789)) ([04069d0](https://github.com/JiRaska/open-bank-oss/commit/04069d034ba5dd9188ba49bab780548cc5ee44ed))

## [1.14.2](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v1.14.1...transaction-service-v1.14.2) (2026-07-17)


### Bug Fixes

* **transaction:** atomic FOR UPDATE SKIP LOCKED outbox claim ([#1201](https://github.com/JiRaska/open-bank-oss/issues/1201)) ([#1495](https://github.com/JiRaska/open-bank-oss/issues/1495)) ([156d39a](https://github.com/JiRaska/open-bank-oss/commit/156d39a52b6c52668ccf961028d7ad048189b4dc))

## [1.14.1](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v1.14.0...transaction-service-v1.14.1) (2026-07-16)


### Bug Fixes

* **transaction-service:** add tests to clear the koverVerify 85% floor ([#1132](https://github.com/JiRaska/open-bank-oss/issues/1132)) ([3609e0b](https://github.com/JiRaska/open-bank-oss/commit/3609e0b3daf906d400fdb802c6eb307e32744693))

## [1.14.0](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v1.13.3...transaction-service-v1.14.0) (2026-07-14)


### Features

* **transaction:** wire four-eyes enforcement mechanism (ADR-0155) ([#931](https://github.com/JiRaska/open-bank-oss/issues/931)) ([7a8dd2e](https://github.com/JiRaska/open-bank-oss/commit/7a8dd2e8da2ddc64b558faa2e0474aa65a63033f))

## [1.13.3](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v1.13.2...transaction-service-v1.13.3) (2026-07-12)


### Bug Fixes

* **sepa-instant:** valueDate format bug + add transaction-service pact coverage ([#468](https://github.com/JiRaska/open-bank-oss/issues/468)) ([#840](https://github.com/JiRaska/open-bank-oss/issues/840)) ([96ab862](https://github.com/JiRaska/open-bank-oss/commit/96ab862846f734ce521c01d2b93ca8f6db0cbcf3))

## [1.13.2](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v1.13.1...transaction-service-v1.13.2) (2026-07-11)


### Bug Fixes

* **transaction,ledger:** per-currency cash-clearing GL accounts ([#747](https://github.com/JiRaska/open-bank-oss/issues/747)) ([#749](https://github.com/JiRaska/open-bank-oss/issues/749)) ([7e0f934](https://github.com/JiRaska/open-bank-oss/commit/7e0f9341b9d0f92f61665ff4cf981b9d181d73c6))

## [1.13.1](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v1.13.0...transaction-service-v1.13.1) (2026-07-09)


### Bug Fixes

* **transaction:** close auto.offset.reset gap in Kafka override ([#704](https://github.com/JiRaska/open-bank-oss/issues/704)) ([afcccc5](https://github.com/JiRaska/open-bank-oss/commit/afcccc5a16968ef76087930c77b7117dbd2cb788)), closes [#686](https://github.com/JiRaska/open-bank-oss/issues/686)

## [1.13.0](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v1.12.6...transaction-service-v1.13.0) (2026-07-09)


### Features

* **fraud:** add new-payee + high-amount REVIEW rule (v4) ([#635](https://github.com/JiRaska/open-bank-oss/issues/635)) ([ebc5dc1](https://github.com/JiRaska/open-bank-oss/commit/ebc5dc12d255a1dc46231b8c2a704b0839c556f1))

## [1.12.6](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v1.12.5...transaction-service-v1.12.6) (2026-07-08)


### Bug Fixes

* **transaction:** optimistic locking on state transitions + idempotent concurrent initiation ([#579](https://github.com/JiRaska/open-bank-oss/issues/579)) ([8185b5c](https://github.com/JiRaska/open-bank-oss/commit/8185b5cbf1b1e4e4a27c14eda8d711c5b96aed80)), closes [#465](https://github.com/JiRaska/open-bank-oss/issues/465)

## [1.12.5](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v1.12.4...transaction-service-v1.12.5) (2026-07-07)


### Bug Fixes

* **account:** ktlintFormat AccountServiceLifecycleTest — Fleet lint red on main ([#480](https://github.com/JiRaska/open-bank-oss/issues/480)) ([37d303e](https://github.com/JiRaska/open-bank-oss/commit/37d303ef3e804f4cc30b79d8f0632ccfc2d942e7)), closes [#479](https://github.com/JiRaska/open-bank-oss/issues/479)

## [1.12.4](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v1.12.3...transaction-service-v1.12.4) (2026-07-07)


### Security

* **transaction:** enforce OPA authorization on transaction endpoints (ADR-0034 Phase 5) ([#414](https://github.com/JiRaska/open-bank-oss/issues/414)) ([b63d1c4](https://github.com/JiRaska/open-bank-oss/commit/b63d1c49562a1552c6fed27492655374370ebcf7)), closes [#266](https://github.com/JiRaska/open-bank-oss/issues/266)

## [1.12.3](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v1.12.2...transaction-service-v1.12.3) (2026-07-03)


### Security

* **docker-svc:** pin all Dockerfile base images to digest (Scorecard Pinned-Dependencies) ([#103](https://github.com/JiRaska/open-bank-oss/issues/103)) ([27c2dab](https://github.com/JiRaska/open-bank-oss/commit/27c2dabe6b9f9440532edf29a73c6e48e677206b))

## [1.12.2](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v1.12.1...transaction-service-v1.12.2) (2026-06-30)


### Bug Fixes

* **transaction:** normalize booking amount to currency minor units at ingest ([#2735](https://github.com/JiRaska/open-bank-oss/issues/2735)) ([fe90019](https://github.com/JiRaska/open-bank-oss/commit/fe90019fbe7a82fe9c7c93de0012950ef1e88207))

## [1.12.1](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v1.12.0...transaction-service-v1.12.1) (2026-06-29)


### Bug Fixes

* **libs,account,consent,ledger,pid,transaction:** make DomainEvent.occurredAt explicit ([#2137](https://github.com/JiRaska/open-bank-oss/issues/2137)) ([#2662](https://github.com/JiRaska/open-bank-oss/issues/2662)) ([9e0c2ea](https://github.com/JiRaska/open-bank-oss/commit/9e0c2ea14a65aec227df333b83b0b7283b6c16a5))

## [1.12.0](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v1.11.0...transaction-service-v1.12.0) (2026-06-29)


### Features

* **observability:** RUM gateway cardinality budget, attribute audit, HPA (ADR-0088 O1-O3) ([#2208](https://github.com/JiRaska/open-bank-oss/issues/2208)) ([e65ce75](https://github.com/JiRaska/open-bank-oss/commit/e65ce75eb99121c49258f7b998d64e99a5e24dbe))
* **transaction:** Temporal payment orchestration scaffolding (ADR-0120 P1) ([#2378](https://github.com/JiRaska/open-bank-oss/issues/2378)) ([094f805](https://github.com/JiRaska/open-bank-oss/commit/094f80582e6ede7555f8644e50312f9ee4eede15))


### Bug Fixes

* **admin-ui:** build deps+build stages on native arch to avoid QEMU SIGILL on x86 ([#2344](https://github.com/JiRaska/open-bank-oss/issues/2344)) ([b6fb6d5](https://github.com/JiRaska/open-bank-oss/commit/b6fb6d5a86a040f0dcc5f489d0b4c8d778c6ec50))
* **admin-ui:** build deps+build stages on native arch to avoid QEMU SIGILL on x86 ([#2358](https://github.com/JiRaska/open-bank-oss/issues/2358)) ([fab840a](https://github.com/JiRaska/open-bank-oss/commit/fab840aafcbc7b63782c8709f9d1bb34e3f4b0cd))
* **customer-edge:** add per-party rate-limit config key (ADR-0132) ([#2501](https://github.com/JiRaska/open-bank-oss/issues/2501)) ([213f528](https://github.com/JiRaska/open-bank-oss/commit/213f52818238585840a7dd18ad98066aebd135bb))
* **domestic-payment:** use ISO_LOCAL_DATE for valueDate in settlement ([#2237](https://github.com/JiRaska/open-bank-oss/issues/2237)) ([7295494](https://github.com/JiRaska/open-bank-oss/commit/72954940743f27bf7e49fede185ff20bc3e40060))
* **notification:** ROLE_CUSTOMER on DELETE, lastUsedAt sweep, IDOR scope ([#2485](https://github.com/JiRaska/open-bank-oss/issues/2485) follow-up) ([#2490](https://github.com/JiRaska/open-bank-oss/issues/2490)) ([4277222](https://github.com/JiRaska/open-bank-oss/commit/4277222937a768f0c3890ed7f57757d726ffa8a5))
* **release:** restore transaction-service entry in release-please manifest ([#2351](https://github.com/JiRaska/open-bank-oss/issues/2351)) ([7694897](https://github.com/JiRaska/open-bank-oss/commit/7694897b8f282fdd529175d24e0cb56139655839)), closes [#2342](https://github.com/JiRaska/open-bank-oss/issues/2342)
* **transaction:** unblock release build — ktlint signature + unify Pact provider tests ([#2353](https://github.com/JiRaska/open-bank-oss/issues/2353)) ([60654c9](https://github.com/JiRaska/open-bank-oss/commit/60654c9048da3abe342cba615b14ecb3a3862655))


### Security

* **kafka:** mTLS + ACLs for payment.scheme-accepted, no global gate flip (ADR-0137) ([#2602](https://github.com/JiRaska/open-bank-oss/issues/2602)) ([b143022](https://github.com/JiRaska/open-bank-oss/commit/b143022f6ab76c4ff817ddbd4467fc578b8ee193))

## [1.11.0](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v1.10.1...transaction-service-v1.11.0) (2026-06-29)


### Features

* **transaction:** Temporal payment orchestration scaffolding (ADR-0120 P1) ([#2378](https://github.com/JiRaska/open-bank-oss/issues/2378)) ([cca0818](https://github.com/JiRaska/open-bank-oss/commit/cca0818936ec182fb9c5af709a3d240e4baeb147))

## [1.10.1](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v1.10.0...transaction-service-v1.10.1) (2026-06-28)


### Bug Fixes

* **transaction:** unblock release build — ktlint signature + unify Pact provider tests ([#2353](https://github.com/JiRaska/open-bank-oss/issues/2353)) ([d733b0c](https://github.com/JiRaska/open-bank-oss/commit/d733b0cfb4839d2b22e0db2f8d6339b31cf5af9e))

## [1.10.0](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v1.9.0...transaction-service-v1.10.0) (2026-06-27)


### Features

* **observability:** RUM gateway cardinality budget, attribute audit, HPA (ADR-0088 O1-O3) ([#2208](https://github.com/JiRaska/open-bank-oss/issues/2208)) ([b7f0849](https://github.com/JiRaska/open-bank-oss/commit/b7f08494cf923f66dbd910e92522fb9453394de7))


### Bug Fixes

* **domestic-payment:** use ISO_LOCAL_DATE for valueDate in settlement ([#2237](https://github.com/JiRaska/open-bank-oss/issues/2237)) ([98f4e50](https://github.com/JiRaska/open-bank-oss/commit/98f4e502b116027bb12525b9c853044c39d30c53))

## [1.9.0](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v1.8.0...transaction-service-v1.9.0) (2026-06-25)


### Features

* **transaction:** inject Clock for DST determinism (ADR-0100 Layer 1) ([#2093](https://github.com/JiRaska/open-bank-oss/issues/2093)) ([cf97810](https://github.com/JiRaska/open-bank-oss/commit/cf9781054aa2d15a78a2da6d789988737b3c8da6))

## [1.8.0](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v1.7.0...transaction-service-v1.8.0) (2026-06-25)


### Features

* **swift,transaction:** add Pact provider verification for message contracts (ADR-0092) ([#2063](https://github.com/JiRaska/open-bank-oss/issues/2063)) ([9d0ead6](https://github.com/JiRaska/open-bank-oss/commit/9d0ead608fb576b78cd17f93da5c35232f328d64))

## [1.7.0](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v1.6.0...transaction-service-v1.7.0) (2026-06-25)


### Features

* **infra:** ADR-0099 Tier 2 — OIDC client secret + JWT key rotator CronJob ([#2016](https://github.com/JiRaska/open-bank-oss/issues/2016)) ([83ae8fa](https://github.com/JiRaska/open-bank-oss/commit/83ae8fa8e0779ba96da8aff2dad641eed9bc2c8d))
* **transaction:** consume payment.scheme-accepted to settle rail payments (ADR-0108) ([#1999](https://github.com/JiRaska/open-bank-oss/issues/1999)) ([3e76da5](https://github.com/JiRaska/open-bank-oss/commit/3e76da5897ca9db463ebcde4f8b9b04d7d2327d2))
* **transaction:** drop deprecated channel column (ADR-0103 D4) ([#2028](https://github.com/JiRaska/open-bank-oss/issues/2028)) ([dfa479f](https://github.com/JiRaska/open-bank-oss/commit/dfa479fc50993f68c31ef173e4247882a447e59a))
* **transaction:** stamp PaymentRail + InstructionType on transactions and events (ADR-0103 D2) ([#1995](https://github.com/JiRaska/open-bank-oss/issues/1995)) ([6f748d7](https://github.com/JiRaska/open-bank-oss/commit/6f748d79b917f35850e79af1e9aa67973dd2615b))


### Bug Fixes

* **transaction:** address money-path pre-merge review findings (ADR-0108) ([#2001](https://github.com/JiRaska/open-bank-oss/issues/2001)) ([050cf13](https://github.com/JiRaska/open-bank-oss/commit/050cf130933bf2c4703cc89d8824022b71b6645d))
* **transaction:** inject Clock into domain/application layers (ADR-0100, Refs [#1612](https://github.com/JiRaska/open-bank-oss/issues/1612)) ([#2012](https://github.com/JiRaska/open-bank-oss/issues/2012)) ([48f0a47](https://github.com/JiRaska/open-bank-oss/commit/48f0a47aaf95cd317c464f1cb2776128dcc82361))

## [1.6.0](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v1.5.0...transaction-service-v1.6.0) (2026-06-25)


### Features

* **pockets:** convert pocket balance to primary currency (ADR-0107) ([#1797](https://github.com/JiRaska/open-bank-oss/issues/1797)) ([c3df994](https://github.com/JiRaska/open-bank-oss/commit/c3df99430d6976555b052fefd78186f3b55de795))
* **transaction,payment:** ADR-0103 D2 — stamp rail + instructionType at settlement (transaction-service + 4 rails) ([#1940](https://github.com/JiRaska/open-bank-oss/issues/1940)) ([785ca02](https://github.com/JiRaska/open-bank-oss/commit/785ca024d434c845dadade0190551fdd18da17a9))
* **transaction:** add @Authorize resource-gate on REST endpoints (ADR-0034 D3) ([#1287](https://github.com/JiRaska/open-bank-oss/issues/1287)) ([d3e4d14](https://github.com/JiRaska/open-bank-oss/commit/d3e4d140a41db7a3a916d811648a6511c0f3dd79))
* **transaction:** add POST /{id}/reverse endpoint for R-transaction returns (ADR-0109) ([#1930](https://github.com/JiRaska/open-bank-oss/issues/1930)) ([f1e0a4a](https://github.com/JiRaska/open-bank-oss/commit/f1e0a4ad67d85f7056a9fc0801813606ce297253))
* **transaction:** ADR-0103 D1 — payment-rail + instruction-type vocabulary & persistence ([#1672](https://github.com/JiRaska/open-bank-oss/issues/1672)) ([70d26b7](https://github.com/JiRaska/open-bank-oss/commit/70d26b78453df25298cb3e4229c46bb50222c2b0))
* **transaction:** ADR-0103 D4 — backfill rail/instructionType, MCC wire, deprecate channel ([#1944](https://github.com/JiRaska/open-bank-oss/issues/1944)) ([21d6754](https://github.com/JiRaska/open-bank-oss/commit/21d67546aad6b5f58702419bf70c09a439c70af4))


### Bug Fixes

* **ci:** can-i-deploy --latest main — avoid 'No pacts' on path-scoped SHA ([4ea2731](https://github.com/JiRaska/open-bank-oss/commit/4ea273195d038704acc6341f684c0f1cb039ce82))
* **gitops:** raise HolmesGPT relay LLM timeout 180s→300s ([#1918](https://github.com/JiRaska/open-bank-oss/issues/1918)) ([5a96e40](https://github.com/JiRaska/open-bank-oss/commit/5a96e405e96de760c2e40379ffc6637c445976c7))
* **lint:** resolve fleet-wide ktlint/compile violations (Refs [#1968](https://github.com/JiRaska/open-bank-oss/issues/1968)) ([#1971](https://github.com/JiRaska/open-bank-oss/issues/1971)) ([92dc2d6](https://github.com/JiRaska/open-bank-oss/commit/92dc2d636d857b526c8276e2647de440c540577b))
* **transaction:** sync openapi.yaml info.version to lockstep 1.5.0 ([#1380](https://github.com/JiRaska/open-bank-oss/issues/1380)) ([9ac52ec](https://github.com/JiRaska/open-bank-oss/commit/9ac52ec2b6d0e5f5f422a69edf4e902fcbb784bb))

## [1.5.0](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v1.4.0...transaction-service-v1.5.0) (2026-06-15)


### Features

* **security:** customer payment non-repudiation — SCA settlement gate, identity threading, audit hash chain (ADR-0086) ([#900](https://github.com/JiRaska/open-bank-oss/issues/900)) ([fcc1e52](https://github.com/JiRaska/open-bank-oss/commit/fcc1e52b247b0eb61b9ee8d5332f110984a6fb33))

## [1.4.0](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v1.3.0...transaction-service-v1.4.0) (2026-06-12)


### Features

* **domestic-payment:** wire DomainMetrics counters (ADR-0077 Phase 2 sweep) ([#684](https://github.com/JiRaska/open-bank-oss/issues/684)) ([7bc6633](https://github.com/JiRaska/open-bank-oss/commit/7bc663347fd81e5fe0f49076e7eb64055b4baa5e))
* **transaction:** outbox backlog gauge + countProcessable (ADR-0077/0079) ([#813](https://github.com/JiRaska/open-bank-oss/issues/813)) ([965be94](https://github.com/JiRaska/open-bank-oss/commit/965be94c7d61d521371200c3d5d5032cd9777c6a))

## [1.3.0](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v1.2.0...transaction-service-v1.3.0) (2026-06-10)


### Features

* **admin-ui:** derive governance manifest from governance.yaml (ADR-0071 phase 2) ([#498](https://github.com/JiRaska/open-bank-oss/issues/498)) ([46c85e9](https://github.com/JiRaska/open-bank-oss/commit/46c85e98fe1e887eb82e2110efb5286fe0220d12))


### Bug Fixes

* **gitops:** single-owner ArgoCD apps for product-catalog and audit-oidc ([#609](https://github.com/JiRaska/open-bank-oss/issues/609)) ([48959b1](https://github.com/JiRaska/open-bank-oss/commit/48959b1459fe696b05f0ec983a4daec3fce24207))
* **transaction:** credit beneficiary balance + wire ledger/balance URLs ([#554](https://github.com/JiRaska/open-bank-oss/issues/554)) ([9a83156](https://github.com/JiRaska/open-bank-oss/commit/9a8315687355f10cbd04f4e210f9c1c723347c12))

## [1.2.0](https://github.com/JiRaska/open-bank-oss/compare/transaction-service-v1.1.0...transaction-service-v1.2.0) (2026-06-06)


### Features

* **build-logic:** convention plugin openbank.quarkus-service (ADR-0049 D1) ([#344](https://github.com/JiRaska/open-bank-oss/issues/344)) ([da71b7e](https://github.com/JiRaska/open-bank-oss/commit/da71b7e1705649c453b252c32fa06dc098210d63))
* **coverage:** enforce kover 40% floor on all 13 money-path services ([#338](https://github.com/JiRaska/open-bank-oss/issues/338)) ([6e5f132](https://github.com/JiRaska/open-bank-oss/commit/6e5f132ab1f0c3723104276d373307f76076d483))


### Bug Fixes

* **gitops:** add Kafka value.deserializer env vars for payment services ([#366](https://github.com/JiRaska/open-bank-oss/issues/366)) ([b578775](https://github.com/JiRaska/open-bank-oss/commit/b57877557a04f6d4b7fe19bba90db3494eb6d6de))
* **infra:** restore Keycloak login theme to dark blue/cyan ([#358](https://github.com/JiRaska/open-bank-oss/issues/358)) ([2e56cbc](https://github.com/JiRaska/open-bank-oss/commit/2e56cbc39dab44a2a7c6ed66edea533aebdca317))
* **transaction:** drop generic Exception mapper, defer to libs (ADR-0049 D4) ([#336](https://github.com/JiRaska/open-bank-oss/issues/336)) ([7e8eac3](https://github.com/JiRaska/open-bank-oss/commit/7e8eac356cf2405cf9f81c4c82fcf695624cd6dd))
