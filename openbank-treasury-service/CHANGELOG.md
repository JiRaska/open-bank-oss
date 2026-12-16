# Changelog

## [0.23.2](https://github.com/JiRaska/open-bank-oss/compare/treasury-service-v0.23.1...treasury-service-v0.23.2) (2026-12-16)


### Bug Fixes

* **libs:** classify close evidence outcomes ([#18983](https://github.com/JiRaska/open-bank-oss/issues/18983)) ([4cac6d4](https://github.com/JiRaska/open-bank-oss/commit/4cac6d42eccf1f5a9c95ec8e704bd17845f9d923))

## [0.23.1](https://github.com/JiRaska/open-bank-oss/compare/treasury-service-v0.23.0...treasury-service-v0.23.1) (2026-12-15)


### Bug Fixes

* **libs-domain:** shared ISO 6166 ISIN validator ([#18941](https://github.com/JiRaska/open-bank-oss/issues/18941)) ([82e35e8](https://github.com/JiRaska/open-bank-oss/commit/82e35e8c4fb1b554771fa26fba8cfb0a087512e9))

## [0.23.0](https://github.com/JiRaska/open-bank-oss/compare/treasury-service-v0.22.1...treasury-service-v0.23.0) (2026-11-23)


### Features

* **treasury:** pre-booking funding check and TreasuryFundingExceeded alert ([#16827](https://github.com/JiRaska/open-bank-oss/issues/16827)) ([6a3cc97](https://github.com/JiRaska/open-bank-oss/commit/6a3cc970dd2be8560003c4b6af8f0e671fa9a1aa))

## [0.22.1](https://github.com/JiRaska/open-bank-oss/compare/treasury-service-v0.22.0...treasury-service-v0.22.1) (2026-11-16)


### Bug Fixes

* **transaction,treasury:** reload outbound mTLS client certificates ([#16419](https://github.com/JiRaska/open-bank-oss/issues/16419)) ([ce623cf](https://github.com/JiRaska/open-bank-oss/commit/ce623cfa01cb3214502c196bba6dafb7c28546e3))

## [0.22.0](https://github.com/JiRaska/open-bank-oss/compare/treasury-service-v0.21.0...treasury-service-v0.22.0) (2026-11-15)


### Features

* **treasury:** close a never-matching nostro break by four-eyes manual resolution ([#15580](https://github.com/JiRaska/open-bank-oss/issues/15580)) ([cd462e4](https://github.com/JiRaska/open-bank-oss/commit/cd462e411b918a1e121a5e7b2736ab2ee201089a))

## [0.21.0](https://github.com/JiRaska/open-bank-oss/compare/treasury-service-v0.20.4...treasury-service-v0.21.0) (2026-11-09)


### Features

* **lending:** deliver lending, billing and treasury close evidence ([#14181](https://github.com/JiRaska/open-bank-oss/issues/14181)) ([458d4dd](https://github.com/JiRaska/open-bank-oss/commit/458d4dd972dfe37baf3f4da4fed608a8924fa3a1))

## [0.20.4](https://github.com/JiRaska/open-bank-oss/compare/treasury-service-v0.20.3...treasury-service-v0.20.4) (2026-11-06)


### Bug Fixes

* **treasury:** re-reconcile open nostro breaks past the lookback window ([#14824](https://github.com/JiRaska/open-bank-oss/issues/14824)) ([881ad6f](https://github.com/JiRaska/open-bank-oss/commit/881ad6fd854e213260c0ebce48e8f0caa417ee5b))

## [0.20.3](https://github.com/JiRaska/open-bank-oss/compare/treasury-service-v0.20.2...treasury-service-v0.20.3) (2026-11-06)


### Bug Fixes

* **treasury:** answer 400, not 500, for a null element in a reference import ([#14776](https://github.com/JiRaska/open-bank-oss/issues/14776)) ([cbb05c3](https://github.com/JiRaska/open-bank-oss/commit/cbb05c3be053bf5f0dc9e966175f877f55af2098))

## [0.20.2](https://github.com/JiRaska/open-bank-oss/compare/treasury-service-v0.20.1...treasury-service-v0.20.2) (2026-11-03)


### Bug Fixes

* **treasury-service:** document validation 400s as ProblemDetail ([#14490](https://github.com/JiRaska/open-bank-oss/issues/14490)) ([3be4283](https://github.com/JiRaska/open-bank-oss/commit/3be4283991e6d78b91b42f925a0e7c35bc4f1d3b))
* **treasury:** bind the day-close Idempotency-Key to the request ([#14388](https://github.com/JiRaska/open-bank-oss/issues/14388)) ([d117fcd](https://github.com/JiRaska/open-bank-oss/commit/d117fcd608816ccc6f2a66b2bbd43ae9162020b9))

## [0.20.1](https://github.com/JiRaska/open-bank-oss/compare/treasury-service-v0.20.0...treasury-service-v0.20.1) (2026-11-01)


### Bug Fixes

* **treasury:** alias SettlementRail to the iso20022 library enum ([#14381](https://github.com/JiRaska/open-bank-oss/issues/14381)) ([b2d7745](https://github.com/JiRaska/open-bank-oss/commit/b2d774577f4fb02619ef3483ad7f7d52d4f0f5f7))

## [0.20.0](https://github.com/JiRaska/open-bank-oss/compare/treasury-service-v0.19.1...treasury-service-v0.20.0) (2026-10-30)


### Features

* **treasury:** posting matrix, credit exposure and day completion for every product ([#14182](https://github.com/JiRaska/open-bank-oss/issues/14182)) ([cd115b6](https://github.com/JiRaska/open-bank-oss/commit/cd115b635d8ac6d16c7fb33dd3bd4b276432ebd9))


### Bug Fixes

* **treasury:** record a posting intent before the ledger call ([#14220](https://github.com/JiRaska/open-bank-oss/issues/14220)) ([059840b](https://github.com/JiRaska/open-bank-oss/commit/059840b74eb1f495df083e12296842ad4dbd4d80))

## [0.19.1](https://github.com/JiRaska/open-bank-oss/compare/treasury-service-v0.19.0...treasury-service-v0.19.1) (2026-10-30)


### Bug Fixes

* **treasury:** compare nostro balances by value date ([#14218](https://github.com/JiRaska/open-bank-oss/issues/14218)) ([e46468b](https://github.com/JiRaska/open-bank-oss/commit/e46468bf92ef3ae2dcd98705bf9fe08708a78a42))

## [0.19.0](https://github.com/JiRaska/open-bank-oss/compare/treasury-service-v0.18.0...treasury-service-v0.19.0) (2026-10-29)


### Features

* **treasury:** day-close participant - report the hourly accrual and the day's deal journals (ADR-0342) ([#13882](https://github.com/JiRaska/open-bank-oss/issues/13882)) ([8408b38](https://github.com/JiRaska/open-bank-oss/commit/8408b38cd8954afb0a55c623b18d933bc836eae8))

## [0.18.0](https://github.com/JiRaska/open-bank-oss/compare/treasury-service-v0.17.1...treasury-service-v0.18.0) (2026-10-28)


### Features

* **treasury:** custodian portfolio statements and the period-end portfolio for tax reporting ([#13992](https://github.com/JiRaska/open-bank-oss/issues/13992)) ([c82147c](https://github.com/JiRaska/open-bank-oss/commit/c82147c20901a6fe7c6f5d6639f0f8cb54e82c4e))

## [0.17.1](https://github.com/JiRaska/open-bank-oss/compare/treasury-service-v0.17.0...treasury-service-v0.17.1) (2026-10-26)


### Bug Fixes

* **treasury:** versioned deal saves, override eligibility and a reference-only editor role ([#13756](https://github.com/JiRaska/open-bank-oss/issues/13756)) ([e710754](https://github.com/JiRaska/open-bank-oss/commit/e71075488dcfb88c5deb10d426c00d27e5dfa051))

## [0.17.0](https://github.com/JiRaska/open-bank-oss/compare/treasury-service-v0.16.0...treasury-service-v0.17.0) (2026-10-26)


### Features

* **treasury:** fixings, the market-data quality gate, IRS and FRA cash flows (ADR-0344 phase 1a) ([#13643](https://github.com/JiRaska/open-bank-oss/issues/13643)) ([f083272](https://github.com/JiRaska/open-bank-oss/commit/f083272cf895df63fa4093255be9cad5fd9b61e5))


### Bug Fixes

* **treasury:** re-check deal state under the lock before applying a fixing ([#13846](https://github.com/JiRaska/open-bank-oss/issues/13846)) ([631e0f6](https://github.com/JiRaska/open-bank-oss/commit/631e0f615de566129ebad1e28718f0206706daa6))

## [0.16.0](https://github.com/JiRaska/open-bank-oss/compare/treasury-service-v0.15.1...treasury-service-v0.16.0) (2026-10-24)


### Features

* **treasury:** reference data and the cash-flow ledger for the five existing products (ADR-0344 phase 0) ([#13614](https://github.com/JiRaska/open-bank-oss/issues/13614)) ([42eec93](https://github.com/JiRaska/open-bank-oss/commit/42eec93ad9ee5c85728242d9b559515037391274))

## [0.15.1](https://github.com/JiRaska/open-bank-oss/compare/treasury-service-v0.15.0...treasury-service-v0.15.1) (2026-10-20)


### Bug Fixes

* **treasury:** reverse per GL account what was posted there, fail closed ([#13412](https://github.com/JiRaska/open-bank-oss/issues/13412)) ([84e3f7c](https://github.com/JiRaska/open-bank-oss/commit/84e3f7c773eb1a4021dafd08015bf56f3dd37902)), closes [#13411](https://github.com/JiRaska/open-bank-oss/issues/13411)

## [0.15.0](https://github.com/JiRaska/open-bank-oss/compare/treasury-service-v0.14.0...treasury-service-v0.15.0) (2026-10-19)


### Features

* **billing:** price fees from the pinned catalog revision, post by accounting class (ADR-0341) ([#13209](https://github.com/JiRaska/open-bank-oss/issues/13209)) ([dcd911c](https://github.com/JiRaska/open-bank-oss/commit/dcd911cea88eaa7b38cb7192ab89de830400b5a9))

## [0.14.0](https://github.com/JiRaska/open-bank-oss/compare/treasury-service-v0.13.1...treasury-service-v0.14.0) (2026-10-19)


### Features

* **ledger:** own the accountingClass to GL map; treasury posts by class (ADR-0341) ([#13205](https://github.com/JiRaska/open-bank-oss/issues/13205)) ([b936611](https://github.com/JiRaska/open-bank-oss/commit/b936611a8c9f622a076b30377e0757485c29a6f6))

## [0.13.1](https://github.com/JiRaska/open-bank-oss/compare/treasury-service-v0.13.0...treasury-service-v0.13.1) (2026-10-14)


### Bug Fixes

* audit follow-ups 4-12 — live rules.yaml reads, timeout/pool gates, ADR staleness gate, coverage floors ([#12773](https://github.com/JiRaska/open-bank-oss/issues/12773)) ([09377e6](https://github.com/JiRaska/open-bank-oss/commit/09377e6fe51a06df94b5ad8040c5cc1478c3d416))

## [0.13.0](https://github.com/JiRaska/open-bank-oss/compare/treasury-service-v0.12.0...treasury-service-v0.13.0) (2026-10-09)


### Features

* **libs:** purge SENT outbox rows fleet-wide with one shared retention job ([#11899](https://github.com/JiRaska/open-bank-oss/issues/11899)) ([b322ed7](https://github.com/JiRaska/open-bank-oss/commit/b322ed7116137ecc8f132dc79cd79444c995bb2f))

## [0.12.0](https://github.com/JiRaska/open-bank-oss/compare/treasury-service-v0.11.1...treasury-service-v0.12.0) (2026-10-04)


### Features

* **treasury:** enforce product limits at submit and re-check at approval ([#11997](https://github.com/JiRaska/open-bank-oss/issues/11997)) ([b17185e](https://github.com/JiRaska/open-bank-oss/commit/b17185e44d1ac92709f178ea663ef0cef84d5bdd))


### Bug Fixes

* **docs:** keep every runnable service documentation current ([#11989](https://github.com/JiRaska/open-bank-oss/issues/11989)) ([88b6e08](https://github.com/JiRaska/open-bank-oss/commit/88b6e087386cd885badf22f75cc4694faa0f30bd))


### Security

* **libs,infra:** harden XML/TLS and patch LiteLLM PyJWT ([#12036](https://github.com/JiRaska/open-bank-oss/issues/12036)) ([66a1099](https://github.com/JiRaska/open-bank-oss/commit/66a109909a55ada01edea51509d33c9190ec666f))

## [0.11.1](https://github.com/JiRaska/open-bank-oss/compare/treasury-service-v0.11.0...treasury-service-v0.11.1) (2026-10-03)


### Bug Fixes

* **treasury:** date nostro breaks on the Prague bank day, not the pod's UTC day ([#11822](https://github.com/JiRaska/open-bank-oss/issues/11822)) ([cf8187c](https://github.com/JiRaska/open-bank-oss/commit/cf8187c3ccebaf8edc603dbe9b00f30a8c5a8633))

## [0.11.0](https://github.com/JiRaska/open-bank-oss/compare/treasury-service-v0.10.0...treasury-service-v0.11.0) (2026-10-02)


### Features

* **admin-ui:** make the treasury deal detail readable for a dealer ([#11711](https://github.com/JiRaska/open-bank-oss/issues/11711)) ([b6efd39](https://github.com/JiRaska/open-bank-oss/commit/b6efd395b570f42a68ca561ecb06440e561d03a0))
* **treasury:** age nostro reconciliation breaks, alert on aged ones, accept MT940 ([#11673](https://github.com/JiRaska/open-bank-oss/issues/11673)) ([396fff7](https://github.com/JiRaska/open-bank-oss/commit/396fff740047221b2d820d311648344ec590c65c))


### Bug Fixes

* **treasury:** actual vs projected daily position, Prague day, Czech UI ([#11708](https://github.com/JiRaska/open-bank-oss/issues/11708)) ([c5470b8](https://github.com/JiRaska/open-bank-oss/commit/c5470b871282135b61e77a23408f35fdaf3f28d4))
* **treasury:** take deal business dates in the bank zone, not the JVM's ([#11717](https://github.com/JiRaska/open-bank-oss/issues/11717)) ([923a379](https://github.com/JiRaska/open-bank-oss/commit/923a37993edd585c1920a1e6b53cdd9eb6add788))

## [0.10.0](https://github.com/JiRaska/open-bank-oss/compare/treasury-service-v0.9.0...treasury-service-v0.10.0) (2026-09-30)


### Features

* **treasury:** simulated counterparties quote off the risk engine's curve set ([#11555](https://github.com/JiRaska/open-bank-oss/issues/11555)) ([6933a2b](https://github.com/JiRaska/open-bank-oss/commit/6933a2b9da6ae25cff16ab11c2fe548764fa68b2))

## [0.9.0](https://github.com/JiRaska/open-bank-oss/compare/treasury-service-v0.8.0...treasury-service-v0.9.0) (2026-09-30)


### Features

* **treasury:** reconcile foreign-currency nostros on native ledger balances ([#11113](https://github.com/JiRaska/open-bank-oss/issues/11113)) ([8b87841](https://github.com/JiRaska/open-bank-oss/commit/8b87841d4924961c30559094143a55d0e894ab08))

## [0.8.0](https://github.com/JiRaska/open-bank-oss/compare/treasury-service-v0.7.0...treasury-service-v0.8.0) (2026-09-29)


### Features

* **treasury:** let an AI assistant draft deals it can never book ([#11121](https://github.com/JiRaska/open-bank-oss/issues/11121)) ([41a371c](https://github.com/JiRaska/open-bank-oss/commit/41a371c0952a0ff7555839041e192680e429dea2))

## [0.7.0](https://github.com/JiRaska/open-bank-oss/compare/treasury-service-v0.6.0...treasury-service-v0.7.0) (2026-09-29)


### Features

* **treasury:** book and settle FX spot deals ([#11041](https://github.com/JiRaska/open-bank-oss/issues/11041)) ([6a789fd](https://github.com/JiRaska/open-bank-oss/commit/6a789fdd129205de2c5c7490b46cacec419cb5a6))

## [0.6.0](https://github.com/JiRaska/open-bank-oss/compare/treasury-service-v0.5.0...treasury-service-v0.6.0) (2026-09-29)


### Features

* **treasury:** reconcile nostro accounts against camt.053 statements ([#11052](https://github.com/JiRaska/open-bank-oss/issues/11052)) ([5aa4f37](https://github.com/JiRaska/open-bank-oss/commit/5aa4f3714104ed3815c1c9a67ae14e6972d53bed))

## [0.5.0](https://github.com/JiRaska/open-bank-oss/compare/treasury-service-v0.4.0...treasury-service-v0.5.0) (2026-09-28)


### Features

* **treasury:** show counterparty limit utilisation ([#11036](https://github.com/JiRaska/open-bank-oss/issues/11036)) ([64c0aeb](https://github.com/JiRaska/open-bank-oss/commit/64c0aeb0c1749445075490f3f5758fb15427b492))

## [0.4.0](https://github.com/JiRaska/open-bank-oss/compare/treasury-service-v0.3.0...treasury-service-v0.4.0) (2026-09-27)


### Features

* **treasury:** borrow overnight from the ČNB lombard facility ([#11087](https://github.com/JiRaska/open-bank-oss/issues/11087)) ([7583657](https://github.com/JiRaska/open-bank-oss/commit/75836579e3f5589198dbf89eaac1065be24733de))

## [0.3.0](https://github.com/JiRaska/open-bank-oss/compare/treasury-service-v0.2.0...treasury-service-v0.3.0) (2026-09-26)


### Features

* **treasury:** daily interest accrual on settled deals ([#10992](https://github.com/JiRaska/open-bank-oss/issues/10992)) ([1d42529](https://github.com/JiRaska/open-bank-oss/commit/1d425298e1d9aeaa2943e45e851a8663a6fc54a5)), closes [#10896](https://github.com/JiRaska/open-bank-oss/issues/10896)
* **treasury:** senior override of a counterparty-limit breach ([#10995](https://github.com/JiRaska/open-bank-oss/issues/10995)) ([767d83e](https://github.com/JiRaska/open-bank-oss/commit/767d83e5bbb35aecaebd6e16065f06318ef4fef9))

## [0.2.0](https://github.com/JiRaska/open-bank-oss/compare/treasury-service-v0.1.0...treasury-service-v0.2.0) (2026-09-25)


### Features

* **treasury:** money-market deal service MVP — four-eyes booking, ledger posting, ČNB facility as HQLA (ADR-0315) ([#10872](https://github.com/JiRaska/open-bank-oss/issues/10872)) ([dad4c4b](https://github.com/JiRaska/open-bank-oss/commit/dad4c4b2801b03ca58cf3d50153310e0066d7ad0))
