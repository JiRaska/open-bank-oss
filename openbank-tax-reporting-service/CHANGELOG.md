# Changelog

## [2.1.0](https://github.com/JiRaska/open-bank-oss/compare/tax-reporting-service-v2.0.2...tax-reporting-service-v2.1.0) (2026-12-26)


### Features

* **tax-reporting:** report missed deadlines and the returns that cannot be judged ([#20368](https://github.com/JiRaska/open-bank-oss/issues/20368)) ([b155408](https://github.com/JiRaska/open-bank-oss/commit/b15540879f28ccde3a1c517f237e6d65ad906e05))

## [2.0.2](https://github.com/JiRaska/open-bank-oss/compare/tax-reporting-service-v2.0.1...tax-reporting-service-v2.0.2) (2026-12-23)


### Bug Fixes

* **tax-reporting:** keep CEÚ closures visible after the account topic split ([#20244](https://github.com/JiRaska/open-bank-oss/issues/20244)) ([b000ddb](https://github.com/JiRaska/open-bank-oss/commit/b000ddb2756f95e4de57ee1dfa40e4292da19dae))

## [2.0.1](https://github.com/JiRaska/open-bank-oss/compare/tax-reporting-service-v2.0.0...tax-reporting-service-v2.0.1) (2026-12-22)


### Bug Fixes

* **tax-reporting:** declare the withholding totals as JSON numbers ([#19317](https://github.com/JiRaska/open-bank-oss/issues/19317)) ([1b94a45](https://github.com/JiRaska/open-bank-oss/commit/1b94a4547791a5f7bed01bb224689bc7ecfa818f))

## [2.0.0](https://github.com/JiRaska/open-bank-oss/compare/tax-reporting-service-v1.0.0...tax-reporting-service-v2.0.0) (2026-12-18)


### ⚠ BREAKING CHANGES

* **regulatory:** POST /api/v1/finrep/submissions/{id}/submit on a PACKAGED return now answers 409 NOT_APPROVED; it must be approved by a different person first. A return packaged before V2 has no frozen content and must be packaged again.

### Features

* **regulatory:** [#19214](https://github.com/JiRaska/open-bank-oss/issues/19214) follow-ups: §38d four-eyes, FINREP VALIDATION_FAILED, report forms ([#19231](https://github.com/JiRaska/open-bank-oss/issues/19231)) ([c28c627](https://github.com/JiRaska/open-bank-oss/commit/c28c627bb0131a96997122df38e54b241b9e5ec1))

## [1.0.0](https://github.com/JiRaska/open-bank-oss/compare/tax-reporting-service-v0.54.4...tax-reporting-service-v1.0.0) (2026-12-18)


### ⚠ BREAKING CHANGES

* POST /api/v1/finrep/submissions/{id}/submit on a PACKAGED return now answers 409 NOT_APPROVED; it must be approved by a different person first. A return packaged before V2 has no frozen content and must be packaged again.

### Features

* regulatory submission register (statutory history, FINREP four-eyes, admin-ui register) ([#19215](https://github.com/JiRaska/open-bank-oss/issues/19215)) ([fa14ec1](https://github.com/JiRaska/open-bank-oss/commit/fa14ec151d8b1a246ce9cb114a55ef6bbd6e198a))

## [0.54.4](https://github.com/JiRaska/open-bank-oss/compare/tax-reporting-service-v0.54.3...tax-reporting-service-v0.54.4) (2026-12-04)


### Bug Fixes

* **tax-reporting:** drop inbound OIDC client-id that names no realm client ([#18103](https://github.com/JiRaska/open-bank-oss/issues/18103)) ([ce3c552](https://github.com/JiRaska/open-bank-oss/commit/ce3c55211e04e605f16b1c359b68fd9161db926c))

## [0.54.3](https://github.com/JiRaska/open-bank-oss/compare/tax-reporting-service-v0.54.2...tax-reporting-service-v0.54.3) (2026-11-16)


### Bug Fixes

* **statement,swift,tax-reporting:** reload outbound mTLS client certificates ([#16418](https://github.com/JiRaska/open-bank-oss/issues/16418)) ([037fffa](https://github.com/JiRaska/open-bank-oss/commit/037fffa983a283517805c7858c3fb01c2219468a))

## [0.54.2](https://github.com/JiRaska/open-bank-oss/compare/tax-reporting-service-v0.54.1...tax-reporting-service-v0.54.2) (2026-11-14)


### Bug Fixes

* **tax-reporting:** wire pension and CRS/FATCA upstream URLs in gitops ([#16074](https://github.com/JiRaska/open-bank-oss/issues/16074)) ([5dea3db](https://github.com/JiRaska/open-bank-oss/commit/5dea3db98e0038be7e9efa2f0cfcc4280a05a13e))

## [0.54.1](https://github.com/JiRaska/open-bank-oss/compare/tax-reporting-service-v0.54.0...tax-reporting-service-v0.54.1) (2026-11-13)


### Bug Fixes

* **tax-reporting:** exclude synthetic GSFT accounts before balance reads ([#15700](https://github.com/JiRaska/open-bank-oss/issues/15700)) ([68ff8dc](https://github.com/JiRaska/open-bank-oss/commit/68ff8dc10c18976da254f2c7ccf755965217dc6e))

## [0.54.0](https://github.com/JiRaska/open-bank-oss/compare/tax-reporting-service-v0.53.0...tax-reporting-service-v0.54.0) (2026-11-12)


### Features

* **account:** serve the GSFT deposit roster as of a Czech date ([#15652](https://github.com/JiRaska/open-bank-oss/issues/15652)) ([c68575d](https://github.com/JiRaska/open-bank-oss/commit/c68575daf7fe2e346e97951c22e2ac4fdbc04340))

## [0.53.0](https://github.com/JiRaska/open-bank-oss/compare/tax-reporting-service-v0.52.0...tax-reporting-service-v0.53.0) (2026-11-11)


### Features

* **tax-reporting:** file the GSFT depositor batch on the statutory-return lifecycle ([#15563](https://github.com/JiRaska/open-bank-oss/issues/15563)) ([45a7c95](https://github.com/JiRaska/open-bank-oss/commit/45a7c951a22d943d69c5265a05038d42431617f2))

## [0.52.0](https://github.com/JiRaska/open-bank-oss/compare/tax-reporting-service-v0.51.0...tax-reporting-service-v0.52.0) (2026-11-11)


### Features

* **tax-reporting:** source the GSFT depositor snapshot from admitted read models ([#15524](https://github.com/JiRaska/open-bank-oss/issues/15524)) ([850e9a8](https://github.com/JiRaska/open-bank-oss/commit/850e9a8e3b52ec79ac95cdc2599d41ff4328509d))

## [0.51.0](https://github.com/JiRaska/open-bank-oss/compare/tax-reporting-service-v0.50.0...tax-reporting-service-v0.51.0) (2026-11-11)


### Features

* **tax-reporting:** package the GSFT batch as one ZIP encrypted with PGP ([#15546](https://github.com/JiRaska/open-bank-oss/issues/15546)) ([27e19a1](https://github.com/JiRaska/open-bank-oss/commit/27e19a170bad72e55c2684d2734b6478d8b1d666))

## [0.50.0](https://github.com/JiRaska/open-bank-oss/compare/tax-reporting-service-v0.49.0...tax-reporting-service-v0.50.0) (2026-11-10)


### Features

* **tax-reporting:** render the GSFT DII file for special-regime accounts ([#15518](https://github.com/JiRaska/open-bank-oss/issues/15518)) ([5a99a15](https://github.com/JiRaska/open-bank-oss/commit/5a99a15c6f382377e2dced97b9ad81d59e198cd4))

## [0.49.0](https://github.com/JiRaska/open-bank-oss/compare/tax-reporting-service-v0.48.0...tax-reporting-service-v0.49.0) (2026-11-10)


### Features

* **tax-reporting:** CEU daily overview filing on the statutory lifecycle ([#15308](https://github.com/JiRaska/open-bank-oss/issues/15308)) ([0829d98](https://github.com/JiRaska/open-bank-oss/commit/0829d98e12e6de53a5e1ca51d653e045875542a4))

## [0.48.0](https://github.com/JiRaska/open-bank-oss/compare/tax-reporting-service-v0.47.3...tax-reporting-service-v0.48.0) (2026-11-10)


### Features

* **tax-reporting:** CEU register projection and ceu-daily return spec ([#15299](https://github.com/JiRaska/open-bank-oss/issues/15299)) ([26ed627](https://github.com/JiRaska/open-bank-oss/commit/26ed627882f322fd0bf1e67c9f397d3dfda5dc33))
* **tax-reporting:** compute GSFT insured claims per depositor for a relevant day ([#15362](https://github.com/JiRaska/open-bank-oss/issues/15362)) ([ff22e43](https://github.com/JiRaska/open-bank-oss/commit/ff22e435c805f6e323421fc1ef52267f2968ca75))

## [0.47.3](https://github.com/JiRaska/open-bank-oss/compare/tax-reporting-service-v0.47.2...tax-reporting-service-v0.47.3) (2026-11-09)


### Bug Fixes

* **tax-reporting:** bind the OPA policy decision point so @Authorize routes answer ([#15344](https://github.com/JiRaska/open-bank-oss/issues/15344)) ([c419dd1](https://github.com/JiRaska/open-bank-oss/commit/c419dd1a98dcc72d5509d227379df410bf17d824))

## [0.47.2](https://github.com/JiRaska/open-bank-oss/compare/tax-reporting-service-v0.47.1...tax-reporting-service-v0.47.2) (2026-11-09)


### Bug Fixes

* **pension:** migrate retained fund clients to pension-fund v2 ([#15300](https://github.com/JiRaska/open-bank-oss/issues/15300)) ([db1dfdc](https://github.com/JiRaska/open-bank-oss/commit/db1dfdc1ba8cb1c5c5a08845eb3702c6f59c198d))

## [0.47.1](https://github.com/JiRaska/open-bank-oss/compare/tax-reporting-service-v0.47.0...tax-reporting-service-v0.47.1) (2026-11-06)


### Bug Fixes

* **tax-reporting:** report an unconfigured deadline check apart from a dead scheduler ([#14822](https://github.com/JiRaska/open-bank-oss/issues/14822)) ([681689f](https://github.com/JiRaska/open-bank-oss/commit/681689f20b0cb51a2f6041e6e5e0852b242e9954))

## [0.47.0](https://github.com/JiRaska/open-bank-oss/compare/tax-reporting-service-v0.46.0...tax-reporting-service-v0.47.0) (2026-10-28)


### Features

* **treasury:** custodian portfolio statements and the period-end portfolio for tax reporting ([#13992](https://github.com/JiRaska/open-bank-oss/issues/13992)) ([c82147c](https://github.com/JiRaska/open-bank-oss/commit/c82147c20901a6fe7c6f5d6639f0f8cb54e82c4e))

## [0.46.0](https://github.com/JiRaska/open-bank-oss/compare/tax-reporting-service-v0.45.1...tax-reporting-service-v0.46.0) (2026-10-16)


### Features

* **tax-reporting:** CRS/FATCA information-exchange return family (ADR-0340) ([#13007](https://github.com/JiRaska/open-bank-oss/issues/13007)) ([8c85a90](https://github.com/JiRaska/open-bank-oss/commit/8c85a903f2511f6b0a421611d24bbe63f1ab3dc1))

## [0.45.1](https://github.com/JiRaska/open-bank-oss/compare/tax-reporting-service-v0.45.0...tax-reporting-service-v0.45.1) (2026-10-14)


### Bug Fixes

* audit follow-ups 4-12 — live rules.yaml reads, timeout/pool gates, ADR staleness gate, coverage floors ([#12773](https://github.com/JiRaska/open-bank-oss/issues/12773)) ([09377e6](https://github.com/JiRaska/open-bank-oss/commit/09377e6fe51a06df94b5ad8040c5cc1478c3d416))

## [0.45.0](https://github.com/JiRaska/open-bank-oss/compare/tax-reporting-service-v0.44.0...tax-reporting-service-v0.45.0) (2026-10-13)


### Features

* **tax-reporting:** source the pension company's own returns from its ledger (ADR-0337) ([#12496](https://github.com/JiRaska/open-bank-oss/issues/12496)) ([d84709d](https://github.com/JiRaska/open-bank-oss/commit/d84709d92221a3e98a91d0fc66c8808f33021f2c))

## [0.44.0](https://github.com/JiRaska/open-bank-oss/compare/tax-reporting-service-v0.43.1...tax-reporting-service-v0.44.0) (2026-10-13)


### Features

* **tax-reporting:** corporate register feeding ČNB PSP 32-04, 50-04 and 40-01 ([#12495](https://github.com/JiRaska/open-bank-oss/issues/12495)) ([b44c19b](https://github.com/JiRaska/open-bank-oss/commit/b44c19b652a953b642eb236b151855fdc39ef9b8))

## [0.43.1](https://github.com/JiRaska/open-bank-oss/compare/tax-reporting-service-v0.43.0...tax-reporting-service-v0.43.1) (2026-10-13)


### Bug Fixes

* **tax-reporting:** file PSP 20-12 as separate result lines and assemble PEF 13-04 ([#12494](https://github.com/JiRaska/open-bank-oss/issues/12494)) ([159f984](https://github.com/JiRaska/open-bank-oss/commit/159f984a440e1e0fc4e6d5e65e022b20cdac7fb3))

## [0.43.0](https://github.com/JiRaska/open-bank-oss/compare/tax-reporting-service-v0.42.2...tax-reporting-service-v0.43.0) (2026-10-13)


### Features

* **tax-reporting:** assemble the ČNB pension returns from the reporting read models ([#12468](https://github.com/JiRaska/open-bank-oss/issues/12468)) ([d7807fb](https://github.com/JiRaska/open-bank-oss/commit/d7807fbbecdf5bbc4dd1b230229ae12f8a0b1597))

## [0.42.2](https://github.com/JiRaska/open-bank-oss/compare/tax-reporting-service-v0.42.1...tax-reporting-service-v0.42.2) (2026-10-11)


### Security

* **tax-reporting:** keep service accounts out of statutory returns ([#12536](https://github.com/JiRaska/open-bank-oss/issues/12536)) ([b433e3e](https://github.com/JiRaska/open-bank-oss/commit/b433e3e18b96575f4800be595b5c7bdecee4517c))

## [0.42.1](https://github.com/JiRaska/open-bank-oss/compare/tax-reporting-service-v0.42.0...tax-reporting-service-v0.42.1) (2026-10-11)


### Security

* **tax-reporting:** name the filing read action tax.filing.inspect ([#12547](https://github.com/JiRaska/open-bank-oss/issues/12547)) ([56dc56f](https://github.com/JiRaska/open-bank-oss/commit/56dc56f62611b56124861b4d526e0c391156d848))

## [0.42.0](https://github.com/JiRaska/open-bank-oss/compare/tax-reporting-service-v0.41.0...tax-reporting-service-v0.42.0) (2026-10-10)


### Features

* **tax-reporting:** pension regulatory returns (ČNB PSP/PEF) on the statutory-filing lifecycle ([#12428](https://github.com/JiRaska/open-bank-oss/issues/12428)) ([6332b99](https://github.com/JiRaska/open-bank-oss/commit/6332b9918c4dfbdc04594156678ea006732ff785))

## [0.41.0](https://github.com/JiRaska/open-bank-oss/compare/tax-reporting-service-v0.40.3...tax-reporting-service-v0.41.0) (2026-10-10)


### Features

* **tax-reporting:** declare tax-reporting-service deployment ([#12461](https://github.com/JiRaska/open-bank-oss/issues/12461)) ([eb1b25e](https://github.com/JiRaska/open-bank-oss/commit/eb1b25e6c611aff5ab669250c97c4f301c84c9dd))


### Bug Fixes

* **docs:** keep every runnable service documentation current ([#11989](https://github.com/JiRaska/open-bank-oss/issues/11989)) ([88b6e08](https://github.com/JiRaska/open-bank-oss/commit/88b6e087386cd885badf22f75cc4694faa0f30bd))

## [0.40.3](https://github.com/JiRaska/open-bank-oss/compare/v0.40.2...v0.40.3) (2026-10-04)


### Bug Fixes

* **docs:** keep every runnable service documentation current ([#11989](https://github.com/JiRaska/open-bank-oss/issues/11989)) ([88b6e08](https://github.com/JiRaska/open-bank-oss/commit/88b6e087386cd885badf22f75cc4694faa0f30bd))

## [0.40.2](https://github.com/JiRaska/open-bank-oss/compare/v0.40.1...v0.40.2) (2026-10-04)


### Bug Fixes

* **docs:** keep every runnable service documentation current ([#11989](https://github.com/JiRaska/open-bank-oss/issues/11989)) ([88b6e08](https://github.com/JiRaska/open-bank-oss/commit/88b6e087386cd885badf22f75cc4694faa0f30bd))

## [0.40.1](https://github.com/JiRaska/open-bank-oss/compare/v0.40.0...v0.40.1) (2026-09-20)


### Bug Fixes

* **product-catalog:** add an mTLS listener and point interest + lending at it ([#10398](https://github.com/JiRaska/open-bank-oss/issues/10398)) ([ccd9996](https://github.com/JiRaska/open-bank-oss/commit/ccd99962d9624f596701c660c033454e649a0939))

## [0.40.0](https://github.com/JiRaska/open-bank-oss/compare/v0.39.0...v0.40.0) (2026-09-13)


### Features

* **communication:** ADR-0285 phase 2 skeleton — style layer, lint, four-eyes publish ([#9150](https://github.com/JiRaska/open-bank-oss/issues/9150)) ([5f63522](https://github.com/JiRaska/open-bank-oss/commit/5f63522880be268f3f61bd809871fb6f51c5535a))

## [0.39.0](https://github.com/JiRaska/open-bank-oss/compare/v0.38.0...v0.39.0) (2026-09-13)


### Features

* **communication:** ADR-0285 phase 2 skeleton — style layer, lint, four-eyes publish ([#9150](https://github.com/JiRaska/open-bank-oss/issues/9150)) ([5f63522](https://github.com/JiRaska/open-bank-oss/commit/5f63522880be268f3f61bd809871fb6f51c5535a))

## [0.38.0](https://github.com/JiRaska/open-bank-oss/compare/v0.37.0...v0.38.0) (2026-09-13)


### Features

* **communication:** ADR-0285 phase 2 skeleton — style layer, lint, four-eyes publish ([#9150](https://github.com/JiRaska/open-bank-oss/issues/9150)) ([5f63522](https://github.com/JiRaska/open-bank-oss/commit/5f63522880be268f3f61bd809871fb6f51c5535a))

## [0.37.0](https://github.com/JiRaska/open-bank-oss/compare/v0.36.0...v0.37.0) (2026-09-13)


### Features

* **communication:** ADR-0285 phase 2 skeleton — style layer, lint, four-eyes publish ([#9150](https://github.com/JiRaska/open-bank-oss/issues/9150)) ([5f63522](https://github.com/JiRaska/open-bank-oss/commit/5f63522880be268f3f61bd809871fb6f51c5535a))

## [0.36.0](https://github.com/JiRaska/open-bank-oss/compare/v0.35.0...v0.36.0) (2026-09-13)


### Features

* **communication:** ADR-0285 phase 2 skeleton — style layer, lint, four-eyes publish ([#9150](https://github.com/JiRaska/open-bank-oss/issues/9150)) ([5f63522](https://github.com/JiRaska/open-bank-oss/commit/5f63522880be268f3f61bd809871fb6f51c5535a))

## [0.35.0](https://github.com/JiRaska/open-bank-oss/compare/v0.34.0...v0.35.0) (2026-09-13)


### Features

* **communication:** ADR-0285 phase 2 skeleton — style layer, lint, four-eyes publish ([#9150](https://github.com/JiRaska/open-bank-oss/issues/9150)) ([5f63522](https://github.com/JiRaska/open-bank-oss/commit/5f63522880be268f3f61bd809871fb6f51c5535a))

## [0.34.0](https://github.com/JiRaska/open-bank-oss/compare/v0.33.0...v0.34.0) (2026-09-13)


### Features

* **communication:** ADR-0285 phase 2 skeleton — style layer, lint, four-eyes publish ([#9150](https://github.com/JiRaska/open-bank-oss/issues/9150)) ([5f63522](https://github.com/JiRaska/open-bank-oss/commit/5f63522880be268f3f61bd809871fb6f51c5535a))

## [0.33.0](https://github.com/JiRaska/open-bank-oss/compare/v0.32.0...v0.33.0) (2026-09-13)


### Features

* **communication:** ADR-0285 phase 2 skeleton — style layer, lint, four-eyes publish ([#9150](https://github.com/JiRaska/open-bank-oss/issues/9150)) ([5f63522](https://github.com/JiRaska/open-bank-oss/commit/5f63522880be268f3f61bd809871fb6f51c5535a))

## [0.32.0](https://github.com/JiRaska/open-bank-oss/compare/v0.31.0...v0.32.0) (2026-09-13)


### Features

* **communication:** ADR-0285 phase 2 skeleton — style layer, lint, four-eyes publish ([#9150](https://github.com/JiRaska/open-bank-oss/issues/9150)) ([5f63522](https://github.com/JiRaska/open-bank-oss/commit/5f63522880be268f3f61bd809871fb6f51c5535a))

## [0.31.0](https://github.com/JiRaska/open-bank-oss/compare/v0.30.0...v0.31.0) (2026-09-13)


### Features

* **communication:** ADR-0285 phase 2 skeleton — style layer, lint, four-eyes publish ([#9150](https://github.com/JiRaska/open-bank-oss/issues/9150)) ([5f63522](https://github.com/JiRaska/open-bank-oss/commit/5f63522880be268f3f61bd809871fb6f51c5535a))

## [0.30.0](https://github.com/JiRaska/open-bank-oss/compare/v0.29.0...v0.30.0) (2026-09-13)


### Features

* **communication:** ADR-0285 phase 2 skeleton — style layer, lint, four-eyes publish ([#9150](https://github.com/JiRaska/open-bank-oss/issues/9150)) ([5f63522](https://github.com/JiRaska/open-bank-oss/commit/5f63522880be268f3f61bd809871fb6f51c5535a))

## [0.29.0](https://github.com/JiRaska/open-bank-oss/compare/v0.28.0...v0.29.0) (2026-09-13)


### Features

* **communication:** ADR-0285 phase 2 skeleton — style layer, lint, four-eyes publish ([#9150](https://github.com/JiRaska/open-bank-oss/issues/9150)) ([5f63522](https://github.com/JiRaska/open-bank-oss/commit/5f63522880be268f3f61bd809871fb6f51c5535a))

## [0.28.0](https://github.com/JiRaska/open-bank-oss/compare/v0.27.0...v0.28.0) (2026-09-13)


### Features

* **communication:** ADR-0285 phase 2 skeleton — style layer, lint, four-eyes publish ([#9150](https://github.com/JiRaska/open-bank-oss/issues/9150)) ([5f63522](https://github.com/JiRaska/open-bank-oss/commit/5f63522880be268f3f61bd809871fb6f51c5535a))

## [0.27.0](https://github.com/JiRaska/open-bank-oss/compare/v0.26.0...v0.27.0) (2026-09-13)


### Features

* **communication:** ADR-0285 phase 2 skeleton — style layer, lint, four-eyes publish ([#9150](https://github.com/JiRaska/open-bank-oss/issues/9150)) ([5f63522](https://github.com/JiRaska/open-bank-oss/commit/5f63522880be268f3f61bd809871fb6f51c5535a))

## [0.26.0](https://github.com/JiRaska/open-bank-oss/compare/v0.25.0...v0.26.0) (2026-09-13)


### Features

* **communication:** ADR-0285 phase 2 skeleton — style layer, lint, four-eyes publish ([#9150](https://github.com/JiRaska/open-bank-oss/issues/9150)) ([5f63522](https://github.com/JiRaska/open-bank-oss/commit/5f63522880be268f3f61bd809871fb6f51c5535a))

## [0.25.0](https://github.com/JiRaska/open-bank-oss/compare/v0.24.0...v0.25.0) (2026-09-13)


### Features

* **communication:** ADR-0285 phase 2 skeleton — style layer, lint, four-eyes publish ([#9150](https://github.com/JiRaska/open-bank-oss/issues/9150)) ([5f63522](https://github.com/JiRaska/open-bank-oss/commit/5f63522880be268f3f61bd809871fb6f51c5535a))

## [0.24.0](https://github.com/JiRaska/open-bank-oss/compare/v0.23.0...v0.24.0) (2026-09-13)


### Features

* **communication:** ADR-0285 phase 2 skeleton — style layer, lint, four-eyes publish ([#9150](https://github.com/JiRaska/open-bank-oss/issues/9150)) ([5f63522](https://github.com/JiRaska/open-bank-oss/commit/5f63522880be268f3f61bd809871fb6f51c5535a))

## [0.23.0](https://github.com/JiRaska/open-bank-oss/compare/v0.22.0...v0.23.0) (2026-09-13)


### Features

* **communication:** ADR-0285 phase 2 skeleton — style layer, lint, four-eyes publish ([#9150](https://github.com/JiRaska/open-bank-oss/issues/9150)) ([5f63522](https://github.com/JiRaska/open-bank-oss/commit/5f63522880be268f3f61bd809871fb6f51c5535a))

## [0.22.0](https://github.com/JiRaska/open-bank-oss/compare/v0.21.0...v0.22.0) (2026-09-08)


### Features

* **admin-ui:** link browser failure diagnostics ([#7049](https://github.com/JiRaska/open-bank-oss/issues/7049)) ([5409645](https://github.com/JiRaska/open-bank-oss/commit/5409645c46285ffe5483d745aaf89eed02810acf))


### Bug Fixes

* **standing-order,swift,tax-reporting:** entity timestamp defaults EPOCH -&gt; Instant.now() ([#8462](https://github.com/JiRaska/open-bank-oss/issues/8462)) ([09119bb](https://github.com/JiRaska/open-bank-oss/commit/09119bbcb2c79c5fda9310060cb97d537c777a93))

## [0.21.0](https://github.com/JiRaska/open-bank-oss/compare/v0.20.0...v0.21.0) (2026-09-08)


### Features

* **admin-ui:** link browser failure diagnostics ([#7049](https://github.com/JiRaska/open-bank-oss/issues/7049)) ([5409645](https://github.com/JiRaska/open-bank-oss/commit/5409645c46285ffe5483d745aaf89eed02810acf))


### Bug Fixes

* **standing-order,swift,tax-reporting:** entity timestamp defaults EPOCH -&gt; Instant.now() ([#8462](https://github.com/JiRaska/open-bank-oss/issues/8462)) ([09119bb](https://github.com/JiRaska/open-bank-oss/commit/09119bbcb2c79c5fda9310060cb97d537c777a93))

## [0.20.0](https://github.com/JiRaska/open-bank-oss/compare/v0.19.0...v0.20.0) (2026-09-08)


### Features

* **admin-ui:** link browser failure diagnostics ([#7049](https://github.com/JiRaska/open-bank-oss/issues/7049)) ([5409645](https://github.com/JiRaska/open-bank-oss/commit/5409645c46285ffe5483d745aaf89eed02810acf))


### Bug Fixes

* **standing-order,swift,tax-reporting:** entity timestamp defaults EPOCH -&gt; Instant.now() ([#8462](https://github.com/JiRaska/open-bank-oss/issues/8462)) ([09119bb](https://github.com/JiRaska/open-bank-oss/commit/09119bbcb2c79c5fda9310060cb97d537c777a93))

## [0.19.0](https://github.com/JiRaska/open-bank-oss/compare/v0.18.0...v0.19.0) (2026-09-08)


### Features

* **admin-ui:** link browser failure diagnostics ([#7049](https://github.com/JiRaska/open-bank-oss/issues/7049)) ([5409645](https://github.com/JiRaska/open-bank-oss/commit/5409645c46285ffe5483d745aaf89eed02810acf))


### Bug Fixes

* **standing-order,swift,tax-reporting:** entity timestamp defaults EPOCH -&gt; Instant.now() ([#8462](https://github.com/JiRaska/open-bank-oss/issues/8462)) ([09119bb](https://github.com/JiRaska/open-bank-oss/commit/09119bbcb2c79c5fda9310060cb97d537c777a93))

## [0.18.0](https://github.com/JiRaska/open-bank-oss/compare/v0.17.0...v0.18.0) (2026-09-08)


### Features

* **admin-ui:** link browser failure diagnostics ([#7049](https://github.com/JiRaska/open-bank-oss/issues/7049)) ([5409645](https://github.com/JiRaska/open-bank-oss/commit/5409645c46285ffe5483d745aaf89eed02810acf))


### Bug Fixes

* **standing-order,swift,tax-reporting:** entity timestamp defaults EPOCH -&gt; Instant.now() ([#8462](https://github.com/JiRaska/open-bank-oss/issues/8462)) ([09119bb](https://github.com/JiRaska/open-bank-oss/commit/09119bbcb2c79c5fda9310060cb97d537c777a93))

## [0.17.0](https://github.com/JiRaska/open-bank-oss/compare/v0.16.0...v0.17.0) (2026-09-08)


### Features

* **admin-ui:** link browser failure diagnostics ([#7049](https://github.com/JiRaska/open-bank-oss/issues/7049)) ([5409645](https://github.com/JiRaska/open-bank-oss/commit/5409645c46285ffe5483d745aaf89eed02810acf))


### Bug Fixes

* **standing-order,swift,tax-reporting:** entity timestamp defaults EPOCH -&gt; Instant.now() ([#8462](https://github.com/JiRaska/open-bank-oss/issues/8462)) ([09119bb](https://github.com/JiRaska/open-bank-oss/commit/09119bbcb2c79c5fda9310060cb97d537c777a93))

## [0.16.0](https://github.com/JiRaska/open-bank-oss/compare/v0.15.0...v0.16.0) (2026-09-08)


### Features

* **admin-ui:** link browser failure diagnostics ([#7049](https://github.com/JiRaska/open-bank-oss/issues/7049)) ([5409645](https://github.com/JiRaska/open-bank-oss/commit/5409645c46285ffe5483d745aaf89eed02810acf))


### Bug Fixes

* **standing-order,swift,tax-reporting:** entity timestamp defaults EPOCH -&gt; Instant.now() ([#8462](https://github.com/JiRaska/open-bank-oss/issues/8462)) ([09119bb](https://github.com/JiRaska/open-bank-oss/commit/09119bbcb2c79c5fda9310060cb97d537c777a93))

## [0.15.0](https://github.com/JiRaska/open-bank-oss/compare/v0.14.0...v0.15.0) (2026-09-08)


### Features

* **admin-ui:** link browser failure diagnostics ([#7049](https://github.com/JiRaska/open-bank-oss/issues/7049)) ([5409645](https://github.com/JiRaska/open-bank-oss/commit/5409645c46285ffe5483d745aaf89eed02810acf))


### Bug Fixes

* **standing-order,swift,tax-reporting:** entity timestamp defaults EPOCH -&gt; Instant.now() ([#8462](https://github.com/JiRaska/open-bank-oss/issues/8462)) ([09119bb](https://github.com/JiRaska/open-bank-oss/commit/09119bbcb2c79c5fda9310060cb97d537c777a93))

## [0.14.0](https://github.com/JiRaska/open-bank-oss/compare/v0.13.0...v0.14.0) (2026-09-08)


### Features

* **admin-ui:** link browser failure diagnostics ([#7049](https://github.com/JiRaska/open-bank-oss/issues/7049)) ([5409645](https://github.com/JiRaska/open-bank-oss/commit/5409645c46285ffe5483d745aaf89eed02810acf))


### Bug Fixes

* **standing-order,swift,tax-reporting:** entity timestamp defaults EPOCH -&gt; Instant.now() ([#8462](https://github.com/JiRaska/open-bank-oss/issues/8462)) ([09119bb](https://github.com/JiRaska/open-bank-oss/commit/09119bbcb2c79c5fda9310060cb97d537c777a93))

## [0.13.0](https://github.com/JiRaska/open-bank-oss/compare/v0.12.0...v0.13.0) (2026-09-08)


### Features

* **admin-ui:** link browser failure diagnostics ([#7049](https://github.com/JiRaska/open-bank-oss/issues/7049)) ([5409645](https://github.com/JiRaska/open-bank-oss/commit/5409645c46285ffe5483d745aaf89eed02810acf))


### Bug Fixes

* **standing-order,swift,tax-reporting:** entity timestamp defaults EPOCH -&gt; Instant.now() ([#8462](https://github.com/JiRaska/open-bank-oss/issues/8462)) ([09119bb](https://github.com/JiRaska/open-bank-oss/commit/09119bbcb2c79c5fda9310060cb97d537c777a93))

## [0.12.0](https://github.com/JiRaska/open-bank-oss/compare/v0.11.0...v0.12.0) (2026-09-08)


### Features

* **admin-ui:** link browser failure diagnostics ([#7049](https://github.com/JiRaska/open-bank-oss/issues/7049)) ([5409645](https://github.com/JiRaska/open-bank-oss/commit/5409645c46285ffe5483d745aaf89eed02810acf))


### Bug Fixes

* **standing-order,swift,tax-reporting:** entity timestamp defaults EPOCH -&gt; Instant.now() ([#8462](https://github.com/JiRaska/open-bank-oss/issues/8462)) ([09119bb](https://github.com/JiRaska/open-bank-oss/commit/09119bbcb2c79c5fda9310060cb97d537c777a93))

## [0.11.0](https://github.com/JiRaska/open-bank-oss/compare/v0.10.0...v0.11.0) (2026-09-08)


### Features

* **admin-ui:** link browser failure diagnostics ([#7049](https://github.com/JiRaska/open-bank-oss/issues/7049)) ([5409645](https://github.com/JiRaska/open-bank-oss/commit/5409645c46285ffe5483d745aaf89eed02810acf))


### Bug Fixes

* **standing-order,swift,tax-reporting:** entity timestamp defaults EPOCH -&gt; Instant.now() ([#8462](https://github.com/JiRaska/open-bank-oss/issues/8462)) ([09119bb](https://github.com/JiRaska/open-bank-oss/commit/09119bbcb2c79c5fda9310060cb97d537c777a93))

## [0.10.0](https://github.com/JiRaska/open-bank-oss/compare/v0.9.5...v0.10.0) (2026-09-08)


### Features

* **admin-ui:** link browser failure diagnostics ([#7049](https://github.com/JiRaska/open-bank-oss/issues/7049)) ([5409645](https://github.com/JiRaska/open-bank-oss/commit/5409645c46285ffe5483d745aaf89eed02810acf))

## [0.9.5](https://github.com/JiRaska/open-bank-oss/compare/v0.9.4...v0.9.5) (2026-09-03)


### Bug Fixes

* **standing-order,swift,tax-reporting:** entity timestamp defaults EPOCH -&gt; Instant.now() ([#8462](https://github.com/JiRaska/open-bank-oss/issues/8462)) ([09119bb](https://github.com/JiRaska/open-bank-oss/commit/09119bbcb2c79c5fda9310060cb97d537c777a93))

## [0.9.4](https://github.com/JiRaska/open-bank-oss/compare/v0.9.3...v0.9.4) (2026-08-22)


### Bug Fixes

* **fleet:** stop event handlers acking work they did not do, and gate it ([#5719](https://github.com/JiRaska/open-bank-oss/issues/5719)) ([7b1c78d](https://github.com/JiRaska/open-bank-oss/commit/7b1c78d5b6a7223a05ad9b52860f5e0aac7db9d3))

## [0.9.3](https://github.com/JiRaska/open-bank-oss/compare/v0.9.2...v0.9.3) (2026-08-21)


### Bug Fixes

* **admin-ui:** resolve the repo-fixable prod-readiness NO-GO causes (contract tests, undeployed component) ([#5896](https://github.com/JiRaska/open-bank-oss/issues/5896)) ([ab19734](https://github.com/JiRaska/open-bank-oss/commit/ab197343f09969b00b78cc1b4bd12fac97535aeb))

## [0.9.2](https://github.com/JiRaska/open-bank-oss/compare/v0.9.1...v0.9.2) (2026-08-21)


### Bug Fixes

* **admin-ui:** resolve the repo-fixable prod-readiness NO-GO causes (contract tests, undeployed component) ([#5896](https://github.com/JiRaska/open-bank-oss/issues/5896)) ([ab19734](https://github.com/JiRaska/open-bank-oss/commit/ab197343f09969b00b78cc1b4bd12fac97535aeb))

## [0.9.1](https://github.com/JiRaska/open-bank-oss/compare/v0.9.0...v0.9.1) (2026-08-02)


### Bug Fixes

* **infra:** make the per-service Dockerfiles honest, and keep them that way ([#3392](https://github.com/JiRaska/open-bank-oss/issues/3392)) ([21f2ff4](https://github.com/JiRaska/open-bank-oss/commit/21f2ff497fffb782162a5f8333ac6fff97d6c171)), closes [#3016](https://github.com/JiRaska/open-bank-oss/issues/3016)

## [0.9.0](https://github.com/JiRaska/open-bank-oss/compare/v0.8.0...v0.9.0) (2026-08-02)


### Features

* **tax-reporting:** own the §38d withholding filing (ADR-0180) ([#3007](https://github.com/JiRaska/open-bank-oss/issues/3007)) ([caecf69](https://github.com/JiRaska/open-bank-oss/commit/caecf69906f37f3a4a22faaaee8d2a21b1142328))

## [0.8.0](https://github.com/JiRaska/open-bank-oss/compare/v0.7.0...v0.8.0) (2026-08-02)


### Features

* **tax-reporting:** own the §38d withholding filing (ADR-0180) ([#3007](https://github.com/JiRaska/open-bank-oss/issues/3007)) ([caecf69](https://github.com/JiRaska/open-bank-oss/commit/caecf69906f37f3a4a22faaaee8d2a21b1142328))

## [0.7.0](https://github.com/JiRaska/open-bank-oss/compare/v0.6.0...v0.7.0) (2026-08-02)


### Features

* **tax-reporting:** own the §38d withholding filing (ADR-0180) ([#3007](https://github.com/JiRaska/open-bank-oss/issues/3007)) ([caecf69](https://github.com/JiRaska/open-bank-oss/commit/caecf69906f37f3a4a22faaaee8d2a21b1142328))

## [0.6.0](https://github.com/JiRaska/open-bank-oss/compare/v0.5.0...v0.6.0) (2026-08-02)


### Features

* **tax-reporting:** own the §38d withholding filing (ADR-0180) ([#3007](https://github.com/JiRaska/open-bank-oss/issues/3007)) ([caecf69](https://github.com/JiRaska/open-bank-oss/commit/caecf69906f37f3a4a22faaaee8d2a21b1142328))

## [0.5.0](https://github.com/JiRaska/open-bank-oss/compare/v0.4.0...v0.5.0) (2026-08-02)


### Features

* **tax-reporting:** own the §38d withholding filing (ADR-0180) ([#3007](https://github.com/JiRaska/open-bank-oss/issues/3007)) ([caecf69](https://github.com/JiRaska/open-bank-oss/commit/caecf69906f37f3a4a22faaaee8d2a21b1142328))

## [0.4.0](https://github.com/JiRaska/open-bank-oss/compare/v0.3.0...v0.4.0) (2026-08-02)


### Features

* **tax-reporting:** own the §38d withholding filing (ADR-0180) ([#3007](https://github.com/JiRaska/open-bank-oss/issues/3007)) ([caecf69](https://github.com/JiRaska/open-bank-oss/commit/caecf69906f37f3a4a22faaaee8d2a21b1142328))

## [0.3.0](https://github.com/JiRaska/open-bank-oss/compare/v0.2.0...v0.3.0) (2026-08-02)


### Features

* **tax-reporting:** own the §38d withholding filing (ADR-0180) ([#3007](https://github.com/JiRaska/open-bank-oss/issues/3007)) ([caecf69](https://github.com/JiRaska/open-bank-oss/commit/caecf69906f37f3a4a22faaaee8d2a21b1142328))

## [0.2.0](https://github.com/JiRaska/open-bank-oss/compare/v0.1.0...v0.2.0) (2026-08-02)


### Features

* **tax-reporting:** own the §38d withholding filing (ADR-0180) ([#3007](https://github.com/JiRaska/open-bank-oss/issues/3007)) ([caecf69](https://github.com/JiRaska/open-bank-oss/commit/caecf69906f37f3a4a22faaaee8d2a21b1142328))
