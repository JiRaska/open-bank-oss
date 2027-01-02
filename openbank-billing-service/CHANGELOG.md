# Changelog

## [0.22.3](https://github.com/JiRaska/open-bank-oss/compare/billing-service-v0.22.2...billing-service-v0.22.3) (2027-01-02)


### Bug Fixes

* **observability:** alert when product shadow evidence is lost ([#20927](https://github.com/JiRaska/open-bank-oss/issues/20927)) ([58fba4d](https://github.com/JiRaska/open-bank-oss/commit/58fba4da4d3ea8244db0eadb6a6893641fb47fcd))

## [0.22.2](https://github.com/JiRaska/open-bank-oss/compare/billing-service-v0.22.1...billing-service-v0.22.2) (2026-12-26)


### Bug Fixes

* **billing,interest:** retry shadow comparisons after an outage ([#20429](https://github.com/JiRaska/open-bank-oss/issues/20429)) ([74dccb6](https://github.com/JiRaska/open-bank-oss/commit/74dccb6efad867738232c36f9b60b45069638418))
* **billing:** compare a monthly fee next to a monthly capitalisation ([#20331](https://github.com/JiRaska/open-bank-oss/issues/20331)) ([a1ac94e](https://github.com/JiRaska/open-bank-oss/commit/a1ac94e1b2d9e48008572fe4ed7f327739960f04))

## [0.22.1](https://github.com/JiRaska/open-bank-oss/compare/billing-service-v0.22.0...billing-service-v0.22.1) (2026-12-23)


### Bug Fixes

* **billing:** purge SENT outbox rows after the annual-summary issuance key ([#20221](https://github.com/JiRaska/open-bank-oss/issues/20221)) ([9de4873](https://github.com/JiRaska/open-bank-oss/commit/9de4873d78e24d171e4abe1d19b85b244729d778))

## [0.22.0](https://github.com/JiRaska/open-bank-oss/compare/billing-service-v0.21.1...billing-service-v0.22.0) (2026-12-18)


### Features

* **billing:** record posted fees through the outbox ([#19061](https://github.com/JiRaska/open-bank-oss/issues/19061)) ([9f1e751](https://github.com/JiRaska/open-bank-oss/commit/9f1e751cb5f94f8c193221c2765c619136968d9f))

## [0.21.1](https://github.com/JiRaska/open-bank-oss/compare/billing-service-v0.21.0...billing-service-v0.21.1) (2026-12-16)


### Bug Fixes

* **libs:** classify close evidence outcomes ([#18983](https://github.com/JiRaska/open-bank-oss/issues/18983)) ([4cac6d4](https://github.com/JiRaska/open-bank-oss/commit/4cac6d42eccf1f5a9c95ec8e704bd17845f9d923))

## [0.21.0](https://github.com/JiRaska/open-bank-oss/compare/billing-service-v0.20.0...billing-service-v0.21.0) (2026-12-13)


### Features

* **billing:** alert on product-IR fact-unsupported skips (ADR-0352) ([#18708](https://github.com/JiRaska/open-bank-oss/issues/18708)) ([ca0d6c8](https://github.com/JiRaska/open-bank-oss/commit/ca0d6c81a050fb8bac72f695b9b5c041d8fffeb9))
* **billing:** count shadow evaluations that hit an unsupported IR fact ([#18715](https://github.com/JiRaska/open-bank-oss/issues/18715)) ([2862775](https://github.com/JiRaska/open-bank-oss/commit/2862775396ec69d670735941d4145726c6cdf943))

## [0.20.0](https://github.com/JiRaska/open-bank-oss/compare/billing-service-v0.19.0...billing-service-v0.20.0) (2026-12-12)


### Features

* **billing:** let the verified product IR decide fees under decision-mode ir ([#18613](https://github.com/JiRaska/open-bank-oss/issues/18613)) ([b6693e8](https://github.com/JiRaska/open-bank-oss/commit/b6693e83d31bd240aaa6d3874d8dcefbb44c6c42))

## [0.19.0](https://github.com/JiRaska/open-bank-oss/compare/billing-service-v0.18.0...billing-service-v0.19.0) (2026-11-09)


### Features

* **lending:** deliver lending, billing and treasury close evidence ([#14181](https://github.com/JiRaska/open-bank-oss/issues/14181)) ([458d4dd](https://github.com/JiRaska/open-bank-oss/commit/458d4dd972dfe37baf3f4da4fed608a8924fa3a1))

## [0.18.0](https://github.com/JiRaska/open-bank-oss/compare/billing-service-v0.17.4...billing-service-v0.18.0) (2026-11-08)


### Features

* **infra:** provision OpenBao TLS listener and Transit key for product-IR signing ([#15117](https://github.com/JiRaska/open-bank-oss/issues/15117)) ([35f7501](https://github.com/JiRaska/open-bank-oss/commit/35f7501ca1e47759e8a2df550dafeec1bdec5632))

## [0.17.4](https://github.com/JiRaska/open-bank-oss/compare/billing-service-v0.17.3...billing-service-v0.17.4) (2026-11-06)


### Bug Fixes

* **billing:** read the product catalog as openbank-billing, not the shared client ([#14827](https://github.com/JiRaska/open-bank-oss/issues/14827)) ([a6d0948](https://github.com/JiRaska/open-bank-oss/commit/a6d0948f59d06341a60283da0fd15ba2daefbf6b))

## [0.17.3](https://github.com/JiRaska/open-bank-oss/compare/billing-service-v0.17.2...billing-service-v0.17.3) (2026-10-29)


### Bug Fixes

* **billing:** bound how long the product-IR shadow keeps frozen account facts ([#13769](https://github.com/JiRaska/open-bank-oss/issues/13769)) ([2dbb081](https://github.com/JiRaska/open-bank-oss/commit/2dbb081b0da6953dfc0b58dfe09c1cf0bae9cbf7))

## [0.17.2](https://github.com/JiRaska/open-bank-oss/compare/billing-service-v0.17.1...billing-service-v0.17.2) (2026-10-26)


### Security

* **libs:** bind product revision signatures to the full revision identity ([#13749](https://github.com/JiRaska/open-bank-oss/issues/13749)) ([8171dfd](https://github.com/JiRaska/open-bank-oss/commit/8171dfdbf44a06ac48c058f662acdb6c26cc7b98))

## [0.17.1](https://github.com/JiRaska/open-bank-oss/compare/billing-service-v0.17.0...billing-service-v0.17.1) (2026-10-26)


### Bug Fixes

* **billing:** harden the product-IR shadow against poison rows and false agreement ([#13765](https://github.com/JiRaska/open-bank-oss/issues/13765)) ([cc37724](https://github.com/JiRaska/open-bank-oss/commit/cc377246b1072f4ee5cfeff18025f5f067b455ac))

## [0.17.0](https://github.com/JiRaska/open-bank-oss/compare/billing-service-v0.16.3...billing-service-v0.17.0) (2026-10-26)


### Features

* **billing:** day-close participant — report the monthly cycle and its fee postings (ADR-0342) ([#13709](https://github.com/JiRaska/open-bank-oss/issues/13709)) ([3290e47](https://github.com/JiRaska/open-bank-oss/commit/3290e47c6af59538d1ccc4da355630bb67343a48))
* **billing:** product-IR shadow comparator, shadow mode only (ADR-0352 phase 3) ([#13741](https://github.com/JiRaska/open-bank-oss/issues/13741)) ([2947705](https://github.com/JiRaska/open-bank-oss/commit/2947705e724626ea6811a43fc66d40780cdcc8f7))

## [0.16.3](https://github.com/JiRaska/open-bank-oss/compare/billing-service-v0.16.2...billing-service-v0.16.3) (2026-10-23)


### Bug Fixes

* **billing:** book non-CZK fees on per-currency fee-income accounts ([#13606](https://github.com/JiRaska/open-bank-oss/issues/13606)) ([bfd0cb1](https://github.com/JiRaska/open-bank-oss/commit/bfd0cb17fe958b53d6d5db91ce14e2de8d5a61fe))

## [0.16.2](https://github.com/JiRaska/open-bank-oss/compare/billing-service-v0.16.1...billing-service-v0.16.2) (2026-10-21)


### Security

* **billing:** redact assessment logs and isolate role tests ([#13549](https://github.com/JiRaska/open-bank-oss/issues/13549)) ([9f80e96](https://github.com/JiRaska/open-bank-oss/commit/9f80e96a47c5abf33749c8b5d7c9bd20c488e8c9))

## [0.16.1](https://github.com/JiRaska/open-bank-oss/compare/billing-service-v0.16.0...billing-service-v0.16.1) (2026-10-21)


### Bug Fixes

* **customer-edge:** prefix unprefixed metrics with openbank. and gate new ones ([#13193](https://github.com/JiRaska/open-bank-oss/issues/13193)) ([ca69f24](https://github.com/JiRaska/open-bank-oss/commit/ca69f2451fee91827db7fb179bde3b4244b0455c))

## [0.16.0](https://github.com/JiRaska/open-bank-oss/compare/billing-service-v0.15.0...billing-service-v0.16.0) (2026-10-19)


### Features

* **billing:** price fees from the pinned catalog revision, post by accounting class (ADR-0341) ([#13209](https://github.com/JiRaska/open-bank-oss/issues/13209)) ([dcd911c](https://github.com/JiRaska/open-bank-oss/commit/dcd911cea88eaa7b38cb7192ab89de830400b5a9))

## [0.15.0](https://github.com/JiRaska/open-bank-oss/compare/billing-service-v0.14.1...billing-service-v0.15.0) (2026-10-16)


### Features

* **approval:** ADR-0227 D1 canonical ApprovalItem + D3 inbox amount/risk/age filters ([#12768](https://github.com/JiRaska/open-bank-oss/issues/12768)) ([5cc84e1](https://github.com/JiRaska/open-bank-oss/commit/5cc84e195a86d8453e3af84d73d70329940cd006))

## [0.14.1](https://github.com/JiRaska/open-bank-oss/compare/billing-service-v0.14.0...billing-service-v0.14.1) (2026-10-14)


### Bug Fixes

* audit follow-ups 4-12 — live rules.yaml reads, timeout/pool gates, ADR staleness gate, coverage floors ([#12773](https://github.com/JiRaska/open-bank-oss/issues/12773)) ([09377e6](https://github.com/JiRaska/open-bank-oss/commit/09377e6fe51a06df94b5ad8040c5cc1478c3d416))

## [0.14.0](https://github.com/JiRaska/open-bank-oss/compare/billing-service-v0.13.8...billing-service-v0.14.0) (2026-10-09)


### Features

* **libs:** purge SENT outbox rows fleet-wide with one shared retention job ([#11899](https://github.com/JiRaska/open-bank-oss/issues/11899)) ([b322ed7](https://github.com/JiRaska/open-bank-oss/commit/b322ed7116137ecc8f132dc79cd79444c995bb2f))

## [0.13.8](https://github.com/JiRaska/open-bank-oss/compare/billing-service-v0.13.7...billing-service-v0.13.8) (2026-10-09)


### Bug Fixes

* **billing:** keep annual fee summary idempotent after outbox retention ([#12311](https://github.com/JiRaska/open-bank-oss/issues/12311)) ([46be784](https://github.com/JiRaska/open-bank-oss/commit/46be7845fdb49594d6f1b8bcfd8402e4f9bf031a))

## [0.13.7](https://github.com/JiRaska/open-bank-oss/compare/billing-service-v0.13.6...billing-service-v0.13.7) (2026-10-07)


### Bug Fixes

* **approval:** preserve verified maker actor kind ([#12159](https://github.com/JiRaska/open-bank-oss/issues/12159)) ([74cba34](https://github.com/JiRaska/open-bank-oss/commit/74cba348b75c0b318902c033bf81356ddba32393))

## [0.13.6](https://github.com/JiRaska/open-bank-oss/compare/billing-service-v0.13.5...billing-service-v0.13.6) (2026-10-04)


### Bug Fixes

* **docs:** keep every runnable service documentation current ([#11989](https://github.com/JiRaska/open-bank-oss/issues/11989)) ([88b6e08](https://github.com/JiRaska/open-bank-oss/commit/88b6e087386cd885badf22f75cc4694faa0f30bd))

## [0.13.5](https://github.com/JiRaska/open-bank-oss/compare/billing-service-v0.13.4...billing-service-v0.13.5) (2026-10-02)


### Bug Fixes

* **billing:** read the booked balance balance-service actually sends ([#11664](https://github.com/JiRaska/open-bank-oss/issues/11664)) ([cddd2a1](https://github.com/JiRaska/open-bank-oss/commit/cddd2a196188c67cca953aac9ed5b16927113bf1))

## [0.13.4](https://github.com/JiRaska/open-bank-oss/compare/billing-service-v0.13.3...billing-service-v0.13.4) (2026-09-29)


### Bug Fixes

* **admin-ui:** restore trustworthy Test Intelligence evidence ([#10276](https://github.com/JiRaska/open-bank-oss/issues/10276)) ([2c05c91](https://github.com/JiRaska/open-bank-oss/commit/2c05c9161431f3122001c701f24650333ceb4456))

## [0.13.3](https://github.com/JiRaska/open-bank-oss/compare/billing-service-v0.13.2...billing-service-v0.13.3) (2026-09-26)


### Security

* **fleet:** scope OIDC TLS verification=none to %dev in 23 money-path services ([#10869](https://github.com/JiRaska/open-bank-oss/issues/10869)) ([5bfbdb1](https://github.com/JiRaska/open-bank-oss/commit/5bfbdb1f53fdc9a72b2e2812548537d5840fbe68))

## [0.13.2](https://github.com/JiRaska/open-bank-oss/compare/billing-service-v0.13.1...billing-service-v0.13.2) (2026-09-23)


### Security

* **account:** own M2M identities for the account and transaction reads ([#10486](https://github.com/JiRaska/open-bank-oss/issues/10486) batch 5) ([#10549](https://github.com/JiRaska/open-bank-oss/issues/10549)) ([f1fe313](https://github.com/JiRaska/open-bank-oss/commit/f1fe313996eeecb9a83ae2a6405c340dcadeeaaa))

## [0.13.1](https://github.com/JiRaska/open-bank-oss/compare/billing-service-v0.13.0...billing-service-v0.13.1) (2026-09-13)


### Bug Fixes

* **billing:** guard billing_outbox created_at plausibility at INSERT ([#9300](https://github.com/JiRaska/open-bank-oss/issues/9300)) ([fa44aa2](https://github.com/JiRaska/open-bank-oss/commit/fa44aa2ad8483db20cf4dc68b7a4c54207332857))

## [0.13.0](https://github.com/JiRaska/open-bank-oss/compare/billing-service-v0.12.0...billing-service-v0.13.0) (2026-09-01)


### Features

* **billing:** expose pending approvals in unified inbox ([#7034](https://github.com/JiRaska/open-bank-oss/issues/7034)) ([234f53f](https://github.com/JiRaska/open-bank-oss/commit/234f53f7fe84db29ab40b5ed9d25b9439f99f273))

## [0.12.0](https://github.com/JiRaska/open-bank-oss/compare/billing-service-v0.11.0...billing-service-v0.12.0) (2026-08-24)


### Features

* **libs:** persist synthetic outbox taint ([#6731](https://github.com/JiRaska/open-bank-oss/issues/6731)) ([f8d165d](https://github.com/JiRaska/open-bank-oss/commit/f8d165dd695cc63ad0181ac97f4303b26c4ded18))

## [0.11.0](https://github.com/JiRaska/open-bank-oss/compare/billing-service-v0.10.2...billing-service-v0.11.0) (2026-08-24)


### Features

* **testing:** enforce synthetic taint REST boundaries ([#6724](https://github.com/JiRaska/open-bank-oss/issues/6724)) ([569c856](https://github.com/JiRaska/open-bank-oss/commit/569c85624aa3d6f1933865ae7ebcb69589d7d60d))

## [0.10.2](https://github.com/JiRaska/open-bank-oss/compare/billing-service-v0.10.1...billing-service-v0.10.2) (2026-08-22)


### Bug Fixes

* **card-issuance:** alert on dead-lettered outbox rows and add an operator requeue path ([#4308](https://github.com/JiRaska/open-bank-oss/issues/4308)) ([c666a4d](https://github.com/JiRaska/open-bank-oss/commit/c666a4deae12d1025722647e4813e9ccd0d86944))

## [0.10.1](https://github.com/JiRaska/open-bank-oss/compare/billing-service-v0.10.0...billing-service-v0.10.1) (2026-08-19)


### Bug Fixes

* **billing:** escape billing_outbox JSON payloads via Jackson, not string concat ([#5642](https://github.com/JiRaska/open-bank-oss/issues/5642)) ([acb86e6](https://github.com/JiRaska/open-bank-oss/commit/acb86e6a72a3fd59a87066846d781e10f140e206)), closes [#4701](https://github.com/JiRaska/open-bank-oss/issues/4701)

## [0.10.0](https://github.com/JiRaska/open-bank-oss/compare/billing-service-v0.9.1...billing-service-v0.10.0) (2026-08-18)


### Features

* **ci:** isolate provider-pact verification from main-push build (ADR-0250 Phase 2) ([#5462](https://github.com/JiRaska/open-bank-oss/issues/5462)) ([deca231](https://github.com/JiRaska/open-bank-oss/commit/deca23153b0785265e421fa3c86bde64bf80f222))


### Bug Fixes

* **libs-runtime:** switch AbstractOutboxDispatcher.metrics to constructor injection ([#5199](https://github.com/JiRaska/open-bank-oss/issues/5199)) ([1d07563](https://github.com/JiRaska/open-bank-oss/commit/1d075635ef70004e8b9b50475cd97aa31c9beafd)), closes [#5128](https://github.com/JiRaska/open-bank-oss/issues/5128)

## [0.9.1](https://github.com/JiRaska/open-bank-oss/compare/billing-service-v0.9.0...billing-service-v0.9.1) (2026-08-17)


### Bug Fixes

* **libs-domain:** read markFailed's persisted status instead of predicting it ([#5203](https://github.com/JiRaska/open-bank-oss/issues/5203)) ([14fae69](https://github.com/JiRaska/open-bank-oss/commit/14fae6995e78bfa47f18aba75a6da056b2f62a7a)), closes [#5128](https://github.com/JiRaska/open-bank-oss/issues/5128)

## [0.9.0](https://github.com/JiRaska/open-bank-oss/compare/billing-service-v0.8.3...billing-service-v0.9.0) (2026-08-16)


### Features

* **billing-service:** add annual fee-summary aggregation for PAD Art. 5 statements ([#4129](https://github.com/JiRaska/open-bank-oss/issues/4129)) ([4bd9985](https://github.com/JiRaska/open-bank-oss/commit/4bd99857de524920066b99201c216476d1255408))

## [0.8.3](https://github.com/JiRaska/open-bank-oss/compare/billing-service-v0.8.2...billing-service-v0.8.3) (2026-08-02)


### Bug Fixes

* **infra:** make the per-service Dockerfiles honest, and keep them that way ([#3392](https://github.com/JiRaska/open-bank-oss/issues/3392)) ([21f2ff4](https://github.com/JiRaska/open-bank-oss/commit/21f2ff497fffb782162a5f8333ac6fff97d6c171)), closes [#3016](https://github.com/JiRaska/open-bank-oss/issues/3016)

## [0.8.2](https://github.com/JiRaska/open-bank-oss/compare/billing-service-v0.8.1...billing-service-v0.8.2) (2026-08-02)


### Bug Fixes

* **billing:** validate fee query params instead of letting the schema reject them ([#3064](https://github.com/JiRaska/open-bank-oss/issues/3064)) ([0be78ce](https://github.com/JiRaska/open-bank-oss/commit/0be78ce4b5bbd8177715e3d409377355d7f2a3c7))

## [0.8.1](https://github.com/JiRaska/open-bank-oss/compare/billing-service-v0.8.0...billing-service-v0.8.1) (2026-08-01)


### Bug Fixes

* **approvals:** a null JSON body on the four-eyes decide endpoint returned 500 ([#3029](https://github.com/JiRaska/open-bank-oss/issues/3029)) ([#3032](https://github.com/JiRaska/open-bank-oss/issues/3032)) ([36ff2ac](https://github.com/JiRaska/open-bank-oss/commit/36ff2ac571df954a408f80fa7d661967953d6144))

## [0.8.0](https://github.com/JiRaska/open-bank-oss/compare/billing-service-v0.7.0...billing-service-v0.8.0) (2026-07-31)


### Features

* **finops:** route all four product-catalog callers through the KEDA interceptor ([#2699](https://github.com/JiRaska/open-bank-oss/issues/2699)) ([f603f4d](https://github.com/JiRaska/open-bank-oss/commit/f603f4d7d590200bb03bf97d83e36880ac74c862))

## [0.7.0](https://github.com/JiRaska/open-bank-oss/compare/billing-service-v0.6.6...billing-service-v0.7.0) (2026-07-26)


### Features

* **ledger:** register workflow-liveness gauges on the money-path schedulers ([#2488](https://github.com/JiRaska/open-bank-oss/issues/2488)) ([d0332b4](https://github.com/JiRaska/open-bank-oss/commit/d0332b4201aa965504c9f2494a5b8e1639c25ec5)), closes [#2239](https://github.com/JiRaska/open-bank-oss/issues/2239)

## [0.6.6](https://github.com/JiRaska/open-bank-oss/compare/billing-service-v0.6.5...billing-service-v0.6.6) (2026-07-25)


### Bug Fixes

* **billing:** run the monthly cycle sweep on a Vert.x context ([#2187](https://github.com/JiRaska/open-bank-oss/issues/2187)) ([#2194](https://github.com/JiRaska/open-bank-oss/issues/2194)) ([8477733](https://github.com/JiRaska/open-bank-oss/commit/847773329cb2b2ddfb7c7999d1f348e087bcf176))

## [0.6.5](https://github.com/JiRaska/open-bank-oss/compare/billing-service-v0.6.4...billing-service-v0.6.5) (2026-07-19)


### Bug Fixes

* **billing:** self-heal the reactive pg pool so a DB blip can't wedge the service ([#1683](https://github.com/JiRaska/open-bank-oss/issues/1683)) ([3dde5bf](https://github.com/JiRaska/open-bank-oss/commit/3dde5bf5304e68cdfcdee0e8be8b4301ed89da1a))

## [0.6.4](https://github.com/JiRaska/open-bank-oss/compare/billing-service-v0.6.3...billing-service-v0.6.4) (2026-07-18)


### Bug Fixes

* **billing:** add missing quarkus-opentelemetry extension ([#1668](https://github.com/JiRaska/open-bank-oss/issues/1668)) ([12ccaa6](https://github.com/JiRaska/open-bank-oss/commit/12ccaa69daad6dba1f94e101eabc61f02ff3bc34)), closes [#669](https://github.com/JiRaska/open-bank-oss/issues/669)

## [0.6.3](https://github.com/JiRaska/open-bank-oss/compare/billing-service-v0.6.2...billing-service-v0.6.3) (2026-07-17)


### Bug Fixes

* **billing:** atomic FOR UPDATE SKIP LOCKED outbox claim ([#1201](https://github.com/JiRaska/open-bank-oss/issues/1201)) ([#1462](https://github.com/JiRaska/open-bank-oss/issues/1462)) ([f92d245](https://github.com/JiRaska/open-bank-oss/commit/f92d2458f9835a2147c467bf4229a0be57ade351))

## [0.6.2](https://github.com/JiRaska/open-bank-oss/compare/billing-service-v0.6.1...billing-service-v0.6.2) (2026-07-14)


### Bug Fixes

* **billing:** fail closed when product-catalog read fails during fee assessment ([#1002](https://github.com/JiRaska/open-bank-oss/issues/1002)) ([1b85f39](https://github.com/JiRaska/open-bank-oss/commit/1b85f39d20458f210e720f00f5cf9ff3c79581f4))

## [0.6.1](https://github.com/JiRaska/open-bank-oss/compare/billing-service-v0.6.0...billing-service-v0.6.1) (2026-07-12)


### Bug Fixes

* **billing,ledger:** unusable fee GL accounts + add ledger pact coverage ([#468](https://github.com/JiRaska/open-bank-oss/issues/468)) ([#859](https://github.com/JiRaska/open-bank-oss/issues/859)) ([3583372](https://github.com/JiRaska/open-bank-oss/commit/3583372f76f5093516289108aa5f248dd481d35e))

## [0.6.0](https://github.com/JiRaska/open-bank-oss/compare/billing-service-v0.5.3...billing-service-v0.6.0) (2026-07-11)


### Features

* **billing:** discover the billing-cycle account batch from account-service (ADR-0143) ([#736](https://github.com/JiRaska/open-bank-oss/issues/736)) ([a7df550](https://github.com/JiRaska/open-bank-oss/commit/a7df55001281edeabb2a6754bb163c653439c61a)), closes [#548](https://github.com/JiRaska/open-bank-oss/issues/548)
* **billing:** propagate a service token to product-catalog ([#401](https://github.com/JiRaska/open-bank-oss/issues/401) rollout) ([#744](https://github.com/JiRaska/open-bank-oss/issues/744)) ([20293ee](https://github.com/JiRaska/open-bank-oss/commit/20293ee05c8f3becc0bba8ad6b6ad4f31d47bfee))

## [0.5.3](https://github.com/JiRaska/open-bank-oss/compare/billing-service-v0.5.2...billing-service-v0.5.3) (2026-07-09)


### Bug Fixes

* **simulation:** re-validate balance across interleaved DST scenarios ([#672](https://github.com/JiRaska/open-bank-oss/issues/672)) ([1a868b1](https://github.com/JiRaska/open-bank-oss/commit/1a868b121473f3838fd294538267d26ff1a2ccac))

## [0.5.2](https://github.com/JiRaska/open-bank-oss/compare/billing-service-v0.5.1...billing-service-v0.5.2) (2026-07-08)


### Security

* **billing:** inline log sanitization so CodeQL actually recognizes it ([#597](https://github.com/JiRaska/open-bank-oss/issues/597)) ([f28d932](https://github.com/JiRaska/open-bank-oss/commit/f28d9320fdd0ca0c2ebabae86dedadb8b87be048))

## [0.5.1](https://github.com/JiRaska/open-bank-oss/compare/billing-service-v0.5.0...billing-service-v0.5.1) (2026-07-08)


### Security

* **billing:** sanitize logged values (CodeQL java/log-injection) ([#588](https://github.com/JiRaska/open-bank-oss/issues/588)) ([060b5f6](https://github.com/JiRaska/open-bank-oss/commit/060b5f697ee4ed3d3aa22f2072b1388d2a3d6c6b))

## [0.5.0](https://github.com/JiRaska/open-bank-oss/compare/billing-service-v0.4.2...billing-service-v0.5.0) (2026-07-08)


### Features

* **billing:** ledger fee posting via outbox, four-eyes, DST invariant ([#549](https://github.com/JiRaska/open-bank-oss/issues/549)) ([3eb8fc1](https://github.com/JiRaska/open-bank-oss/commit/3eb8fc191f31649434e786b0bae3afe6e4008fbe))

## [0.4.2](https://github.com/JiRaska/open-bank-oss/compare/billing-service-v0.4.1...billing-service-v0.4.2) (2026-07-07)


### Bug Fixes

* **account:** ktlintFormat AccountServiceLifecycleTest — Fleet lint red on main ([#480](https://github.com/JiRaska/open-bank-oss/issues/480)) ([37d303e](https://github.com/JiRaska/open-bank-oss/commit/37d303ef3e804f4cc30b79d8f0632ccfc2d942e7)), closes [#479](https://github.com/JiRaska/open-bank-oss/issues/479)

## [0.4.1](https://github.com/JiRaska/open-bank-oss/compare/billing-service-v0.4.0...billing-service-v0.4.1) (2026-07-07)


### Security

* **billing:** enforce OPA authorization on billing endpoints (ADR-0034 Phase 5) ([#391](https://github.com/JiRaska/open-bank-oss/issues/391)) ([525be76](https://github.com/JiRaska/open-bank-oss/commit/525be76cd8fbbe136e2f6f72e676fd420988cc43)), closes [#266](https://github.com/JiRaska/open-bank-oss/issues/266)

## [0.4.0](https://github.com/JiRaska/open-bank-oss/compare/billing-service-v0.3.0...billing-service-v0.4.0) (2026-07-03)


### Features

* **billing:** wire OPA authorization onto the fee-assessment endpoint ([#179](https://github.com/JiRaska/open-bank-oss/issues/179)) ([6879d9a](https://github.com/JiRaska/open-bank-oss/commit/6879d9a26e33d9aa4d2158f302c4db02828e431a))


### Security

* **docker-svc:** pin all Dockerfile base images to digest (Scorecard Pinned-Dependencies) ([#103](https://github.com/JiRaska/open-bank-oss/issues/103)) ([27c2dab](https://github.com/JiRaska/open-bank-oss/commit/27c2dabe6b9f9440532edf29a73c6e48e677206b))

## [0.3.0](https://github.com/JiRaska/open-bank-oss/compare/billing-service-v0.2.0...billing-service-v0.3.0) (2026-06-30)


### Features

* **billing:** Dockerfile + GitOps manifests — sandbox deploy (ADR-0143 phase 2c) ([#2813](https://github.com/JiRaska/open-bank-oss/issues/2813)) ([8c00ef9](https://github.com/JiRaska/open-bank-oss/commit/8c00ef9c4e806ead755bc59c42080a9c870541a4))

## [0.2.0](https://github.com/JiRaska/open-bank-oss/compare/billing-service-v0.1.0...billing-service-v0.2.0) (2026-06-30)


### Features

* **billing-service:** ADR-0143 phase 2b — fee assessment skeleton (money-path) ([#2756](https://github.com/JiRaska/open-bank-oss/issues/2756)) ([1250001](https://github.com/JiRaska/open-bank-oss/commit/1250001d86628b7600d23416084eb41062cde813))
* **billing-service:** ADR-0143 phase 2c (read path) — live fee assessment, dry-run ([#2770](https://github.com/JiRaska/open-bank-oss/issues/2770)) ([958b302](https://github.com/JiRaska/open-bank-oss/commit/958b302f28ad9779136af7bb25c6e8d484081561))


### Bug Fixes

* **admin-ui:** build deps+build stages on native arch to avoid QEMU SIGILL on x86 ([#2344](https://github.com/JiRaska/open-bank-oss/issues/2344)) ([b6fb6d5](https://github.com/JiRaska/open-bank-oss/commit/b6fb6d5a86a040f0dcc5f489d0b4c8d778c6ec50))
* **admin-ui:** build deps+build stages on native arch to avoid QEMU SIGILL on x86 ([#2358](https://github.com/JiRaska/open-bank-oss/issues/2358)) ([fab840a](https://github.com/JiRaska/open-bank-oss/commit/fab840aafcbc7b63782c8709f9d1bb34e3f4b0cd))
* **customer-edge:** add per-party rate-limit config key (ADR-0132) ([#2501](https://github.com/JiRaska/open-bank-oss/issues/2501)) ([213f528](https://github.com/JiRaska/open-bank-oss/commit/213f52818238585840a7dd18ad98066aebd135bb))
* **notification:** ROLE_CUSTOMER on DELETE, lastUsedAt sweep, IDOR scope ([#2485](https://github.com/JiRaska/open-bank-oss/issues/2485) follow-up) ([#2490](https://github.com/JiRaska/open-bank-oss/issues/2490)) ([4277222](https://github.com/JiRaska/open-bank-oss/commit/4277222937a768f0c3890ed7f57757d726ffa8a5))
* **release:** restore transaction-service entry in release-please manifest ([#2351](https://github.com/JiRaska/open-bank-oss/issues/2351)) ([7694897](https://github.com/JiRaska/open-bank-oss/commit/7694897b8f282fdd529175d24e0cb56139655839)), closes [#2342](https://github.com/JiRaska/open-bank-oss/issues/2342)
