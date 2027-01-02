# Changelog

## [0.53.0](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.52.1...account-service-v0.53.0) (2027-01-02)


### Features

* **account:** report who filed a protected-account request in its detail ([#21042](https://github.com/JiRaska/open-bank-oss/issues/21042)) ([2d72f2d](https://github.com/JiRaska/open-bank-oss/commit/2d72f2d8703b8675c0c70d67b768c26d402eefd7))


### Bug Fixes

* **observability:** report lost product shadow evidence from account and lending ([#21145](https://github.com/JiRaska/open-bank-oss/issues/21145)) ([bb157b9](https://github.com/JiRaska/open-bank-oss/commit/bb157b98fa09b7a6fad31bb647c638c438098b8b))

## [0.52.1](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.52.0...account-service-v0.52.1) (2027-01-01)


### Security

* **account:** compare the token subject in protected-account approvals ([#20910](https://github.com/JiRaska/open-bank-oss/issues/20910)) ([8344fd3](https://github.com/JiRaska/open-bank-oss/commit/8344fd3fa90b6b5832eaca52c31f615521481388))

## [0.52.0](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.51.1...account-service-v0.52.0) (2026-12-31)


### Features

* **account:** reserve per-payment and daily limits across payment rails ([#20698](https://github.com/JiRaska/open-bank-oss/issues/20698)) ([8d3c3ea](https://github.com/JiRaska/open-bank-oss/commit/8d3c3ea4b6cea7480e7e9b2752024afde880cd8e))

## [0.51.1](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.51.0...account-service-v0.51.1) (2026-12-28)


### Security

* **account:** accept a legal-process-verified admin elevation in account and balance ([#20558](https://github.com/JiRaska/open-bank-oss/issues/20558)) ([eb37b9d](https://github.com/JiRaska/open-bank-oss/commit/eb37b9d5a4f3e7054005e2625e9b6d117f4a9d00))

## [0.51.0](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.50.3...account-service-v0.51.0) (2026-12-27)


### Features

* **account:** count the standing that account reads return ([#20631](https://github.com/JiRaska/open-bank-oss/issues/20631)) ([53a7077](https://github.com/JiRaska/open-bank-oss/commit/53a70777d89056594d07b4ad9e8ae41a22febd34))

## [0.50.3](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.50.2...account-service-v0.50.3) (2026-12-26)


### Bug Fixes

* **account:** connect the restriction coverage Admin client over mTLS ([#20383](https://github.com/JiRaska/open-bank-oss/issues/20383)) ([e30e267](https://github.com/JiRaska/open-bank-oss/commit/e30e2674c117beffdf835a94e2d8d96062d7321c))
* **notification:** use one customer-safe text for account restrictions ([#20415](https://github.com/JiRaska/open-bank-oss/issues/20415)) ([4c9192b](https://github.com/JiRaska/open-bank-oss/commit/4c9192b286c105e62f1604282b696db7f56a4be6))

## [0.50.2](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.50.1...account-service-v0.50.2) (2026-12-23)


### Bug Fixes

* **account:** refuse a customer-edge proposal list that omits the party header ([#20249](https://github.com/JiRaska/open-bank-oss/issues/20249)) ([33750f5](https://github.com/JiRaska/open-bank-oss/commit/33750f5819d31adf3c74ebd434a30d03b421dbf3))
* **account:** run profile tests in a fresh JVM per class ([#20242](https://github.com/JiRaska/open-bank-oss/issues/20242)) ([679c060](https://github.com/JiRaska/open-bank-oss/commit/679c0604c50fb23c256a9b8aef7fcadf2023ea9e))

## [0.50.1](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.50.0...account-service-v0.50.1) (2026-12-23)


### Bug Fixes

* **party:** refuse to merge a party with a protected-account request in progress ([#20215](https://github.com/JiRaska/open-bank-oss/issues/20215)) ([77ad3aa](https://github.com/JiRaska/open-bank-oss/commit/77ad3aa72bb4d45cc3b943a7c7956d4316eed54e))

## [0.50.0](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.49.0...account-service-v0.50.0) (2026-12-22)


### Features

* **product-catalog:** approve governed country-pack manifests behind passport grants ([#18626](https://github.com/JiRaska/open-bank-oss/issues/18626)) ([ce7150b](https://github.com/JiRaska/open-bank-oss/commit/ce7150b514e9f5b5d64625a9d78b838e85712eb5))

## [0.49.0](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.48.0...account-service-v0.49.0) (2026-12-19)


### Features

* **customer-edge:** show the debtor their own protected-account status ([#18797](https://github.com/JiRaska/open-bank-oss/issues/18797)) ([deb6cde](https://github.com/JiRaska/open-bank-oss/commit/deb6cde2adfa5694ee8b16f72d7fb335c242454d))
* **interest:** accept the v2 product IR key and refuse unclassified IR keys at boot ([#19441](https://github.com/JiRaska/open-bank-oss/issues/19441)) ([51ceec0](https://github.com/JiRaska/open-bank-oss/commit/51ceec00fd2eb97c268bc2c418c5a986095a9bab))

## [0.48.0](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.47.0...account-service-v0.48.0) (2026-12-19)


### Features

* **account:** protected-account status read and front-line client-document hand-over ([#18800](https://github.com/JiRaska/open-bank-oss/issues/18800)) ([2fa8b37](https://github.com/JiRaska/open-bank-oss/commit/2fa8b373b739421edc09d38178ba647f361e7dcf))

## [0.47.0](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.46.0...account-service-v0.47.0) (2026-12-19)


### Features

* **account:** pin the protected-account offering through the v2 catalog ([#19276](https://github.com/JiRaska/open-bank-oss/issues/19276)) ([d27bab9](https://github.com/JiRaska/open-bank-oss/commit/d27bab90c79bd26bdccc16cd7b458374afc08d14))

## [0.46.0](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.45.1...account-service-v0.46.0) (2026-12-18)


### Features

* **libs,account:** accept the v2 product IR key and enforce its ML-DSA-87 half (ADR-0403 D5) ([#19237](https://github.com/JiRaska/open-bank-oss/issues/19237)) ([161dc9d](https://github.com/JiRaska/open-bank-oss/commit/161dc9df6b3ad1f3d7764350fc5f6c4f115c6b4c))

## [0.45.1](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.45.0...account-service-v0.45.1) (2026-12-17)


### Bug Fixes

* **account:** align cursor pagination with the served contract ([#19163](https://github.com/JiRaska/open-bank-oss/issues/19163)) ([2e606fd](https://github.com/JiRaska/open-bank-oss/commit/2e606fdce6b580aed58b8501899fe0a7202fbf89))

## [0.45.0](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.44.0...account-service-v0.45.0) (2026-12-16)


### Features

* **account:** let front-line staff file and read protected-account requests ([#18793](https://github.com/JiRaska/open-bank-oss/issues/18793)) ([605785d](https://github.com/JiRaska/open-bank-oss/commit/605785dc92080ad94adc1a1309d30222f955b931))

## [0.44.0](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.43.2...account-service-v0.44.0) (2026-12-15)


### Features

* **account:** protected-account re-designation and request queue ([#18774](https://github.com/JiRaska/open-bank-oss/issues/18774)) ([4bae258](https://github.com/JiRaska/open-bank-oss/commit/4bae258ef5255a986020d26a4a31914a1ddc4ef7))

## [0.43.2](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.43.1...account-service-v0.43.2) (2026-12-15)


### Bug Fixes

* **account:** select a currency pocket for balance reads ([#18917](https://github.com/JiRaska/open-bank-oss/issues/18917)) ([56bcd9b](https://github.com/JiRaska/open-bank-oss/commit/56bcd9b735c078d48cf585cd3ef502aadc9b652b))

## [0.43.1](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.43.0...account-service-v0.43.1) (2026-12-14)


### Bug Fixes

* **account:** exclude the sandbox transfer fixture from the welcome bonus ([#18888](https://github.com/JiRaska/open-bank-oss/issues/18888)) ([5ef6162](https://github.com/JiRaska/open-bank-oss/commit/5ef6162545ac14308736410e5333dd6e4d84b258))

## [0.43.0](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.42.0...account-service-v0.43.0) (2026-12-13)


### Features

* **account:** product-IR onOpen decision-mode ir (off by default) ([#18742](https://github.com/JiRaska/open-bank-oss/issues/18742)) ([9cffdc2](https://github.com/JiRaska/open-bank-oss/commit/9cffdc29235097099bb864440a640ebac265546d))

## [0.42.0](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.41.5...account-service-v0.42.0) (2026-12-13)


### Features

* **account:** shadow-compare openings with the product IR onOpen hook ([#18618](https://github.com/JiRaska/open-bank-oss/issues/18618)) ([c2f706b](https://github.com/JiRaska/open-bank-oss/commit/c2f706b9fe2b157f412c558c4dfc4ed92f84a5be))

## [0.41.5](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.41.4...account-service-v0.41.5) (2026-12-12)


### Bug Fixes

* **account:** fail closed on restriction barrier outages ([#18548](https://github.com/JiRaska/open-bank-oss/issues/18548)) ([8169040](https://github.com/JiRaska/open-bank-oss/commit/816904065edb2b6188341bcd0bef36abbaa15750))

## [0.41.4](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.41.3...account-service-v0.41.4) (2026-12-10)


### Bug Fixes

* **account:** revalidate protected-account court evidence ([#18440](https://github.com/JiRaska/open-bank-oss/issues/18440)) ([9cb57f5](https://github.com/JiRaska/open-bank-oss/commit/9cb57f5eb2ae954785791aec36f88b55428d0338))

## [0.41.3](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.41.2...account-service-v0.41.3) (2026-12-08)


### Bug Fixes

* **fleet:** apply trace sampling ratios (batch 2 of 19) ([#18367](https://github.com/JiRaska/open-bank-oss/issues/18367)) ([44409f6](https://github.com/JiRaska/open-bank-oss/commit/44409f6e92ffd1f69f46538708a24f22ca68f42d))

## [0.41.2](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.41.1...account-service-v0.41.2) (2026-12-05)


### Security

* **account:** scope party list and IBAN search to the customer ([#18224](https://github.com/JiRaska/open-bank-oss/issues/18224)) ([e172c39](https://github.com/JiRaska/open-bank-oss/commit/e172c390834195d7b9dfba17954b0757996c499b))

## [0.41.1](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.41.0...account-service-v0.41.1) (2026-12-05)


### Security

* **account:** fail closed when customer-edge calls without party header ([#17849](https://github.com/JiRaska/open-bank-oss/issues/17849)) ([c3f7cd3](https://github.com/JiRaska/open-bank-oss/commit/c3f7cd3f91a0b43fbd80b3231f74eb1d7a1a5cd8))

## [0.41.0](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.40.0...account-service-v0.41.0) (2026-11-23)


### Features

* **account,product-catalog:** pin immutable account booking context from passport receipts ([#16679](https://github.com/JiRaska/open-bank-oss/issues/16679)) ([35b4d0d](https://github.com/JiRaska/open-bank-oss/commit/35b4d0d5a2cc058bdb05182b2328a5786109b844))

## [0.40.0](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.39.1...account-service-v0.40.0) (2026-11-22)


### Features

* **lending:** enforce catalogue market scope at domestic application ([#16408](https://github.com/JiRaska/open-bank-oss/issues/16408)) ([8bc49c9](https://github.com/JiRaska/open-bank-oss/commit/8bc49c9dadafc7e859d4173f75914545d02331e0))

## [0.39.1](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.39.0...account-service-v0.39.1) (2026-11-16)


### Bug Fixes

* **account,agent,aml:** reload outbound mTLS client certificates ([#16411](https://github.com/JiRaska/open-bank-oss/issues/16411)) ([13b220e](https://github.com/JiRaska/open-bank-oss/commit/13b220ea13a8f2ab089bb698d6e36bbb0d1a01de))

## [0.39.0](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.38.0...account-service-v0.39.0) (2026-11-13)


### Features

* **account:** serve the grant facts a rail decides authority from (ADR-0375 D1) ([#15948](https://github.com/JiRaska/open-bank-oss/issues/15948)) ([36ce5bb](https://github.com/JiRaska/open-bank-oss/commit/36ce5bb4cc46f8dbcb919fa13d1f68750011bd3e))

## [0.38.0](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.37.0...account-service-v0.38.0) (2026-11-13)


### Features

* **account:** expose account standing and freeze a party's accounts when it loses standing (ADR-0374 step A2) ([#15745](https://github.com/JiRaska/open-bank-oss/issues/15745)) ([bc2ad95](https://github.com/JiRaska/open-bank-oss/commit/bc2ad959361d552dc856c7f06be71f436c66caeb))

## [0.37.0](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.36.1...account-service-v0.37.0) (2026-11-12)


### Features

* **account:** serve the GSFT deposit roster as of a Czech date ([#15652](https://github.com/JiRaska/open-bank-oss/issues/15652)) ([c68575d](https://github.com/JiRaska/open-bank-oss/commit/c68575daf7fe2e346e97951c22e2ac4fdbc04340))

## [0.36.1](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.36.0...account-service-v0.36.1) (2026-10-30)


### Bug Fixes

* **account:** preserve cursor order across account types ([#14233](https://github.com/JiRaska/open-bank-oss/issues/14233)) ([ce83d41](https://github.com/JiRaska/open-bank-oss/commit/ce83d41d60edf8991e2f88318738aee2c1e44e7f))


### Security

* **account:** enforce bearer while preserving public metadata ([#14262](https://github.com/JiRaska/open-bank-oss/issues/14262)) ([3a3a2ce](https://github.com/JiRaska/open-bank-oss/commit/3a3a2ced5b4aaf19ca84430f6c5481b4ba7e378c))

## [0.36.0](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.35.1...account-service-v0.36.0) (2026-10-29)


### Features

* **account:** pin the published product revision at account opening (ADR-0341, ADR-0352 phase 3) ([#13869](https://github.com/JiRaska/open-bank-oss/issues/13869)) ([9e34827](https://github.com/JiRaska/open-bank-oss/commit/9e348271857e1b6c63942c46496c7630ab71de37))

## [0.35.1](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.35.0...account-service-v0.35.1) (2026-10-19)


### Bug Fixes

* **account:** preserve booking proof across transaction client consumers ([#13222](https://github.com/JiRaska/open-bank-oss/issues/13222)) ([427ce5a](https://github.com/JiRaska/open-bank-oss/commit/427ce5a055719d8e5f0cc805f44b581b9bf5c55f))

## [0.35.0](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.34.3...account-service-v0.35.0) (2026-10-16)


### Features

* **approval:** ADR-0227 D1 canonical ApprovalItem + D3 inbox amount/risk/age filters ([#12768](https://github.com/JiRaska/open-bank-oss/issues/12768)) ([5cc84e1](https://github.com/JiRaska/open-bank-oss/commit/5cc84e195a86d8453e3af84d73d70329940cd006))

## [0.34.3](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.34.2...account-service-v0.34.3) (2026-10-14)


### Bug Fixes

* audit follow-ups 4-12 — live rules.yaml reads, timeout/pool gates, ADR staleness gate, coverage floors ([#12773](https://github.com/JiRaska/open-bank-oss/issues/12773)) ([09377e6](https://github.com/JiRaska/open-bank-oss/commit/09377e6fe51a06df94b5ad8040c5cc1478c3d416))

## [0.34.2](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.34.1...account-service-v0.34.2) (2026-10-12)


### Security

* **account:** authenticate the API by bearer only on the mTLS listener ([#12528](https://github.com/JiRaska/open-bank-oss/issues/12528)) ([d45b332](https://github.com/JiRaska/open-bank-oss/commit/d45b3322edb6c06f6cd8b27981ef78c531a277d9))

## [0.34.1](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.34.0...account-service-v0.34.1) (2026-10-11)


### Security

* **sca:** scoped downstream access for pension-service (ADR-0335) ([#12419](https://github.com/JiRaska/open-bank-oss/issues/12419)) ([21bb0e9](https://github.com/JiRaska/open-bank-oss/commit/21bb0e9d2a9e44394ec9bb1d6eac8ca7f80556a0))

## [0.34.0](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.33.2...account-service-v0.34.0) (2026-10-09)


### Features

* **libs:** purge SENT outbox rows fleet-wide with one shared retention job ([#11899](https://github.com/JiRaska/open-bank-oss/issues/11899)) ([b322ed7](https://github.com/JiRaska/open-bank-oss/commit/b322ed7116137ecc8f132dc79cd79444c995bb2f))

## [0.33.2](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.33.1...account-service-v0.33.2) (2026-10-07)


### Bug Fixes

* **approval:** preserve verified maker actor kind ([#12159](https://github.com/JiRaska/open-bank-oss/issues/12159)) ([74cba34](https://github.com/JiRaska/open-bank-oss/commit/74cba348b75c0b318902c033bf81356ddba32393))

## [0.33.1](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.33.0...account-service-v0.33.1) (2026-10-03)


### Bug Fixes

* **libs:** scope idempotency keys per service and caller ([#11677](https://github.com/JiRaska/open-bank-oss/issues/11677)) ([f3a062a](https://github.com/JiRaska/open-bank-oss/commit/f3a062aba3d89a07d4a36b5118b1fda6d3012a93))

## [0.33.0](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.32.1...account-service-v0.33.0) (2026-10-02)


### Features

* **account:** project immutable approval group revisions ([#9430](https://github.com/JiRaska/open-bank-oss/issues/9430)) ([e3ce14c](https://github.com/JiRaska/open-bank-oss/commit/e3ce14c1ac20913dffc98494f1921dc07d3ad0e1))

## [0.32.1](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.32.0...account-service-v0.32.1) (2026-10-02)


### Security

* **account:** block account opening on every screening status but CLEAR and WHITELISTED ([#11640](https://github.com/JiRaska/open-bank-oss/issues/11640)) ([6aa3e47](https://github.com/JiRaska/open-bank-oss/commit/6aa3e4700c3d721dd2aa3e39c426add082c9f081))

## [0.32.0](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.31.5...account-service-v0.32.0) (2026-09-28)


### Features

* **account:** bind Idempotency-Key to a request fingerprint ([#10953](https://github.com/JiRaska/open-bank-oss/issues/10953)) ([165384d](https://github.com/JiRaska/open-bank-oss/commit/165384de33b027af7312e35a3163a20e527d00bb))

## [0.31.5](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.31.4...account-service-v0.31.5) (2026-09-27)


### Bug Fixes

* **libs:** remove duplicate UnauthorizedException mappers; add unused 404/409 bases ([#10923](https://github.com/JiRaska/open-bank-oss/issues/10923)) ([33ff330](https://github.com/JiRaska/open-bank-oss/commit/33ff330630515a4919ca6f15bfc9b8ce3cc6d1f9))

## [0.31.4](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.31.3...account-service-v0.31.4) (2026-09-26)


### Security

* **fleet:** scope OIDC TLS verification=none to %dev in 23 money-path services ([#10869](https://github.com/JiRaska/open-bank-oss/issues/10869)) ([5bfbdb1](https://github.com/JiRaska/open-bank-oss/commit/5bfbdb1f53fdc9a72b2e2812548537d5840fbe68))

## [0.31.3](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.31.2...account-service-v0.31.3) (2026-09-21)


### Security

* **transaction:** own M2M identities for six money-path writers ([#10486](https://github.com/JiRaska/open-bank-oss/issues/10486) batch 1) ([#10513](https://github.com/JiRaska/open-bank-oss/issues/10513)) ([5d5a109](https://github.com/JiRaska/open-bank-oss/commit/5d5a109bdcd8e4d2b9dc73ff161dd6638ff5aaa5))

## [0.31.2](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.31.1...account-service-v0.31.2) (2026-09-21)


### Bug Fixes

* **infra:** keep the plain-HTTP port on the seven mTLS listeners ([#10505](https://github.com/JiRaska/open-bank-oss/issues/10505)) ([2f0da4f](https://github.com/JiRaska/open-bank-oss/commit/2f0da4f5eab5e886f77605a2cb1b235c115f271c))

## [0.31.1](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.31.0...account-service-v0.31.1) (2026-09-20)


### Security

* **infra:** complete the east-west mTLS wiring — bake client-auth at build time ([#10441](https://github.com/JiRaska/open-bank-oss/issues/10441)) ([7446e9b](https://github.com/JiRaska/open-bank-oss/commit/7446e9bd176e2c41aa18ea835fc6808443e0338a)), closes [#10383](https://github.com/JiRaska/open-bank-oss/issues/10383)

## [0.31.0](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.30.1...account-service-v0.31.0) (2026-09-20)


### Features

* **account:** open the business current account when a business party activates ([#10374](https://github.com/JiRaska/open-bank-oss/issues/10374)) ([e204c40](https://github.com/JiRaska/open-bank-oss/commit/e204c405f782ed0820e546eb6925fd8e89fa42be))

## [0.30.1](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.30.0...account-service-v0.30.1) (2026-09-20)


### Bug Fixes

* **sca:** add an mTLS listener and give account-service's SCA approval a URL and a bearer ([#10402](https://github.com/JiRaska/open-bank-oss/issues/10402)) ([99bf2e3](https://github.com/JiRaska/open-bank-oss/commit/99bf2e3acb7fde204fae95e322546cdea6031b44)), closes [#10383](https://github.com/JiRaska/open-bank-oss/issues/10383)

## [0.30.0](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.29.0...account-service-v0.30.0) (2026-09-17)


### Features

* **account:** open the business current account at digital onboarding ([#10173](https://github.com/JiRaska/open-bank-oss/issues/10173)) ([b8cbf1d](https://github.com/JiRaska/open-bank-oss/commit/b8cbf1d928d84ff360cf0560f2c7d725eb711dc7))

## [0.29.0](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.28.0...account-service-v0.29.0) (2026-09-13)


### Features

* **account:** authorize SCA-derived representatives ([#9405](https://github.com/JiRaska/open-bank-oss/issues/9405)) ([2dc9d72](https://github.com/JiRaska/open-bank-oss/commit/2dc9d72c10a87d2e9eb7b08e813d2bff75513eac))
* **account:** record the terms version a term deposit opens under ([#9263](https://github.com/JiRaska/open-bank-oss/issues/9263)) ([848d79e](https://github.com/JiRaska/open-bank-oss/commit/848d79e8e54ab1137cc8b8d603390cbc03388147))
* **delegation:** enforce organization grant authority ([#9522](https://github.com/JiRaska/open-bank-oss/issues/9522)) ([4f77c79](https://github.com/JiRaska/open-bank-oss/commit/4f77c792d4609251a843082b9ce0c8a09f1ad5ed))
* **delegation:** project approval policy to account ([#9401](https://github.com/JiRaska/open-bank-oss/issues/9401)) ([58e3bbd](https://github.com/JiRaska/open-bank-oss/commit/58e3bbd91b1691ad05a150b53e02a4f0f6fb4df4))


### Bug Fixes

* **account:** guard account_outbox created_at plausibility at INSERT ([#9291](https://github.com/JiRaska/open-bank-oss/issues/9291)) ([875cff3](https://github.com/JiRaska/open-bank-oss/commit/875cff3b949134b079e605a2d2ec5842a0d4b87f))
* **account:** publish EXPIRED on the withdrawal-proposal status filter ([#9669](https://github.com/JiRaska/open-bank-oss/issues/9669)) ([3890fd2](https://github.com/JiRaska/open-bank-oss/commit/3890fd2727857e516355dfc0cf8dd55b0bc3654c))
* **account:** replay-safe authorization grants + withdrawal proposals + ADR-0295 natural-key idempotency ([#8351](https://github.com/JiRaska/open-bank-oss/issues/8351)) ([#9063](https://github.com/JiRaska/open-bank-oss/issues/9063)) ([d65101b](https://github.com/JiRaska/open-bank-oss/commit/d65101bb1feea0f6a9f0bcf5a1c779f35d7288f1))

## [0.28.0](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.27.4...account-service-v0.28.0) (2026-09-08)


### Features

* **account:** show the owner everyone who can act on their account ([#8011](https://github.com/JiRaska/open-bank-oss/issues/8011)) ([b201a04](https://github.com/JiRaska/open-bank-oss/commit/b201a0415ccbfb6ba3f76532122f463259dab08e))
* **account:** tell the customer when their account opens, closes or is frozen ([#8469](https://github.com/JiRaska/open-bank-oss/issues/8469)) ([eaae2af](https://github.com/JiRaska/open-bank-oss/commit/eaae2af6548bba733575b161ab087be0661c77be))


### Bug Fixes

* **account:** map screening outcomes to 503/422 without leaking the match ([#8512](https://github.com/JiRaska/open-bank-oss/issues/8512)) ([#8712](https://github.com/JiRaska/open-bank-oss/issues/8712)) ([08e80e7](https://github.com/JiRaska/open-bank-oss/commit/08e80e7e8678fb587266afa64798afac1cc05001))
* **account:** render security-abort 401/403 as JSON + replay the anonymous pact ([#8852](https://github.com/JiRaska/open-bank-oss/issues/8852)) ([dbca79b](https://github.com/JiRaska/open-bank-oss/commit/dbca79b68be2abeed84aa69a277d7100b833ff63)), closes [#8803](https://github.com/JiRaska/open-bank-oss/issues/8803)
* **kafka:** resolve the 11 baselined auto.offset.reset config lies ([#8370](https://github.com/JiRaska/open-bank-oss/issues/8370)) ([#8860](https://github.com/JiRaska/open-bank-oss/issues/8860)) ([f328ebd](https://github.com/JiRaska/open-bank-oss/commit/f328ebdf265f2dd3dd90ad3db3d2a052eb657923))

## [0.27.4](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.27.3...account-service-v0.27.4) (2026-09-03)


### Bug Fixes

* **account:** entity createdAt/updatedAt defaults EPOCH → Instant.now() ([#8403](https://github.com/JiRaska/open-bank-oss/issues/8403)) ([c1a3953](https://github.com/JiRaska/open-bank-oss/commit/c1a3953bf54da88540b86f30418fedfdd0509a80))

## [0.27.3](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.27.2...account-service-v0.27.3) (2026-09-03)


### Bug Fixes

* **account:** revoking an unknown authorization answers 404, not 500 ([#8466](https://github.com/JiRaska/open-bank-oss/issues/8466)) ([909dee5](https://github.com/JiRaska/open-bank-oss/commit/909dee547a0bf602792adf60b9df91c28abe55be))

## [0.27.2](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.27.1...account-service-v0.27.2) (2026-09-03)


### Bug Fixes

* **account:** dead-letter into an explicit topic, not the shared implicit one ([#8304](https://github.com/JiRaska/open-bank-oss/issues/8304)) ([4faf359](https://github.com/JiRaska/open-bank-oss/commit/4faf359eb20c990b0a54c9ef79d013ffed4b59c8)), closes [#5752](https://github.com/JiRaska/open-bank-oss/issues/5752)

## [0.27.1](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.27.0...account-service-v0.27.1) (2026-09-02)


### Security

* **delegation:** reject stale lifecycle projections ([#8220](https://github.com/JiRaska/open-bank-oss/issues/8220)) ([6537342](https://github.com/JiRaska/open-bank-oss/commit/65373422f3e3c38e266e411f219beaceab407005))

## [0.27.0](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.26.0...account-service-v0.27.0) (2026-08-31)


### Features

* **account:** expose pending approvals in unified inbox ([#7028](https://github.com/JiRaska/open-bank-oss/issues/7028)) ([82512a4](https://github.com/JiRaska/open-bank-oss/commit/82512a459701f9cbc9742a9b06fb5e7e94e5be37))

## [0.26.0](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.25.0...account-service-v0.26.0) (2026-08-26)


### Features

* **customer-edge:** add term deposit journey ([#6838](https://github.com/JiRaska/open-bank-oss/issues/6838)) ([c99828e](https://github.com/JiRaska/open-bank-oss/commit/c99828e110223ceebe63befda471bd9232720fad))

## [0.25.0](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.24.0...account-service-v0.25.0) (2026-08-24)


### Features

* **libs:** persist synthetic outbox taint ([#6731](https://github.com/JiRaska/open-bank-oss/issues/6731)) ([f8d165d](https://github.com/JiRaska/open-bank-oss/commit/f8d165dd695cc63ad0181ac97f4303b26c4ded18))

## [0.24.0](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.23.1...account-service-v0.24.0) (2026-08-24)


### Features

* **testing:** enforce synthetic taint REST boundaries ([#6724](https://github.com/JiRaska/open-bank-oss/issues/6724)) ([569c856](https://github.com/JiRaska/open-bank-oss/commit/569c85624aa3d6f1933865ae7ebcb69589d7d60d))

## [0.23.1](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.23.0...account-service-v0.23.1) (2026-08-22)


### Bug Fixes

* **docs:** repair the 7 .mmd diagrams that do not parse ([#6496](https://github.com/JiRaska/open-bank-oss/issues/6496)) ([c1e6ad7](https://github.com/JiRaska/open-bank-oss/commit/c1e6ad7b14887db70ec3365747f2ed06d9ec02db))
* **fleet:** stop event handlers acking work they did not do, and gate it ([#5719](https://github.com/JiRaska/open-bank-oss/issues/5719)) ([7b1c78d](https://github.com/JiRaska/open-bank-oss/commit/7b1c78d5b6a7223a05ad9b52860f5e0aac7db9d3))

## [0.23.0](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.22.0...account-service-v0.23.0) (2026-08-20)


### Features

* **product-catalog:** govern downstream product terms ([#5841](https://github.com/JiRaska/open-bank-oss/issues/5841)) ([932d639](https://github.com/JiRaska/open-bank-oss/commit/932d63921fb3b8a8c63741deaeb4214a6e8fa142))

## [0.22.0](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.21.3...account-service-v0.22.0) (2026-08-18)


### Features

* **ci:** isolate provider-pact verification from main-push build (ADR-0250 Phase 2) ([#5462](https://github.com/JiRaska/open-bank-oss/issues/5462)) ([deca231](https://github.com/JiRaska/open-bank-oss/commit/deca23153b0785265e421fa3c86bde64bf80f222))


### Bug Fixes

* **libs-runtime:** switch AbstractOutboxDispatcher.metrics to constructor injection ([#5199](https://github.com/JiRaska/open-bank-oss/issues/5199)) ([1d07563](https://github.com/JiRaska/open-bank-oss/commit/1d075635ef70004e8b9b50475cd97aa31c9beafd)), closes [#5128](https://github.com/JiRaska/open-bank-oss/issues/5128)

## [0.21.3](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.21.2...account-service-v0.21.3) (2026-08-18)


### Bug Fixes

* **account,party:** add sourceService to audit-consumed events ([#5267](https://github.com/JiRaska/open-bank-oss/issues/5267)) ([2aeefeb](https://github.com/JiRaska/open-bank-oss/commit/2aeefebc6275c45068049aa40869e84a1efd58c4))

## [0.21.2](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.21.1...account-service-v0.21.2) (2026-08-17)


### Bug Fixes

* **libs-domain:** read markFailed's persisted status instead of predicting it ([#5203](https://github.com/JiRaska/open-bank-oss/issues/5203)) ([14fae69](https://github.com/JiRaska/open-bank-oss/commit/14fae6995e78bfa47f18aba75a6da056b2f62a7a)), closes [#5128](https://github.com/JiRaska/open-bank-oss/issues/5128)

## [0.21.1](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.21.0...account-service-v0.21.1) (2026-08-16)


### Bug Fixes

* **accounts:** refuse to close an account that still holds money ([#5072](https://github.com/JiRaska/open-bank-oss/issues/5072)) ([d7be3a3](https://github.com/JiRaska/open-bank-oss/commit/d7be3a3f82f29b190160e8cd6ebaa3dddcfc96ca))

## [0.21.0](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.20.3...account-service-v0.21.0) (2026-08-16)


### Features

* **accounts:** let a customer rename an account (TOP-10 [#10](https://github.com/JiRaska/open-bank-oss/issues/10), part 1) ([#5002](https://github.com/JiRaska/open-bank-oss/issues/5002)) ([b9b3fc6](https://github.com/JiRaska/open-bank-oss/commit/b9b3fc675da7c5920d1d8fd4562fb001eb04635d))

## [0.20.3](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.20.2...account-service-v0.20.3) (2026-08-14)


### Bug Fixes

* **account:** make the ADR-0232 dual-run's store disagreement observable ([#4634](https://github.com/JiRaska/open-bank-oss/issues/4634)) ([bca632f](https://github.com/JiRaska/open-bank-oss/commit/bca632fa2edcbc9bff0bc12174b61bb986f8b0a8)), closes [#2993](https://github.com/JiRaska/open-bank-oss/issues/2993)

## [0.20.2](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.20.1...account-service-v0.20.2) (2026-08-09)


### Bug Fixes

* **balance:** stop a not-yet-effective credit being spendable before its value date ([#3916](https://github.com/JiRaska/open-bank-oss/issues/3916)) ([67ef850](https://github.com/JiRaska/open-bank-oss/commit/67ef8503ae469fd2fc95a97174b2f36ae1dba000))

## [0.20.1](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.20.0...account-service-v0.20.1) (2026-08-09)


### Bug Fixes

* **libs:** stamp ApiError.timestamp at construction instead of serving 1970 ([#3880](https://github.com/JiRaska/open-bank-oss/issues/3880)) ([b3e6672](https://github.com/JiRaska/open-bank-oss/commit/b3e6672c9e13470fc6353ad8a5483e4075875b1f))

## [0.20.0](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.19.1...account-service-v0.20.0) (2026-08-08)


### Features

* **ci:** check gitops workload env hostnames, and fix the four it finds ([#3974](https://github.com/JiRaska/open-bank-oss/issues/3974)) ([123633f](https://github.com/JiRaska/open-bank-oss/commit/123633fcdb7ce6bfa5b949bd1610196618e36108))

## [0.19.1](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.19.0...account-service-v0.19.1) (2026-08-07)


### Bug Fixes

* **account:** the propose-only savings withdrawal approval could never succeed ([#3632](https://github.com/JiRaska/open-bank-oss/issues/3632)) ([4209407](https://github.com/JiRaska/open-bank-oss/commit/4209407e79ffd7a11f048ff5d7daa9fdc6fdfa30))

## [0.19.0](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.18.1...account-service-v0.19.0) (2026-08-07)


### Features

* let a delegate pay from a shared account, and audit it as delegated ([#3633](https://github.com/JiRaska/open-bank-oss/issues/3633)) ([568686b](https://github.com/JiRaska/open-bank-oss/commit/568686bfc3ba15e824252f3502b0fddc856c7d37))

## [0.18.1](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.18.0...account-service-v0.18.1) (2026-08-02)


### Bug Fixes

* **infra:** make the per-service Dockerfiles honest, and keep them that way ([#3392](https://github.com/JiRaska/open-bank-oss/issues/3392)) ([21f2ff4](https://github.com/JiRaska/open-bank-oss/commit/21f2ff497fffb782162a5f8333ac6fff97d6c171)), closes [#3016](https://github.com/JiRaska/open-bank-oss/issues/3016)

## [0.18.0](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.17.0...account-service-v0.18.0) (2026-08-02)


### Features

* **account:** savings-goal delegation + propose-only withdrawal flow (ADR-0232 D3/D8) ([#3143](https://github.com/JiRaska/open-bank-oss/issues/3143)) ([18bcac7](https://github.com/JiRaska/open-bank-oss/commit/18bcac75a2b3ea8fccee6f831043607b862586ae))

## [0.17.0](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.16.2...account-service-v0.17.0) (2026-08-02)


### Features

* **account:** delegation-grant enforcement projection (ADR-0232 D3) ([#3058](https://github.com/JiRaska/open-bank-oss/issues/3058)) ([d28a787](https://github.com/JiRaska/open-bank-oss/commit/d28a787c842d07e9e7d3c5f2267274e773c6ef7c))

## [0.16.2](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.16.1...account-service-v0.16.2) (2026-08-02)


### Bug Fixes

* **infra:** give the five money-path services the JDBC datasource Flyway migrates ([#3192](https://github.com/JiRaska/open-bank-oss/issues/3192)) ([d9b31d5](https://github.com/JiRaska/open-bank-oss/commit/d9b31d5d2cccd169ec6ce7e8e971d5853ef952f1)), closes [#3080](https://github.com/JiRaska/open-bank-oss/issues/3080)

## [0.16.1](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.16.0...account-service-v0.16.1) (2026-08-01)


### Bug Fixes

* **approvals:** a null JSON body on the four-eyes decide endpoint returned 500 ([#3029](https://github.com/JiRaska/open-bank-oss/issues/3029)) ([#3032](https://github.com/JiRaska/open-bank-oss/issues/3032)) ([36ff2ac](https://github.com/JiRaska/open-bank-oss/commit/36ff2ac571df954a408f80fa7d661967953d6144))

## [0.16.0](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.15.6...account-service-v0.16.0) (2026-07-30)


### Features

* **finops:** route all four product-catalog callers through the KEDA interceptor ([#2699](https://github.com/JiRaska/open-bank-oss/issues/2699)) ([f603f4d](https://github.com/JiRaska/open-bank-oss/commit/f603f4d7d590200bb03bf97d83e36880ac74c862))

## [0.15.6](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.15.5...account-service-v0.15.6) (2026-07-26)


### Bug Fixes

* **authz:** grant ROLE_API to the M2M account, sweep the dead ROLE_SERVICE name, enforce parity ([#2442](https://github.com/JiRaska/open-bank-oss/issues/2442)) ([#2475](https://github.com/JiRaska/open-bank-oss/issues/2475)) ([9f138c1](https://github.com/JiRaska/open-bank-oss/commit/9f138c133051a44c13790578a2864a703bda3425))

## [0.15.5](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.15.4...account-service-v0.15.5) (2026-07-18)


### Bug Fixes

* **account:** make account authorizations persist; merge + session on the repo ([#1602](https://github.com/JiRaska/open-bank-oss/issues/1602)) ([b6b039f](https://github.com/JiRaska/open-bank-oss/commit/b6b039f0361b8ef381e4e41aa103aaf3e81a39a6)), closes [#1600](https://github.com/JiRaska/open-bank-oss/issues/1600)

## [0.15.4](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.15.3...account-service-v0.15.4) (2026-07-17)


### Bug Fixes

* **account-service:** stop acking-and-dropping party events that only failed transiently ([#1533](https://github.com/JiRaska/open-bank-oss/issues/1533)) ([10733be](https://github.com/JiRaska/open-bank-oss/commit/10733be22d701ba424829b8f6c0c4981d10c283f)), closes [#1497](https://github.com/JiRaska/open-bank-oss/issues/1497)

## [0.15.3](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.15.2...account-service-v0.15.3) (2026-07-17)


### Bug Fixes

* **account:** atomic FOR UPDATE SKIP LOCKED outbox claim ([#1201](https://github.com/JiRaska/open-bank-oss/issues/1201)) ([#1470](https://github.com/JiRaska/open-bank-oss/issues/1470)) ([42e80c8](https://github.com/JiRaska/open-bank-oss/commit/42e80c8559aa255014cb2f13df52b3857d940414))

## [0.15.2](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.15.1...account-service-v0.15.2) (2026-07-16)


### Bug Fixes

* **party-service:** restore @PactBroker on provider verification (unblocks auto-deploy) ([#1166](https://github.com/JiRaska/open-bank-oss/issues/1166)) ([f9f28e5](https://github.com/JiRaska/open-bank-oss/commit/f9f28e5c700d5e98df59416aba4ac669e62e47a3))

## [0.15.1](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.15.0...account-service-v0.15.1) (2026-07-11)


### Bug Fixes

* **account:** propagate a service token to product-catalog ([#401](https://github.com/JiRaska/open-bank-oss/issues/401) rollout) ([#835](https://github.com/JiRaska/open-bank-oss/issues/835)) ([1444456](https://github.com/JiRaska/open-bank-oss/commit/144445677944189139752e313db68f132ed10d8e))

## [0.15.0](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.14.0...account-service-v0.15.0) (2026-07-11)


### Features

* **perf:** money-path write benchmark + docker-compose local-dev fixes (issue [#669](https://github.com/JiRaska/open-bank-oss/issues/669)) ([#734](https://github.com/JiRaska/open-bank-oss/issues/734)) ([b0870e2](https://github.com/JiRaska/open-bank-oss/commit/b0870e27c5dfe789c47ff8e2843915de60c98d03))

## [0.14.0](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.13.0...account-service-v0.14.0) (2026-07-11)


### Features

* **account:** list ACTIVE accounts fleet-wide for billing discovery (ADR-0143) ([#735](https://github.com/JiRaska/open-bank-oss/issues/735)) ([ccff069](https://github.com/JiRaska/open-bank-oss/commit/ccff06984e3900b10f1fe08df90347426054ae2e))
* **account:** validate account opening against product-catalog (ADR-0158, issue [#668](https://github.com/JiRaska/open-bank-oss/issues/668)) ([#727](https://github.com/JiRaska/open-bank-oss/issues/727)) ([2d56058](https://github.com/JiRaska/open-bank-oss/commit/2d56058a0d1ab2d8b6afcf79fbfee69bf792285c))

## [0.13.0](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.12.3...account-service-v0.13.0) (2026-07-08)


### Features

* **account:** wire four-eyes enforcement mechanism (ADR-0155) ([#559](https://github.com/JiRaska/open-bank-oss/issues/559)) ([958f9a5](https://github.com/JiRaska/open-bank-oss/commit/958f9a5365c5a5e273fb64a68cddbf1221734f66)), closes [#413](https://github.com/JiRaska/open-bank-oss/issues/413)

## [0.12.3](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.12.2...account-service-v0.12.3) (2026-07-08)


### Bug Fixes

* **account:** stamp audit timestamps from the injected Clock instead of EPOCH ([#540](https://github.com/JiRaska/open-bank-oss/issues/540)) ([39c296c](https://github.com/JiRaska/open-bank-oss/commit/39c296c0ec88b7209cac4f42f1a053aed6f41f0a))
* **account:** stamp audit timestamps on the transactional open path ([#562](https://github.com/JiRaska/open-bank-oss/issues/562)) ([5738301](https://github.com/JiRaska/open-bank-oss/commit/573830144703e5146f5cd7df112f286b9c9cea37)), closes [#533](https://github.com/JiRaska/open-bank-oss/issues/533)
* **account:** transactional idempotent opening + version-guarded lifecycle updates ([#541](https://github.com/JiRaska/open-bank-oss/issues/541)) ([7612ee7](https://github.com/JiRaska/open-bank-oss/commit/7612ee7bd8a65116c6d4305d184a6f2873324a37))

## [0.12.2](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.12.1...account-service-v0.12.2) (2026-07-07)


### Bug Fixes

* **account:** ktlintFormat AccountServiceLifecycleTest — Fleet lint red on main ([#480](https://github.com/JiRaska/open-bank-oss/issues/480)) ([37d303e](https://github.com/JiRaska/open-bank-oss/commit/37d303ef3e804f4cc30b79d8f0632ccfc2d942e7)), closes [#479](https://github.com/JiRaska/open-bank-oss/issues/479)
* **account:** wrap over-long argument lists in AccountServiceLifecycleTest (latent ktlint violation) ([#476](https://github.com/JiRaska/open-bank-oss/issues/476)) ([5f1a606](https://github.com/JiRaska/open-bank-oss/commit/5f1a6065f2509a8414f1266328a7702f72c801a1)), closes [#321](https://github.com/JiRaska/open-bank-oss/issues/321)

## [0.12.1](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.12.0...account-service-v0.12.1) (2026-07-07)


### Security

* **account:** enforce OPA authorization on account endpoints (ADR-0034 Phase 5) ([#412](https://github.com/JiRaska/open-bank-oss/issues/412)) ([0398bfc](https://github.com/JiRaska/open-bank-oss/commit/0398bfcb0a0f6cebc6779c5748b5b221ce31c243)), closes [#266](https://github.com/JiRaska/open-bank-oss/issues/266)

## [0.12.0](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.11.4...account-service-v0.12.0) (2026-07-04)


### Features

* **account,customer-edge:** implement ADR-0153 — savings goal metadata ([#219](https://github.com/JiRaska/open-bank-oss/issues/219)) ([05f73fd](https://github.com/JiRaska/open-bank-oss/commit/05f73fdd14d9fd9f7a9d30c4ffae50d15d5dfe07))

## [0.11.4](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.11.3...account-service-v0.11.4) (2026-07-02)


### Security

* **docker-svc:** pin all Dockerfile base images to digest (Scorecard Pinned-Dependencies) ([#103](https://github.com/JiRaska/open-bank-oss/issues/103)) ([27c2dab](https://github.com/JiRaska/open-bank-oss/commit/27c2dabe6b9f9440532edf29a73c6e48e677206b))

## [0.11.3](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.11.2...account-service-v0.11.3) (2026-06-30)


### Security

* **account:** Kafka mTLS migration — tls:9093 + KafkaUser + cert projection (ADR-0137 [#2665](https://github.com/JiRaska/open-bank-oss/issues/2665) Tier 1) ([#2729](https://github.com/JiRaska/open-bank-oss/issues/2729)) ([d192966](https://github.com/JiRaska/open-bank-oss/commit/d192966f8488389fc2a1f5706789d2a3160a4781))

## [0.11.2](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.11.1...account-service-v0.11.2) (2026-06-29)


### Bug Fixes

* **libs,account,consent,ledger,pid,transaction:** make DomainEvent.occurredAt explicit ([#2137](https://github.com/JiRaska/open-bank-oss/issues/2137)) ([#2662](https://github.com/JiRaska/open-bank-oss/issues/2662)) ([9e0c2ea](https://github.com/JiRaska/open-bank-oss/commit/9e0c2ea14a65aec227df333b83b0b7283b6c16a5))

## [0.11.1](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.11.0...account-service-v0.11.1) (2026-06-29)


### Bug Fixes

* **account:** retire non-atomic pocket-exchange DEBIT/CREDIT pair (ADR-0110 §3) ([#2651](https://github.com/JiRaska/open-bank-oss/issues/2651)) ([09e479a](https://github.com/JiRaska/open-bank-oss/commit/09e479a6d58e89f12e86818fd409523708658ad1))

## [0.11.0](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.10.0...account-service-v0.11.0) (2026-06-29)


### Features

* **account:** same-account FX pocket exchange (ADR-0110) ([#2425](https://github.com/JiRaska/open-bank-oss/issues/2425)) ([e90fb73](https://github.com/JiRaska/open-bank-oss/commit/e90fb73978b5dcaf1c167ee693de1634780d4dfe))


### Bug Fixes

* **account:** GDPR Art. 17 — handle PARTY_ERASED to nullify legalName (ADR-0118) ([#2443](https://github.com/JiRaska/open-bank-oss/issues/2443)) ([9b52ac1](https://github.com/JiRaska/open-bank-oss/commit/9b52ac1afaf8f0fe4e6afdf2248bb6256f639cb0))
* **account:** sort accounts CURRENT-first in findByPartyId ([#2257](https://github.com/JiRaska/open-bank-oss/issues/2257)) ([8176d43](https://github.com/JiRaska/open-bank-oss/commit/8176d43f447387e3d3d8041a9bd400d569164530))
* **admin-ui:** build deps+build stages on native arch to avoid QEMU SIGILL on x86 ([#2344](https://github.com/JiRaska/open-bank-oss/issues/2344)) ([b6fb6d5](https://github.com/JiRaska/open-bank-oss/commit/b6fb6d5a86a040f0dcc5f489d0b4c8d778c6ec50))
* **admin-ui:** build deps+build stages on native arch to avoid QEMU SIGILL on x86 ([#2358](https://github.com/JiRaska/open-bank-oss/issues/2358)) ([fab840a](https://github.com/JiRaska/open-bank-oss/commit/fab840aafcbc7b63782c8709f9d1bb34e3f4b0cd))
* **customer-edge:** add per-party rate-limit config key (ADR-0132) ([#2501](https://github.com/JiRaska/open-bank-oss/issues/2501)) ([213f528](https://github.com/JiRaska/open-bank-oss/commit/213f52818238585840a7dd18ad98066aebd135bb))
* **domestic-payment:** use ISO_LOCAL_DATE for valueDate in settlement ([#2237](https://github.com/JiRaska/open-bank-oss/issues/2237)) ([7295494](https://github.com/JiRaska/open-bank-oss/commit/72954940743f27bf7e49fede185ff20bc3e40060))
* **fleet:** resolve ktlint violations and sepa-payment compile error after ADR-0100 Clock sweep ([#2272](https://github.com/JiRaska/open-bank-oss/issues/2272)) ([ce39af7](https://github.com/JiRaska/open-bank-oss/commit/ce39af7c5b02ff3fef226f34e78c7e726b149ebd))
* **infra:** route docker.io CI pulls through ECR pull-through cache — zero NAT ([#2221](https://github.com/JiRaska/open-bank-oss/issues/2221)) ([52caaf2](https://github.com/JiRaska/open-bank-oss/commit/52caaf21097311e077e6ac011d388a7256769d89))
* **notification:** ROLE_CUSTOMER on DELETE, lastUsedAt sweep, IDOR scope ([#2485](https://github.com/JiRaska/open-bank-oss/issues/2485) follow-up) ([#2490](https://github.com/JiRaska/open-bank-oss/issues/2490)) ([4277222](https://github.com/JiRaska/open-bank-oss/commit/4277222937a768f0c3890ed7f57757d726ffa8a5))
* **release:** restore transaction-service entry in release-please manifest ([#2351](https://github.com/JiRaska/open-bank-oss/issues/2351)) ([7694897](https://github.com/JiRaska/open-bank-oss/commit/7694897b8f282fdd529175d24e0cb56139655839)), closes [#2342](https://github.com/JiRaska/open-bank-oss/issues/2342)

## [0.10.0](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.9.1...account-service-v0.10.0) (2026-06-29)


### Features

* **account:** same-account FX pocket exchange (ADR-0110) ([#2425](https://github.com/JiRaska/open-bank-oss/issues/2425)) ([3757160](https://github.com/JiRaska/open-bank-oss/commit/3757160e55aaa3d1201685e95f258694b45facb2))


### Bug Fixes

* **account:** GDPR Art. 17 — handle PARTY_ERASED to nullify legalName (ADR-0118) ([#2443](https://github.com/JiRaska/open-bank-oss/issues/2443)) ([131fb7e](https://github.com/JiRaska/open-bank-oss/commit/131fb7e3adc20f6f4164d28460a320f6c62bfa9c))

## [0.9.1](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.9.0...account-service-v0.9.1) (2026-06-27)


### Bug Fixes

* **account:** sort accounts CURRENT-first in findByPartyId ([#2257](https://github.com/JiRaska/open-bank-oss/issues/2257)) ([3493c4c](https://github.com/JiRaska/open-bank-oss/commit/3493c4cd3e0c1675e8de33fd41c84dcc1ca6ad06))
* **domestic-payment:** use ISO_LOCAL_DATE for valueDate in settlement ([#2237](https://github.com/JiRaska/open-bank-oss/issues/2237)) ([98f4e50](https://github.com/JiRaska/open-bank-oss/commit/98f4e502b116027bb12525b9c853044c39d30c53))
* **fleet:** resolve ktlint violations and sepa-payment compile error after ADR-0100 Clock sweep ([#2272](https://github.com/JiRaska/open-bank-oss/issues/2272)) ([3cd3637](https://github.com/JiRaska/open-bank-oss/commit/3cd3637372c52025cfac6f29d23129bab4d3919b))

## [0.9.0](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.8.0...account-service-v0.9.0) (2026-06-25)


### Features

* **product-catalog,libs:** inject Clock for DST determinism (ADR-0100 Layer 1, Refs [#1612](https://github.com/JiRaska/open-bank-oss/issues/1612)) ([#2165](https://github.com/JiRaska/open-bank-oss/issues/2165)) ([4956fc3](https://github.com/JiRaska/open-bank-oss/commit/4956fc3eca24ea884281d09cd5c667c9f2f0dfb3))

## [0.8.0](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.7.1...account-service-v0.8.0) (2026-06-25)


### Features

* **account:** inject Clock for DST determinism (ADR-0100 Layer 1, Refs [#1612](https://github.com/JiRaska/open-bank-oss/issues/1612)) ([#2098](https://github.com/JiRaska/open-bank-oss/issues/2098)) ([1c33954](https://github.com/JiRaska/open-bank-oss/commit/1c33954f61fc4c5a7c5f74467c0d5e1bd89e906a))

## [0.7.1](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.7.0...account-service-v0.7.1) (2026-06-25)


### Bug Fixes

* **account:** inject Clock into domain/application layers (ADR-0100, Refs [#1612](https://github.com/JiRaska/open-bank-oss/issues/1612)) ([#2008](https://github.com/JiRaska/open-bank-oss/issues/2008)) ([148b489](https://github.com/JiRaska/open-bank-oss/commit/148b4893522206eaa0174115bfa875d3354cf5c1))

## [0.7.0](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.6.0...account-service-v0.7.0) (2026-06-25)


### Features

* **customer-edge:** ADR-0104 P1 — expose currency-pocket lifecycle to customers ([#1683](https://github.com/JiRaska/open-bank-oss/issues/1683)) ([24b3530](https://github.com/JiRaska/open-bank-oss/commit/24b35308f61cd2dfdc5ac4a6f040955a5abf237a))


### Bug Fixes

* **account:** add customer ownership guard to listPockets + resolvePocket (pentest A1) ([#1422](https://github.com/JiRaska/open-bank-oss/issues/1422)) ([95f65f6](https://github.com/JiRaska/open-bank-oss/commit/95f65f66f7d604b248734b0064f4b185ea26775d))
* **account:** align openapi info.version major to API v1 (ADR-0048) ([#1398](https://github.com/JiRaska/open-bank-oss/issues/1398)) ([604b5eb](https://github.com/JiRaska/open-bank-oss/commit/604b5eb717f45d3b0b29fe20c02adcdece3841b0))
* **account:** sync openapi.yaml info.version to lockstep 0.6.0 ([#1379](https://github.com/JiRaska/open-bank-oss/issues/1379)) ([a693c50](https://github.com/JiRaska/open-bank-oss/commit/a693c5053febdf004813eaf9ef7aba3b49cd3462))
* **ci:** can-i-deploy --latest main — avoid 'No pacts' on path-scoped SHA ([4ea2731](https://github.com/JiRaska/open-bank-oss/commit/4ea273195d038704acc6341f684c0f1cb039ce82))
* **ci:** latent ktlint violations in openbank-libs + account-service ([fc4a63e](https://github.com/JiRaska/open-bank-oss/commit/fc4a63ece44019d85c9047b960f93380acbc6c5b))
* **lint:** resolve fleet-wide ktlint/compile violations (Refs [#1968](https://github.com/JiRaska/open-bank-oss/issues/1968)) ([#1971](https://github.com/JiRaska/open-bank-oss/issues/1971)) ([92dc2d6](https://github.com/JiRaska/open-bank-oss/commit/92dc2d636d857b526c8276e2647de440c540577b))

## [0.6.0](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.5.0...account-service-v0.6.0) (2026-06-15)


### Features

* **onboarding:** self-service E2E — savings account, sub-bound party, own-account transfers ([#894](https://github.com/JiRaska/open-bank-oss/issues/894)) ([91dd603](https://github.com/JiRaska/open-bank-oss/commit/91dd603e62f8f9038a0c71d1a0187ce0303442ce))


### Bug Fixes

* **account:** default sandbox bank code 0000 instead of Fio's 2010 ([#1094](https://github.com/JiRaska/open-bank-oss/issues/1094)) ([395b3dd](https://github.com/JiRaska/open-bank-oss/commit/395b3ddb9040a87f387c150abaf6a53cfd87e23b))

## [0.5.0](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.4.1...account-service-v0.5.0) (2026-06-12)


### Features

* **account,party,onboarding:** sprint 2 — sanctions persistence, GDPR erasure, doc download, AbandonedCleaner fix ([#475](https://github.com/JiRaska/open-bank-oss/issues/475)) ([05b20d7](https://github.com/JiRaska/open-bank-oss/commit/05b20d764a6373d0ffd96ca84ab5a9a6ed54291f))
* **account:** account lifecycle metrics + outbox backlog gauge (ADR-0077/0079) ([#790](https://github.com/JiRaska/open-bank-oss/issues/790)) ([5bb1b3a](https://github.com/JiRaska/open-bank-oss/commit/5bb1b3a75d42ab302aee2c07b87e743194f1fa65))
* **domestic-payment:** wire DomainMetrics counters (ADR-0077 Phase 2 sweep) ([#684](https://github.com/JiRaska/open-bank-oss/issues/684)) ([7bc6633](https://github.com/JiRaska/open-bank-oss/commit/7bc663347fd81e5fe0f49076e7eb64055b4baa5e))
* **infra,agent:** feature-flag flip enforcement — CI gate + MCP tool (ADR-0067 / issue [#419](https://github.com/JiRaska/open-bank-oss/issues/419)) ([#758](https://github.com/JiRaska/open-bank-oss/issues/758)) ([96bfb7d](https://github.com/JiRaska/open-bank-oss/commit/96bfb7d506c9e2da22cde563ef8d676d77699019))


### Bug Fixes

* **account:** consume the deployed party-service event contract (onboarding→account) ([#764](https://github.com/JiRaska/open-bank-oss/issues/764)) ([71006e1](https://github.com/JiRaska/open-bank-oss/commit/71006e1987e571fd9a145ae740b5e2440e263d09))

## [0.4.1](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.4.0...account-service-v0.4.1) (2026-06-10)


### Security

* **account:** enforce X-Customer-Party-Id ownership on reads (IDOR defense-in-depth) ([#632](https://github.com/JiRaska/open-bank-oss/issues/632)) ([cd81cd5](https://github.com/JiRaska/open-bank-oss/commit/cd81cd5c0f3490f870eb613d2cfce11dbc4405c4))

## [0.4.0](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.3.0...account-service-v0.4.0) (2026-06-09)


### Features

* **account:** auto-grant welcome bonus on account activation ([#555](https://github.com/JiRaska/open-bank-oss/issues/555)) ([7ea7548](https://github.com/JiRaska/open-bank-oss/commit/7ea75483aab5e8d1148ca08fbd521ee0934ad8b8))
* **account:** open PENDING_ACTIVATION account on onboarding (ADR-0073 phase 1) ([#533](https://github.com/JiRaska/open-bank-oss/issues/533)) ([df6f48c](https://github.com/JiRaska/open-bank-oss/commit/df6f48c920098436b47277878bc180f42db3ec2b))
* **account:** welcome-bonus notification + edge notification feed ([#565](https://github.com/JiRaska/open-bank-oss/issues/565)) ([a7c8d8f](https://github.com/JiRaska/open-bank-oss/commit/a7c8d8ff3e6b43c792727fb4e6eb71b1608def52))
* **admin-ui:** derive governance manifest from governance.yaml (ADR-0071 phase 2) ([#498](https://github.com/JiRaska/open-bank-oss/issues/498)) ([46c85e9](https://github.com/JiRaska/open-bank-oss/commit/46c85e98fe1e887eb82e2110efb5286fe0220d12))


### Bug Fixes

* **account:** make onboarding balance init event-driven (no balance row bug) ([#550](https://github.com/JiRaska/open-bank-oss/issues/550)) ([c3757aa](https://github.com/JiRaska/open-bank-oss/commit/c3757aa9432ec8e6a30d2cb9656b9bf52ace28d8))
* **gitops:** single-owner ArgoCD apps for product-catalog and audit-oidc ([#609](https://github.com/JiRaska/open-bank-oss/issues/609)) ([48959b1](https://github.com/JiRaska/open-bank-oss/commit/48959b1459fe696b05f0ec983a4daec3fce24207))

## [0.3.0](https://github.com/JiRaska/open-bank-oss/compare/account-service-v0.2.0...account-service-v0.3.0) (2026-06-06)


### Features

* **account:** trigram IBAN-fragment search endpoint (money-path) ([#268](https://github.com/JiRaska/open-bank-oss/issues/268)) ([6c5a7da](https://github.com/JiRaska/open-bank-oss/commit/6c5a7daf59ccb31a914e1fdc1b667949bacd89d1))
* **build-logic:** convention plugin openbank.quarkus-service (ADR-0049 D1) ([#344](https://github.com/JiRaska/open-bank-oss/issues/344)) ([da71b7e](https://github.com/JiRaska/open-bank-oss/commit/da71b7e1705649c453b252c32fa06dc098210d63))
* **coverage:** enforce kover 40% floor on all 13 money-path services ([#338](https://github.com/JiRaska/open-bank-oss/issues/338)) ([6e5f132](https://github.com/JiRaska/open-bank-oss/commit/6e5f132ab1f0c3723104276d373307f76076d483))


### Bug Fixes

* **account:** generate nationally-valid Czech BBAN (ČNB mod-11), not just mod-97 ([#230](https://github.com/JiRaska/open-bank-oss/issues/230)) ([fbf1595](https://github.com/JiRaska/open-bank-oss/commit/fbf15953f765e5f3a4296e951800327f526a6aff)), closes [#66](https://github.com/JiRaska/open-bank-oss/issues/66)
* **gitops:** add Kafka value.deserializer env vars for payment services ([#366](https://github.com/JiRaska/open-bank-oss/issues/366)) ([b578775](https://github.com/JiRaska/open-bank-oss/commit/b57877557a04f6d4b7fe19bba90db3494eb6d6de))
* **infra:** restore Keycloak login theme to dark blue/cyan ([#358](https://github.com/JiRaska/open-bank-oss/issues/358)) ([2e56cbc](https://github.com/JiRaska/open-bank-oss/commit/2e56cbc39dab44a2a7c6ed66edea533aebdca317))
