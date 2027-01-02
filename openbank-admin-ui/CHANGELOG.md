# Changelog

## [6.21.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v6.20.0...admin-ui-v6.21.0) (2027-01-02)


### Features

* **finrep:** report FINREP F 12.01 and F 12.02 from recorded allowance movements ([#21086](https://github.com/JiRaska/open-bank-oss/issues/21086)) ([00a3a64](https://github.com/JiRaska/open-bank-oss/commit/00a3a647b5859710813c36fa32ccab2f385d9408))
* **infra:** add a daily OpenBao snapshot with a restore runbook ([#20928](https://github.com/JiRaska/open-bank-oss/issues/20928)) ([25e5cf9](https://github.com/JiRaska/open-bank-oss/commit/25e5cf951ca764608bce4bb002c94885fe9f7d7d))
* **infra:** deliver the index secret of the party tax id ([#20924](https://github.com/JiRaska/open-bank-oss/issues/20924)) ([ef83de6](https://github.com/JiRaska/open-bank-oss/commit/ef83de68f9236da907b03e984d5f6f2018c463e7))
* **psd2:** initiate payments through the real payment services ([#21033](https://github.com/JiRaska/open-bank-oss/issues/21033)) ([9d18c4c](https://github.com/JiRaska/open-bank-oss/commit/9d18c4c5efc7a15bb6dd08174a13ef847d6055e3))
* **sepa-payment:** add the status HELD for a payment parked before it is sent ([#21089](https://github.com/JiRaska/open-bank-oss/issues/21089)) ([e153c84](https://github.com/JiRaska/open-bank-oss/commit/e153c847a9c4c12306a21423152896472c8a5ebd)), refs [#15724](https://github.com/JiRaska/open-bank-oss/issues/15724)


### Bug Fixes

* **customer-edge:** scope caller keys and report the booked exchange ([#21104](https://github.com/JiRaska/open-bank-oss/issues/21104)) ([f6e791f](https://github.com/JiRaska/open-bank-oss/commit/f6e791f63799fac4ca5c1f1ab6054f6a73bf2b40))

## [6.20.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v6.19.0...admin-ui-v6.20.0) (2027-01-01)


### Features

* **infra:** sign people into the MobSF web UI through Keycloak ([#20969](https://github.com/JiRaska/open-bank-oss/issues/20969)) ([cc6be4b](https://github.com/JiRaska/open-bank-oss/commit/cc6be4b6daa01a8f16a7854b41b9bcf945869bf9))

## [6.19.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v6.18.0...admin-ui-v6.19.0) (2027-01-01)


### Features

* **admin-ui:** show who filed a protected-account request and the entered account ([#21043](https://github.com/JiRaska/open-bank-oss/issues/21043)) ([628734f](https://github.com/JiRaska/open-bank-oss/commit/628734ff730c1294adb836202287ea2139df9c19))


### Bug Fixes

* **admin-ui:** deny demo access to SBOM, C7, and Pyrra evidence ([#20828](https://github.com/JiRaska/open-bank-oss/issues/20828)) ([2297ec7](https://github.com/JiRaska/open-bank-oss/commit/2297ec761c5bc3376792af4117d4fb9fadd743cc))
* **admin-ui:** load the style editor only once the operator is known ([#20971](https://github.com/JiRaska/open-bank-oss/issues/20971)) ([dfc9eca](https://github.com/JiRaska/open-bank-oss/commit/dfc9eca4e7b72b158f26b49187ccd69800aebd66))
* **admin-ui:** unblock the glob security update for Sentry tooling ([#20880](https://github.com/JiRaska/open-bank-oss/issues/20880)) ([c85ac69](https://github.com/JiRaska/open-bank-oss/commit/c85ac696e9653e965dfecadbb8501abd5d3ed4d7))
* **infra:** declare the litellm-db ingress policy including the metrics port ([#20917](https://github.com/JiRaska/open-bank-oss/issues/20917)) ([42497b8](https://github.com/JiRaska/open-bank-oss/commit/42497b801c6a99a85d6d73e6221db1d0bf4adda1))

## [6.18.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v6.17.0...admin-ui-v6.18.0) (2026-12-31)


### Features

* **infra:** declare the key and identity that seal the party tax id ([#20335](https://github.com/JiRaska/open-bank-oss/issues/20335)) ([4f500b1](https://github.com/JiRaska/open-bank-oss/commit/4f500b11993d5c3983c75a9bc4f70ea59fde245f))
* **infra:** run MobSF for the app's release binary scan ([#20881](https://github.com/JiRaska/open-bank-oss/issues/20881)) ([16e1cb5](https://github.com/JiRaska/open-bank-oss/commit/16e1cb52d43ce9b66b81968f28d3e1c982eb8790))

## [6.17.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v6.16.0...admin-ui-v6.17.0) (2026-12-31)


### Features

* **lending:** compare repayment splits with the signed product IR ([#20425](https://github.com/JiRaska/open-bank-oss/issues/20425)) ([ae8a9c4](https://github.com/JiRaska/open-bank-oss/commit/ae8a9c4eaf71faa30059d9d7fb93eb2a58770246))

## [6.16.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v6.15.3...admin-ui-v6.16.0) (2026-12-30)


### Features

* **admin-ui:** show scheduled jobs and overlapping runs by domain and customer impact ([#20848](https://github.com/JiRaska/open-bank-oss/issues/20848)) ([5b878a8](https://github.com/JiRaska/open-bank-oss/commit/5b878a8380297b086ad56817bb7c320960143b96))
* **factoring-service:** review debtor limits independently and show verified company exposure ([#20757](https://github.com/JiRaska/open-bank-oss/issues/20757)) ([0975d7b](https://github.com/JiRaska/open-bank-oss/commit/0975d7b893efe84f6e0fefe125af2114dd7b763f))


### Security

* **legal-process:** extend admin elevation to account, balance and restricted legal matters ([#20329](https://github.com/JiRaska/open-bank-oss/issues/20329)) ([155ba48](https://github.com/JiRaska/open-bank-oss/commit/155ba48f11b9e4f7222eb4c650f4be04773a1022))

## [6.15.3](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v6.15.2...admin-ui-v6.15.3) (2026-12-30)


### Bug Fixes

* **admin-ui:** deny demo access to remaining vulnerability evidence ([#20825](https://github.com/JiRaska/open-bank-oss/issues/20825)) ([f3ef644](https://github.com/JiRaska/open-bank-oss/commit/f3ef644313dabdc0c2d9d1340f86eb5128f8d222)), refs [#20824](https://github.com/JiRaska/open-bank-oss/issues/20824)
* **admin-ui:** recover draft submission after session expiry ([#20768](https://github.com/JiRaska/open-bank-oss/issues/20768)) ([5b26831](https://github.com/JiRaska/open-bank-oss/commit/5b26831653fa96930c1055d678c9d7f29e8efd03))

## [6.15.2](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v6.15.1...admin-ui-v6.15.2) (2026-12-29)


### Bug Fixes

* **admin-ui:** require administrator access for security evidence ([#20810](https://github.com/JiRaska/open-bank-oss/issues/20810)) ([e46ca04](https://github.com/JiRaska/open-bank-oss/commit/e46ca0479b1e82bc07dc9e4d56fa49c7eafe265f))

## [6.15.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v6.15.0...admin-ui-v6.15.1) (2026-12-29)


### Bug Fixes

* **ci:** handle empty deadline scans and bound test history memory ([#20802](https://github.com/JiRaska/open-bank-oss/issues/20802)) ([25143a3](https://github.com/JiRaska/open-bank-oss/commit/25143a3a6a718b5384f0f3a89efb429ff1185a70)), refs [#20782](https://github.com/JiRaska/open-bank-oss/issues/20782) [#20360](https://github.com/JiRaska/open-bank-oss/issues/20360)

## [6.15.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v6.14.0...admin-ui-v6.15.0) (2026-12-28)


### Features

* **infra:** expand sandbox posture evidence ([#20776](https://github.com/JiRaska/open-bank-oss/issues/20776)) ([cd77029](https://github.com/JiRaska/open-bank-oss/commit/cd770296bc56edb5cbf5afec1709ca210e8c0e1f))

## [6.14.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v6.13.0...admin-ui-v6.14.0) (2026-12-28)


### Features

* **finrep:** derive F 18.00 and F 19.00 from recorded credit quality ([#20649](https://github.com/JiRaska/open-bank-oss/issues/20649)) ([80fe6c5](https://github.com/JiRaska/open-bank-oss/commit/80fe6c5bcf212d5ec66d6b53078efe0b22fd4e73))
* **lending:** repay an amount by the loan's pinned allocation order ([#20365](https://github.com/JiRaska/open-bank-oss/issues/20365)) ([4131b71](https://github.com/JiRaska/open-bank-oss/commit/4131b71602a2c3ee4cb703d10c8a7764e7e32f25))
* **psd2:** serve XS2A over TLS with a trust store of TPP issuers ([#20339](https://github.com/JiRaska/open-bank-oss/issues/20339)) ([8d7ca7d](https://github.com/JiRaska/open-bank-oss/commit/8d7ca7d85e4e394abcc34e593ea2099b60b75078))

## [6.13.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v6.12.0...admin-ui-v6.13.0) (2026-12-26)


### Features

* **admin-ui:** display scoped operational resilience assessments ([#20110](https://github.com/JiRaska/open-bank-oss/issues/20110)) ([dcaaec2](https://github.com/JiRaska/open-bank-oss/commit/dcaaec219cd66bda771dd2a143b4933caf9e0a3a))

## [6.12.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v6.11.0...admin-ui-v6.12.0) (2026-12-26)


### Features

* **vuln-intel-watcher:** note every running critical CVE, with the CVE Program as second source ([#20531](https://github.com/JiRaska/open-bank-oss/issues/20531)) ([40801fa](https://github.com/JiRaska/open-bank-oss/commit/40801fa6f3e637045383936f2b56d5c5a4301e03))


### Bug Fixes

* **admin-ui:** give crypto inventory rows line-independent ids ([#20526](https://github.com/JiRaska/open-bank-oss/issues/20526)) ([c3952c2](https://github.com/JiRaska/open-bank-oss/commit/c3952c21a975ec4a5e02f380af57336c5fd4072d)), refs [#18710](https://github.com/JiRaska/open-bank-oss/issues/18710)
* **infra:** give admin-ui the vuln-intel watcher address ([#20488](https://github.com/JiRaska/open-bank-oss/issues/20488)) ([1dfdd2d](https://github.com/JiRaska/open-bank-oss/commit/1dfdd2d014142c1fa29834305b385452511c9652))
* **infra:** pin CI runners to runner 2.339.1 and let setup-java find the preloaded JDK ([#20501](https://github.com/JiRaska/open-bank-oss/issues/20501)) ([45a20b5](https://github.com/JiRaska/open-bank-oss/commit/45a20b593800d6b3de34e7f3b9f8ab6c7f33068b))

## [6.11.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v6.10.0...admin-ui-v6.11.0) (2026-12-26)


### Features

* **admin-ui:** inventory balance-service's legal-process client certificate ([#20355](https://github.com/JiRaska/open-bank-oss/issues/20355)) ([9ce5c0a](https://github.com/JiRaska/open-bank-oss/commit/9ce5c0a9ddda75ec7b1d5db6caaa74dea6070bfb))
* **admin-ui:** refresh the private posture overview daily ([#20323](https://github.com/JiRaska/open-bank-oss/issues/20323)) ([a851ac9](https://github.com/JiRaska/open-bank-oss/commit/a851ac9185548a9220edfcb5674efe3df972376a))
* **customer-edge:** bind the payee check into SEPA payment authentication ([#20347](https://github.com/JiRaska/open-bank-oss/issues/20347)) ([7a9ad11](https://github.com/JiRaska/open-bank-oss/commit/7a9ad117994120e3c9c38f6cf4cf98b06487d979))
* **tax-reporting:** report missed deadlines and the returns that cannot be judged ([#20368](https://github.com/JiRaska/open-bank-oss/issues/20368)) ([b155408](https://github.com/JiRaska/open-bank-oss/commit/b15540879f28ccde3a1c517f237e6d65ad906e05))


### Bug Fixes

* **admin-ui:** measure the zone map's age against the caller's clock ([#20504](https://github.com/JiRaska/open-bank-oss/issues/20504)) ([bc58968](https://github.com/JiRaska/open-bank-oss/commit/bc58968d5c3a5dbd01b246f15098e162822ee0d0)), refs [#20503](https://github.com/JiRaska/open-bank-oss/issues/20503)
* **admin-ui:** raise the content snapshot limit to 12 MiB ([#20491](https://github.com/JiRaska/open-bank-oss/issues/20491)) ([25288b0](https://github.com/JiRaska/open-bank-oss/commit/25288b0c3d3cb875db8dcaf622f2108fa0244fac)), refs [#20490](https://github.com/JiRaska/open-bank-oss/issues/20490)


### Security

* **admin-ui:** upgrade busybox in the runtime image ([#20358](https://github.com/JiRaska/open-bank-oss/issues/20358)) ([f1efa4d](https://github.com/JiRaska/open-bank-oss/commit/f1efa4d83503d503bdb7f55b0c6e25c172862d7e))
* **legal-process:** reject and list pending admin elevations, verify them for other services ([#20353](https://github.com/JiRaska/open-bank-oss/issues/20353)) ([07145dc](https://github.com/JiRaska/open-bank-oss/commit/07145dcb0e73bbd2450ef4846afd3a9d213f29c3))

## [6.10.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v6.9.0...admin-ui-v6.10.0) (2026-12-25)


### Features

* **vuln-intel-watcher:** keep triage notes private and show them in admin-ui ([#20324](https://github.com/JiRaska/open-bank-oss/issues/20324)) ([91f2d0e](https://github.com/JiRaska/open-bank-oss/commit/91f2d0e6fed1f3771010c33e4648523c154d3e63))


### Bug Fixes

* **admin-ui:** count PostgreSQL pins from the registry mirror ([#20459](https://github.com/JiRaska/open-bank-oss/issues/20459)) ([f812830](https://github.com/JiRaska/open-bank-oss/commit/f812830907601968706da3a93b708f215df6120c))
* **admin-ui:** offer account products when the catalog also sells loans ([#20426](https://github.com/JiRaska/open-bank-oss/issues/20426)) ([7523e8a](https://github.com/JiRaska/open-bank-oss/commit/7523e8a854b17ddc1f56a74e0f8fc85f01e11336)), refs [#20423](https://github.com/JiRaska/open-bank-oss/issues/20423)

## [6.9.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v6.8.1...admin-ui-v6.9.0) (2026-12-24)


### Features

* **admin-ui:** open documented diagrams as an editable sketch ([#20305](https://github.com/JiRaska/open-bank-oss/issues/20305)) ([7b6ea31](https://github.com/JiRaska/open-bank-oss/commit/7b6ea31510fd086afaad7923a38517e4baa8dcfc))

## [6.8.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v6.8.0...admin-ui-v6.8.1) (2026-12-23)


### Bug Fixes

* **engagement:** keep the arrears exclusion until every loan is cured ([#20216](https://github.com/JiRaska/open-bank-oss/issues/20216)) ([9883e69](https://github.com/JiRaska/open-bank-oss/commit/9883e69a0f7eb341a4a1f4f9384685ea766f5776))

## [6.8.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v6.7.0...admin-ui-v6.8.0) (2026-12-23)


### Features

* **admin-ui:** add a factoring workbench for officers ([#19314](https://github.com/JiRaska/open-bank-oss/issues/19314)) ([694f2c7](https://github.com/JiRaska/open-bank-oss/commit/694f2c77a2bb034fe1f4c96c8534eb0f24438372))
* **operational-resilience:** evaluate scoped governed regime packs ([#20100](https://github.com/JiRaska/open-bank-oss/issues/20100)) ([1ed8479](https://github.com/JiRaska/open-bank-oss/commit/1ed8479cd4f4a2068532253e2c69c73d9ad893d5))


### Security

* **admin-ui:** raise es-toolkit to 1.54.0 ([#20219](https://github.com/JiRaska/open-bank-oss/issues/20219)) ([a8889f0](https://github.com/JiRaska/open-bank-oss/commit/a8889f06d394277d5081604a45f91b178b1d9d0c))

## [6.7.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v6.6.0...admin-ui-v6.7.0) (2026-12-22)


### Features

* **factoring:** bring the sandbox proof of concept into Git with complete accounting ([#19292](https://github.com/JiRaska/open-bank-oss/issues/19292)) ([a3272ad](https://github.com/JiRaska/open-bank-oss/commit/a3272adb56462432a87e5456a52185e3cc81bab3))
* **operational-resilience:** scaffold service foundation ([#20099](https://github.com/JiRaska/open-bank-oss/issues/20099)) ([d0ea79b](https://github.com/JiRaska/open-bank-oss/commit/d0ea79b8d0bcbd76ffe7a34fcc5c32601ec72e11))

## [6.6.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v6.5.0...admin-ui-v6.6.0) (2026-12-22)


### Features

* **ledger:** add dedicated factoring posting intents ([#19637](https://github.com/JiRaska/open-bank-oss/issues/19637)) ([a563efa](https://github.com/JiRaska/open-bank-oss/commit/a563efa3029ec0e09cee26c329a8f5bbdb3a46f7))

## [6.5.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v6.4.0...admin-ui-v6.5.0) (2026-12-22)


### Features

* **product-catalog:** approve governed country-pack manifests behind passport grants ([#18626](https://github.com/JiRaska/open-bank-oss/issues/18626)) ([ce7150b](https://github.com/JiRaska/open-bank-oss/commit/ce7150b514e9f5b5d64625a9d78b838e85712eb5))

## [6.4.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v6.3.9...admin-ui-v6.4.0) (2026-12-22)


### Features

* **infra:** alert on the live edge and bound its WAF ([#20148](https://github.com/JiRaska/open-bank-oss/issues/20148)) ([4ad1033](https://github.com/JiRaska/open-bank-oss/commit/4ad1033c0c30909e71e37d14cc010348c8529369))

## [6.3.9](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v6.3.8...admin-ui-v6.3.9) (2026-12-22)


### Bug Fixes

* **admin-ui:** require positive vulnerability retirement evidence ([#20031](https://github.com/JiRaska/open-bank-oss/issues/20031)) ([1616bfe](https://github.com/JiRaska/open-bank-oss/commit/1616bfe78dd169096e80df4811e5ba59a0deb14a))

## [6.3.8](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v6.3.7...admin-ui-v6.3.8) (2026-12-22)


### Bug Fixes

* **admin-ui:** drop nested parse5 CVE via hast-util-raw 9.2.2 ([#20133](https://github.com/JiRaska/open-bank-oss/issues/20133)) ([9122277](https://github.com/JiRaska/open-bank-oss/commit/9122277611f5cf8229f10f6ab88e260b506e9736))
* **admin-ui:** drop vulnerability findings for workloads with no pod ([#19597](https://github.com/JiRaska/open-bank-oss/issues/19597)) ([72e0762](https://github.com/JiRaska/open-bank-oss/commit/72e0762f5f9b306df1031af03a81f1d2db5c6449))


### Security

* **infra:** pin Argo CD to v3.6.7 ([#19547](https://github.com/JiRaska/open-bank-oss/issues/19547)) ([749daa9](https://github.com/JiRaska/open-bank-oss/commit/749daa9ceb7c5d6d2255d6b4a79e99d7732a112c))

## [6.3.7](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v6.3.6...admin-ui-v6.3.7) (2026-12-21)


### Security

* **admin-ui:** remove unused package managers from runtime ([#20103](https://github.com/JiRaska/open-bank-oss/issues/20103)) ([2ad4389](https://github.com/JiRaska/open-bank-oss/commit/2ad4389cfb5474c60604cb536f6b1fc7683eb54c))
* **infra:** isolate Apicurio registry deployment for protected pin handoff ([#20043](https://github.com/JiRaska/open-bank-oss/issues/20043)) ([c62c652](https://github.com/JiRaska/open-bank-oss/commit/c62c652852275b53c6734c4dcba26d7f0d6f9016))

## [6.3.6](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v6.3.5...admin-ui-v6.3.6) (2026-12-21)


### Bug Fixes

* **admin-ui:** preserve CVE bounds until full runtime scan coverage ([#19746](https://github.com/JiRaska/open-bank-oss/issues/19746)) ([5dcc6df](https://github.com/JiRaska/open-bank-oss/commit/5dcc6df5a050e4533c176dd7c0c6a2bb42043c95))
* **admin-ui:** recognize rebuilt Pyrra runtime images ([#19742](https://github.com/JiRaska/open-bank-oss/issues/19742)) ([a3cc9fa](https://github.com/JiRaska/open-bank-oss/commit/a3cc9fa392e1ac455c9a318d1b372621d924d012))

## [6.3.5](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v6.3.4...admin-ui-v6.3.5) (2026-12-21)


### Bug Fixes

* **admin-ui:** separate full image scan from operator coverage ([#19643](https://github.com/JiRaska/open-bank-oss/issues/19643)) ([b2de476](https://github.com/JiRaska/open-bank-oss/commit/b2de4761e46bc22fa99aa8abf3e051e93a501eea)), closes [#19611](https://github.com/JiRaska/open-bank-oss/issues/19611)

## [6.3.4](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v6.3.3...admin-ui-v6.3.4) (2026-12-21)


### Bug Fixes

* **admin-ui:** show measured vulnerability remediation times ([#19625](https://github.com/JiRaska/open-bank-oss/issues/19625)) ([3826801](https://github.com/JiRaska/open-bank-oss/commit/3826801437d574f1f1dd9dd2073c86620c5a2923))

## [6.3.3](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v6.3.2...admin-ui-v6.3.3) (2026-12-20)


### Bug Fixes

* **admin-ui:** prioritize public vulnerability exposure ([#19612](https://github.com/JiRaska/open-bank-oss/issues/19612)) ([d345743](https://github.com/JiRaska/open-bank-oss/commit/d345743a963aeee41a2d2439151f227b2e857c6d))

## [6.3.2](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v6.3.1...admin-ui-v6.3.2) (2026-12-20)


### Bug Fixes

* **admin-ui:** read rebuilt Apicurio pins and every PostgreSQL version ([#19603](https://github.com/JiRaska/open-bank-oss/issues/19603)) ([f8a03da](https://github.com/JiRaska/open-bank-oss/commit/f8a03da7e0d08f9f9d47a64bfafd8453ac78bd02))

## [6.3.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v6.3.0...admin-ui-v6.3.1) (2026-12-20)


### Bug Fixes

* **gitops:** adopt the remaining nginx edge hosts without moving DNS ([#19461](https://github.com/JiRaska/open-bank-oss/issues/19461)) ([8b56b34](https://github.com/JiRaska/open-bank-oss/commit/8b56b3474074a22eeb42ed7287af38f734ee0330))

## [6.3.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v6.2.0...admin-ui-v6.3.0) (2026-12-19)


### Features

* **admin-ui:** show private sandbox scan reports in the console ([#19381](https://github.com/JiRaska/open-bank-oss/issues/19381)) ([8426078](https://github.com/JiRaska/open-bank-oss/commit/84260789146dc7a57da21de2b7b28e1fba36d8b2))
* **admin-ui:** show vulnerability findings on access-boundary doors ([#19468](https://github.com/JiRaska/open-bank-oss/issues/19468)) ([d30b030](https://github.com/JiRaska/open-bank-oss/commit/d30b030e1a9836d337c7b4f330bc40ba798c0402))
* **interest:** accept the v2 product IR key and refuse unclassified IR keys at boot ([#19441](https://github.com/JiRaska/open-bank-oss/issues/19441)) ([51ceec0](https://github.com/JiRaska/open-bank-oss/commit/51ceec00fd2eb97c268bc2c418c5a986095a9bab))
* **party:** scan uploaded documents for malware ([#19041](https://github.com/JiRaska/open-bank-oss/issues/19041)) ([17cc1b0](https://github.com/JiRaska/open-bank-oss/commit/17cc1b0ff361b2d2f137b03d38d55171f4e124c5))

## [6.2.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v6.1.0...admin-ui-v6.2.0) (2026-12-19)


### Features

* **account:** protected-account status read and front-line client-document hand-over ([#18800](https://github.com/JiRaska/open-bank-oss/issues/18800)) ([2fa8b37](https://github.com/JiRaska/open-bank-oss/commit/2fa8b373b739421edc09d38178ba647f361e7dcf))


### Security

* **infra:** serve OpenBao 8200 over TLS and reload the listener cert ([#19226](https://github.com/JiRaska/open-bank-oss/issues/19226)) ([ace6646](https://github.com/JiRaska/open-bank-oss/commit/ace6646ff6d46de32cf4695a9186edaf7825d3ee))

## [6.1.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v6.0.0...admin-ui-v6.1.0) (2026-12-19)


### Features

* **admin-ui:** add the declined credit review queue ([#19338](https://github.com/JiRaska/open-bank-oss/issues/19338)) ([732ead5](https://github.com/JiRaska/open-bank-oss/commit/732ead5215069488a0e674f9a710bd50fe05baed)), closes [#15751](https://github.com/JiRaska/open-bank-oss/issues/15751)
* **admin-ui:** refresh the vulnerability zone map on a schedule ([#19348](https://github.com/JiRaska/open-bank-oss/issues/19348)) ([4c8ce09](https://github.com/JiRaska/open-bank-oss/commit/4c8ce09b9bc412fbb54346b1b4344f63c937a1ae))
* **admin-ui:** show vulnerabilities by zone and impact, and limit the detail ([#19335](https://github.com/JiRaska/open-bank-oss/issues/19335)) ([f3ebf8c](https://github.com/JiRaska/open-bank-oss/commit/f3ebf8cc0cff93a979f038cb49659d08ec278498))


### Security

* **legal-process:** just-in-time admin elevation into legal roles (ADR-0406) ([#18805](https://github.com/JiRaska/open-bank-oss/issues/18805)) ([49e3185](https://github.com/JiRaska/open-bank-oss/commit/49e31850d195b704b76f5f9b9e1cca19d25238a3))

## [6.0.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v5.0.1...admin-ui-v6.0.0) (2026-12-18)


### ⚠ BREAKING CHANGES

* **regulatory:** POST /api/v1/finrep/submissions/{id}/submit on a PACKAGED return now answers 409 NOT_APPROVED; it must be approved by a different person first. A return packaged before V2 has no frozen content and must be packaged again.

### Features

* **libs,account:** accept the v2 product IR key and enforce its ML-DSA-87 half (ADR-0403 D5) ([#19237](https://github.com/JiRaska/open-bank-oss/issues/19237)) ([161dc9d](https://github.com/JiRaska/open-bank-oss/commit/161dc9df6b3ad1f3d7764350fc5f6c4f115c6b4c))
* **regulatory:** [#19214](https://github.com/JiRaska/open-bank-oss/issues/19214) follow-ups: §38d four-eyes, FINREP VALIDATION_FAILED, report forms ([#19231](https://github.com/JiRaska/open-bank-oss/issues/19231)) ([c28c627](https://github.com/JiRaska/open-bank-oss/commit/c28c627bb0131a96997122df38e54b241b9e5ec1))
* **vuln-intel-watcher:** add the vuln-intel-watcher agent (ADR-0408 S4) ([#19216](https://github.com/JiRaska/open-bank-oss/issues/19216)) ([f664b39](https://github.com/JiRaska/open-bank-oss/commit/f664b399db24605696368386580ffecaf61cc4ea))


### Bug Fixes

* **admin-ui:** show overdue filings and readable values in the submission register ([#19310](https://github.com/JiRaska/open-bank-oss/issues/19310)) ([cd103b5](https://github.com/JiRaska/open-bank-oss/commit/cd103b55187656086ddbfdd64eebd93c5b9f7715))

## [5.0.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v5.0.0...admin-ui-v5.0.1) (2026-12-18)


### Security

* **admin-ui:** update Next.js to 16.5.2 ([#19189](https://github.com/JiRaska/open-bank-oss/issues/19189)) ([8178d78](https://github.com/JiRaska/open-bank-oss/commit/8178d78fd32261838ccf202ba85b046f40e7f892))

## [5.0.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.48.1...admin-ui-v5.0.0) (2026-12-18)


### ⚠ BREAKING CHANGES

* POST /api/v1/finrep/submissions/{id}/submit on a PACKAGED return now answers 409 NOT_APPROVED; it must be approved by a different person first. A return packaged before V2 has no frozen content and must be packaged again.

### Features

* **admin-ui:** live vulnerability posture badge and page (ADR-0408 S2) ([#19208](https://github.com/JiRaska/open-bank-oss/issues/19208)) ([84f381d](https://github.com/JiRaska/open-bank-oss/commit/84f381d828f1430abd608a0b997b952ee0fb9bf7))
* **infra:** run Trivy Operator for live vulnerability posture (ADR-0408 S1) ([#19207](https://github.com/JiRaska/open-bank-oss/issues/19207)) ([949ce4a](https://github.com/JiRaska/open-bank-oss/commit/949ce4a8d20f55ce4264446554c49c14fbb054a3))
* regulatory submission register (statutory history, FINREP four-eyes, admin-ui register) ([#19215](https://github.com/JiRaska/open-bank-oss/issues/19215)) ([fa14ec1](https://github.com/JiRaska/open-bank-oss/commit/fa14ec151d8b1a246ce9cb114a55ef6bbd6e198a))

## [4.48.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.48.0...admin-ui-v4.48.1) (2026-12-18)


### Bug Fixes

* **admin-ui:** seed only applicable Product Studio draft fields ([#19177](https://github.com/JiRaska/open-bank-oss/issues/19177)) ([e770d38](https://github.com/JiRaska/open-bank-oss/commit/e770d387a39e2e2474e78f96098cd6e8c7e879b2))

## [4.48.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.47.2...admin-ui-v4.48.0) (2026-12-17)


### Features

* **observability:** add engineering pulse and evidence views ([#19161](https://github.com/JiRaska/open-bank-oss/issues/19161)) ([4212375](https://github.com/JiRaska/open-bank-oss/commit/4212375149d13c074605251a213fbbc5e0350522))

## [4.47.2](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.47.1...admin-ui-v4.47.2) (2026-12-16)


### Security

* **admin-ui:** update Vite to the patched release ([#19071](https://github.com/JiRaska/open-bank-oss/issues/19071)) ([09f79c3](https://github.com/JiRaska/open-bank-oss/commit/09f79c3c39c9b056df77fd196bf8eae90f99977f))

## [4.47.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.47.0...admin-ui-v4.47.1) (2026-12-16)


### Bug Fixes

* **admin-ui:** preserve Product Studio IR JSON through authoring ([#19027](https://github.com/JiRaska/open-bank-oss/issues/19027)) ([c8de46b](https://github.com/JiRaska/open-bank-oss/commit/c8de46b094ffa9b9ecf74717927321da08d37755))

## [4.47.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.46.4...admin-ui-v4.47.0) (2026-12-16)


### Features

* **account:** let front-line staff file and read protected-account requests ([#18793](https://github.com/JiRaska/open-bank-oss/issues/18793)) ([605785d](https://github.com/JiRaska/open-bank-oss/commit/605785dc92080ad94adc1a1309d30222f955b931))
* **admin-ui:** explain product rules for a replayed account ([#19028](https://github.com/JiRaska/open-bank-oss/issues/19028)) ([ae74f59](https://github.com/JiRaska/open-bank-oss/commit/ae74f59bb39b94a5dfc893ee379f90a3207628de))
* **agent:** add read-only credit officer copilot ([#19020](https://github.com/JiRaska/open-bank-oss/issues/19020)) ([788a16a](https://github.com/JiRaska/open-bank-oss/commit/788a16a3a3225781e50b11a2541886df29e6fb73))


### Bug Fixes

* **admin-ui:** i18n bi()/t() conversion — czech-ui-strings batch 7 (final) ([#19013](https://github.com/JiRaska/open-bank-oss/issues/19013)) ([3c95d3e](https://github.com/JiRaska/open-bank-oss/commit/3c95d3ee11085397fa503d14210141ef6970e64f))
* **admin-ui:** publish signed revisions from Product Studio ([#19029](https://github.com/JiRaska/open-bank-oss/issues/19029)) ([14c541c](https://github.com/JiRaska/open-bank-oss/commit/14c541cc45d0b91fd56a4984106d2f8503cce58b))

## [4.46.4](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.46.3...admin-ui-v4.46.4) (2026-12-16)


### Bug Fixes

* **admin-ui:** i18n bi()/t() conversion — czech-ui-strings batch 6 ([#19010](https://github.com/JiRaska/open-bank-oss/issues/19010)) ([ff8c254](https://github.com/JiRaska/open-bank-oss/commit/ff8c2544ef7cfecaa09289cf47d0e2a4afe0f0bb)), closes [#14276](https://github.com/JiRaska/open-bank-oss/issues/14276)

## [4.46.3](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.46.2...admin-ui-v4.46.3) (2026-12-15)


### Bug Fixes

* **admin-ui:** i18n bi()/t() conversion — czech-ui-strings batch 5 ([#18986](https://github.com/JiRaska/open-bank-oss/issues/18986)) ([1472f84](https://github.com/JiRaska/open-bank-oss/commit/1472f84ce923b019cd8f334e15dcdc7e5c71adb3)), closes [#14276](https://github.com/JiRaska/open-bank-oss/issues/14276)
* **admin-ui:** i18n the five highest-count docs pages ([#18967](https://github.com/JiRaska/open-bank-oss/issues/18967)) ([b01fad5](https://github.com/JiRaska/open-bank-oss/commit/b01fad578a9fd4f8d20569bdaf7fc728f8a2188b))

## [4.46.2](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.46.1...admin-ui-v4.46.2) (2026-12-15)


### Bug Fixes

* **admin-ui:** extract Czech UI strings to i18n bi()/t() — batch 4 ([#18975](https://github.com/JiRaska/open-bank-oss/issues/18975)) ([157d523](https://github.com/JiRaska/open-bank-oss/commit/157d5231897102ef6e11de0a76cb67da013699c0)), closes [#14276](https://github.com/JiRaska/open-bank-oss/issues/14276)


### Performance

* **admin-ui:** instrument cold test-intelligence assemble timing ([#18966](https://github.com/JiRaska/open-bank-oss/issues/18966)) ([c72a7a1](https://github.com/JiRaska/open-bank-oss/commit/c72a7a14413336b878edcf7364c987d325a36ca7))

## [4.46.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.46.0...admin-ui-v4.46.1) (2026-12-15)


### Bug Fixes

* **admin-ui:** extract UiMessageEditor strings to i18n ([#18940](https://github.com/JiRaska/open-bank-oss/issues/18940)) ([9231c17](https://github.com/JiRaska/open-bank-oss/commit/9231c17b91db902605018095014fbe1d843faf39))
* **legal-process:** restore the service and streamline the admin workspace ([#18870](https://github.com/JiRaska/open-bank-oss/issues/18870)) ([ac84e31](https://github.com/JiRaska/open-bank-oss/commit/ac84e314fb4dfa42501cdce9f1f85b51770f8444))

## [4.46.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.45.1...admin-ui-v4.46.0) (2026-12-14)


### Features

* **product-catalog:** protected account as a pack-bound catalog product (ADR-0405 slice 1) ([#18792](https://github.com/JiRaska/open-bank-oss/issues/18792)) ([4056ca9](https://github.com/JiRaska/open-bank-oss/commit/4056ca9c12b8770eec6af69a7e9ce73161a7fe15))

## [4.45.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.45.0...admin-ui-v4.45.1) (2026-12-14)


### Bug Fixes

* **admin-ui:** align Playwright 1.66 with the visual test image ([#18864](https://github.com/JiRaska/open-bank-oss/issues/18864)) ([e3c4481](https://github.com/JiRaska/open-bank-oss/commit/e3c448170f5aaa9db012b5c4b3230389a02f0625))

## [4.45.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.44.0...admin-ui-v4.45.0) (2026-12-13)


### Features

* **legal-process:** emit case restrictions to ledger and snapshots ([#18776](https://github.com/JiRaska/open-bank-oss/issues/18776)) ([c0ca410](https://github.com/JiRaska/open-bank-oss/commit/c0ca410868fe3b2121c700f13b789cb783f02b2d))

## [4.44.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.43.0...admin-ui-v4.44.0) (2026-12-13)


### Features

* **legal-process:** send §304c(1) court notifications for protected accounts ([#18741](https://github.com/JiRaska/open-bank-oss/issues/18741)) ([822cace](https://github.com/JiRaska/open-bank-oss/commit/822cace69a49d9e21e07e9f85e6cbf5eed616f9e))


### Bug Fixes

* **infra:** keep argocd repo-server and redis caches off spot nodes ([#18756](https://github.com/JiRaska/open-bank-oss/issues/18756)) ([0778704](https://github.com/JiRaska/open-bank-oss/commit/07787041878d4da0723945d23780d193958d5690))


### Security

* **infra:** move every in-cluster OpenBao client onto the TLS listener ([#18717](https://github.com/JiRaska/open-bank-oss/issues/18717)) ([b444a70](https://github.com/JiRaska/open-bank-oss/commit/b444a70509c5b5130a99d084ab1595014c0d1488))

## [4.43.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.42.0...admin-ui-v4.43.0) (2026-12-13)


### Features

* **admin-ui:** add behavioural diff / backtest panel to Product Studio ([#18770](https://github.com/JiRaska/open-bank-oss/issues/18770)) ([4db6149](https://github.com/JiRaska/open-bank-oss/commit/4db614921ddd3636dc3c091e03c7c7a951e3f02b))
* **admin-ui:** add legal panel to Customer 360 ([#18769](https://github.com/JiRaska/open-bank-oss/issues/18769)) ([b9844c5](https://github.com/JiRaska/open-bank-oss/commit/b9844c56f747de00e4c6f491db7ed53e792b0a6a))
* **admin-ui:** CNSA 2.0 crypto inventory for TLS key exchange and data at rest ([#18711](https://github.com/JiRaska/open-bank-oss/issues/18711)) ([e868654](https://github.com/JiRaska/open-bank-oss/commit/e868654458174dd8b07538e6d62471b7fc379428))
* **admin-ui:** legal cases, replies, protected accounts and funds release screens ([#18732](https://github.com/JiRaska/open-bank-oss/issues/18732)) ([a27c0b0](https://github.com/JiRaska/open-bank-oss/commit/a27c0b0cedabc849e407728d0b1d4162d4884f5c)), closes [#16324](https://github.com/JiRaska/open-bank-oss/issues/16324)
* **delegation:** sign approval receipts as v2 ES256 + ML-DSA-87 behind a format switch ([#18614](https://github.com/JiRaska/open-bank-oss/issues/18614)) ([c8f071f](https://github.com/JiRaska/open-bank-oss/commit/c8f071f57fc855b82dfba0f38efd99a42d5be073))


### Bug Fixes

* **admin-ui:** put agent profiles first and split IAOps workflows ([#18727](https://github.com/JiRaska/open-bank-oss/issues/18727)) ([f6f0ebb](https://github.com/JiRaska/open-bank-oss/commit/f6f0ebb859fd21fcd3dcbbc053ad8318aff45f6a))

## [4.42.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.41.0...admin-ui-v4.42.0) (2026-12-12)


### Features

* **agent:** add product_diff MCP tool over the canonical behavioural diff ([#18635](https://github.com/JiRaska/open-bank-oss/issues/18635)) ([643140e](https://github.com/JiRaska/open-bank-oss/commit/643140e76fc6292be3b437fa8df49ee7f0cb36c0))
* **product-catalog:** ML-DSA-87 half for product IR revision signatures (ADR-0403 D5) ([#18645](https://github.com/JiRaska/open-bank-oss/issues/18645)) ([b998680](https://github.com/JiRaska/open-bank-oss/commit/b99868071a8af69f3e4bc7ad21099b8251a574a7))

## [4.41.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.40.0...admin-ui-v4.41.0) (2026-12-12)


### Features

* **audit:** dual-sign audit chain anchors with ML-DSA-87 (ADR-0403 D5) ([#18634](https://github.com/JiRaska/open-bank-oss/issues/18634)) ([1a0f31f](https://github.com/JiRaska/open-bank-oss/commit/1a0f31fead18b0111a8254ff1ac72551bf13459b))

## [4.40.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.39.1...admin-ui-v4.40.0) (2026-12-12)


### Features

* **delegation:** approval receipt v2 dual ES256 + ML-DSA-87 verification (ADR-0403 D3 step 1) ([#18551](https://github.com/JiRaska/open-bank-oss/issues/18551)) ([f41ec98](https://github.com/JiRaska/open-bank-oss/commit/f41ec98898b47ced53159c19b93769cd10e836ef))
* **libs:** enforce governed-artifact version overlap and payload-only references ([#18602](https://github.com/JiRaska/open-bank-oss/issues/18602)) ([237317d](https://github.com/JiRaska/open-bank-oss/commit/237317db3e3ad076702670145b41ba20572c5a9f))


### Bug Fixes

* **balance:** call ledger restriction permits as a dedicated machine identity ([#18598](https://github.com/JiRaska/open-bank-oss/issues/18598)) ([800169d](https://github.com/JiRaska/open-bank-oss/commit/800169d7416a48b1c7bfe0a7a947c6c1f6b74673))

## [4.39.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.39.0...admin-ui-v4.39.1) (2026-12-11)


### Bug Fixes

* **admin-ui:** passport grant review follow-ups ([#18586](https://github.com/JiRaska/open-bank-oss/issues/18586)) ([d0e1f24](https://github.com/JiRaska/open-bank-oss/commit/d0e1f24af6743b90287e0e685af1fd5d401356c7)), closes [#18116](https://github.com/JiRaska/open-bank-oss/issues/18116)

## [4.39.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.38.0...admin-ui-v4.39.0) (2026-12-11)


### Features

* **aml,fraud:** verify optional ML-DSA-87 half of the shadow epoch signature ([#18560](https://github.com/JiRaska/open-bank-oss/issues/18560)) ([383ea2f](https://github.com/JiRaska/open-bank-oss/commit/383ea2f95c94fd7293049a0e4a16ee36095fffd8))

## [4.38.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.37.1...admin-ui-v4.38.0) (2026-12-10)


### Features

* **admin-ui:** post-quantum status on every signing-inventory row (ADR-0403 D6/D7) ([#18546](https://github.com/JiRaska/open-bank-oss/issues/18546)) ([c5a01fb](https://github.com/JiRaska/open-bank-oss/commit/c5a01fbb41d0fac3f2400d584c2261a5df4794e6))

## [4.37.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.37.0...admin-ui-v4.37.1) (2026-12-10)


### Bug Fixes

* **account:** revalidate protected-account court evidence ([#18440](https://github.com/JiRaska/open-bank-oss/issues/18440)) ([9cb57f5](https://github.com/JiRaska/open-bank-oss/commit/9cb57f5eb2ae954785791aec36f88b55428d0338))

## [4.37.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.36.0...admin-ui-v4.37.0) (2026-12-10)


### Features

* **analytics-sink:** consume customer MCP warehouse history ([#18438](https://github.com/JiRaska/open-bank-oss/issues/18438)) ([e04451d](https://github.com/JiRaska/open-bank-oss/commit/e04451dad67918afa29da0885d38d89667ccaf91))

## [4.36.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.35.1...admin-ui-v4.36.0) (2026-12-09)


### Features

* **regulatory-watcher:** enable regulatory-obligations-watcher via the fetch broker (ADR-0387 S4) ([#16829](https://github.com/JiRaska/open-bank-oss/issues/16829)) ([cf830c4](https://github.com/JiRaska/open-bank-oss/commit/cf830c4cef1d83de524ce0c20567a276ca5fcfc2))

## [4.35.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.35.0...admin-ui-v4.35.1) (2026-12-09)


### Bug Fixes

* **keycloak:** wire MCP family subject key ([#18430](https://github.com/JiRaska/open-bank-oss/issues/18430)) ([d16fdb4](https://github.com/JiRaska/open-bank-oss/commit/d16fdb4fe9dbdd77a69e9488656fcdb2a660d9ff))


### Security

* **kyc:** authenticate sanctions and party calls as kyc-service's own client ([#18404](https://github.com/JiRaska/open-bank-oss/issues/18404)) ([9eb5538](https://github.com/JiRaska/open-bank-oss/commit/9eb5538f7b1a7f6945145a343b4e80d5b57a99af))

## [4.35.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.34.0...admin-ui-v4.35.0) (2026-12-08)


### Features

* **delegation:** customer MCP operator controls and connection lifecycle events ([#17995](https://github.com/JiRaska/open-bank-oss/issues/17995)) ([dd3d372](https://github.com/JiRaska/open-bank-oss/commit/dd3d372534a7c65e8b29091ba2f2cc08f0297c47))

## [4.34.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.33.0...admin-ui-v4.34.0) (2026-12-05)


### Features

* **admin-ui:** signing algorithms & crypto agility on /security/keys ([#17922](https://github.com/JiRaska/open-bank-oss/issues/17922)) ([6da6407](https://github.com/JiRaska/open-bank-oss/commit/6da6407a11f80fab4d4632c57c927a3c51818a0a))

## [4.33.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.32.1...admin-ui-v4.33.0) (2026-12-05)


### Features

* **admin-ui:** legal cases area with legal roles and work-queue primitives ([#17945](https://github.com/JiRaska/open-bank-oss/issues/17945)) ([4dc2b44](https://github.com/JiRaska/open-bank-oss/commit/4dc2b442d95ec30f477f2cc6730bf5532a79d596))

## [4.32.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.32.0...admin-ui-v4.32.1) (2026-12-04)


### Bug Fixes

* **admin-ui:** read SLO and alert inputs from Micrometer HTTP metrics, not span-metrics ([#17936](https://github.com/JiRaska/open-bank-oss/issues/17936)) ([9260488](https://github.com/JiRaska/open-bank-oss/commit/9260488988c69485c88fe1c979420b21e23482e7)), closes [#17923](https://github.com/JiRaska/open-bank-oss/issues/17923)
* **admin-ui:** reject backslash return URLs and constrain prompt reason codes ([#18121](https://github.com/JiRaska/open-bank-oss/issues/18121)) ([9e2ccf1](https://github.com/JiRaska/open-bank-oss/commit/9e2ccf18cf934dcf7917f2a14c9bf1183f760602)), closes [#17999](https://github.com/JiRaska/open-bank-oss/issues/17999) [#18044](https://github.com/JiRaska/open-bank-oss/issues/18044)

## [4.32.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.31.0...admin-ui-v4.32.0) (2026-12-03)


### Features

* **admin-ui:** add grounded "Ask the guide" to the markets guide ([#17967](https://github.com/JiRaska/open-bank-oss/issues/17967)) ([e4c30a2](https://github.com/JiRaska/open-bank-oss/commit/e4c30a21d02a1a0d8b88da6632b36fc35ceb39ac))
* **admin-ui:** add Markets and distribution guide derived from the passport contract ([#17947](https://github.com/JiRaska/open-bank-oss/issues/17947)) ([5fede18](https://github.com/JiRaska/open-bank-oss/commit/5fede18c5679ca01cbde2cefc49923ccf1f07889))
* **admin-ui:** customer MCP channel operator console ([#17996](https://github.com/JiRaska/open-bank-oss/issues/17996)) ([2241136](https://github.com/JiRaska/open-bank-oss/commit/2241136d866bb85daa2bf96efb4f8f2f500023ae))
* **admin-ui:** explain passport admission simulation results in plain language ([#18044](https://github.com/JiRaska/open-bank-oss/issues/18044)) ([986991b](https://github.com/JiRaska/open-bank-oss/commit/986991b2fe6d1cb6f6619948a934aa1fe9c49148))


### Security

* **admin-ui:** passkey step-up re-authentication for step_up_required (ADR-0399 D3) ([#17999](https://github.com/JiRaska/open-bank-oss/issues/17999)) ([1fd95c8](https://github.com/JiRaska/open-bank-oss/commit/1fd95c82e92cb7a6bec343ddadde71259c7f70f6)), closes [#16327](https://github.com/JiRaska/open-bank-oss/issues/16327)

## [4.31.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.30.0...admin-ui-v4.31.0) (2026-12-02)


### Features

* **admin-ui:** chart payment drafts and customer decisions separately from execution ([#17718](https://github.com/JiRaska/open-bank-oss/issues/17718)) ([a2f26ad](https://github.com/JiRaska/open-bank-oss/commit/a2f26ad9d0d4ad1584d7360dde0744464f36c584))

## [4.30.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.29.0...admin-ui-v4.30.0) (2026-12-01)


### Features

* **admin-ui:** show customer MCP delivery evidence across channel decisions ([#17685](https://github.com/JiRaska/open-bank-oss/issues/17685)) ([6169de1](https://github.com/JiRaska/open-bank-oss/commit/6169de1260bb08ceede2301010780461f87ab09f))
* **admin-ui:** show the last scheduled customer MCP verification ([#17699](https://github.com/JiRaska/open-bank-oss/issues/17699)) ([0470581](https://github.com/JiRaska/open-bank-oss/commit/047058180bf7bd56e98db582ed04bc3f347b73f2))


### Bug Fixes

* **delegation-service,admin-ui:** identify assistant grants in customer lookup ([#17707](https://github.com/JiRaska/open-bank-oss/issues/17707)) ([6cecf9a](https://github.com/JiRaska/open-bank-oss/commit/6cecf9a45819647ba877d4621fb71e7a1d2b591f))

## [4.29.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.28.4...admin-ui-v4.29.0) (2026-12-01)


### Features

* **admin-ui:** show live customer MCP traffic by source ([#17696](https://github.com/JiRaska/open-bank-oss/issues/17696)) ([7252d81](https://github.com/JiRaska/open-bank-oss/commit/7252d817ff76f8c34bcff5118610b8a696e6f9b4))
* **delegation-service,admin-ui:** report active customer MCP grants and clients ([#17690](https://github.com/JiRaska/open-bank-oss/issues/17690)) ([9353bdc](https://github.com/JiRaska/open-bank-oss/commit/9353bdc46151d2a0eed89f0eb98c2eefd3771743))

## [4.28.4](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.28.3...admin-ui-v4.28.4) (2026-11-30)


### Bug Fixes

* **admin-ui:** clarify customer MCP operations and measurements ([#17646](https://github.com/JiRaska/open-bank-oss/issues/17646)) ([5d6872f](https://github.com/JiRaska/open-bank-oss/commit/5d6872fe85552cf055d0b6ef48637627c1700207))

## [4.28.3](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.28.2...admin-ui-v4.28.3) (2026-11-29)


### Bug Fixes

* **flaky-test-hunter:** retire qualification write target ([#17581](https://github.com/JiRaska/open-bank-oss/issues/17581)) ([ea77bc4](https://github.com/JiRaska/open-bank-oss/commit/ea77bc4e875a2d4bb333eb990ae01919dd535249))


### Performance

* **admin-ui:** parallelize test evidence runtime reads ([#17578](https://github.com/JiRaska/open-bank-oss/issues/17578)) ([d6042a3](https://github.com/JiRaska/open-bank-oss/commit/d6042a322133c2dea3e200039316b33df49ece4f))

## [4.28.2](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.28.1...admin-ui-v4.28.2) (2026-11-29)


### Bug Fixes

* **flaky-test-hunter:** persist AI audit through outbox ([#17509](https://github.com/JiRaska/open-bank-oss/issues/17509)) ([07edc1c](https://github.com/JiRaska/open-bank-oss/commit/07edc1c552d49b4e13b26b991728ee20be1be8a2))

## [4.28.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.28.0...admin-ui-v4.28.1) (2026-11-27)


### Bug Fixes

* **admin-ui:** link the MCP explainer to channel observability ([#17318](https://github.com/JiRaska/open-bank-oss/issues/17318)) ([45d31db](https://github.com/JiRaska/open-bank-oss/commit/45d31db573e7f344489537a8364f1b128a0e1b47)), closes [#16606](https://github.com/JiRaska/open-bank-oss/issues/16606)

## [4.28.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.27.0...admin-ui-v4.28.0) (2026-11-27)


### Features

* **mcp:** configure the shared sandbox passkey age ([#17407](https://github.com/JiRaska/open-bank-oss/issues/17407)) ([647fa7e](https://github.com/JiRaska/open-bank-oss/commit/647fa7ea3ead2bca6752474c5b4376c73d670084))

## [4.27.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.26.5...admin-ui-v4.27.0) (2026-11-27)


### Features

* **mcp:** manage sandbox passkey age in Admin UI ([#17396](https://github.com/JiRaska/open-bank-oss/issues/17396)) ([9e9f101](https://github.com/JiRaska/open-bank-oss/commit/9e9f101371d086dda011ed3040418a8ac6af22f5))

## [4.26.5](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.26.4...admin-ui-v4.26.5) (2026-11-25)


### Bug Fixes

* **infra:** trust the MCP client CA in Keycloak OAuth ([#17309](https://github.com/JiRaska/open-bank-oss/issues/17309)) ([0a8fbfd](https://github.com/JiRaska/open-bank-oss/commit/0a8fbfd883ae4661376161cdf7e68c5f2dd1801a))

## [4.26.4](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.26.3...admin-ui-v4.26.4) (2026-11-25)


### Bug Fixes

* **infra:** connect the shared MCP issuer to Delegation TLS ([#17300](https://github.com/JiRaska/open-bank-oss/issues/17300)) ([beeba0d](https://github.com/JiRaska/open-bank-oss/commit/beeba0d05544445ef810cc8695af90ea27132e73))
* **infra:** wire shared MCP balance TLS material ([#17302](https://github.com/JiRaska/open-bank-oss/issues/17302)) ([6e2edd8](https://github.com/JiRaska/open-bank-oss/commit/6e2edd8bf142f394b8e9ed1eac1caefaca58d95e))

## [4.26.3](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.26.2...admin-ui-v4.26.3) (2026-11-25)


### Bug Fixes

* **infra:** wire private MCP authorization transport in Delegation ([#17297](https://github.com/JiRaska/open-bank-oss/issues/17297)) ([b2934f3](https://github.com/JiRaska/open-bank-oss/commit/b2934f3dabd0399f83aad8a21d4ba1e92ad8b571))

## [4.26.2](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.26.1...admin-ui-v4.26.2) (2026-11-25)


### Bug Fixes

* **infra:** stage shared MCP issuer mTLS listener ([#17288](https://github.com/JiRaska/open-bank-oss/issues/17288)) ([fa4c587](https://github.com/JiRaska/open-bank-oss/commit/fa4c5874b9891e05a131ec029a2e766677173b18))

## [4.26.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.26.0...admin-ui-v4.26.1) (2026-11-25)


### Bug Fixes

* **infra:** wire shared sandbox MCP customer dependencies ([#17271](https://github.com/JiRaska/open-bank-oss/issues/17271)) ([9fdee4e](https://github.com/JiRaska/open-bank-oss/commit/9fdee4ea0b0f96e55cd519e77e8abc2fa9494e56))

## [4.26.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.25.0...admin-ui-v4.26.0) (2026-11-25)


### Features

* **infra:** compose isolated MCP sandbox Keycloak runtime ([#17262](https://github.com/JiRaska/open-bank-oss/issues/17262)) ([1e7a246](https://github.com/JiRaska/open-bank-oss/commit/1e7a2463d1e90e46bdfec83ce706d2d07c87d192))

## [4.25.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.24.0...admin-ui-v4.25.0) (2026-11-24)


### Features

* **infra:** stage synthetic MCP sandbox workloads ([#17251](https://github.com/JiRaska/open-bank-oss/issues/17251)) ([1253c2e](https://github.com/JiRaska/open-bank-oss/commit/1253c2ea151d44c6c171ad6794e3d8270c9cf3ab))


### Bug Fixes

* **admin-ui:** describe hosted MCP approval and balance flow ([#17256](https://github.com/JiRaska/open-bank-oss/issues/17256)) ([95759c6](https://github.com/JiRaska/open-bank-oss/commit/95759c6ce05070e780c3f8485b83f7bfb2bf7f17))

## [4.24.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.23.2...admin-ui-v4.24.0) (2026-11-24)


### Features

* **admin-ui:** spec conformance as a Test Intelligence dimension ([#16857](https://github.com/JiRaska/open-bank-oss/issues/16857)) ([1d1b2d8](https://github.com/JiRaska/open-bank-oss/commit/1d1b2d8ace146d82d29ff37353ffdece11b04108))


### Security

* **infra:** harden redis_exporter: least-privilege ACL user, no multi-target scrape, Prometheus-only ingress ([#16916](https://github.com/JiRaska/open-bank-oss/issues/16916)) ([849913a](https://github.com/JiRaska/open-bank-oss/commit/849913a117e4a87ac54c759f65a57b6d49f550c2))

## [4.23.2](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.23.1...admin-ui-v4.23.2) (2026-11-23)


### Security

* **sca:** Keycloak MCP extension - withheld code, 72 h passkey floor, no token exchange (ADR-0385 C, [#16667](https://github.com/JiRaska/open-bank-oss/issues/16667)) ([#16672](https://github.com/JiRaska/open-bank-oss/issues/16672)) ([699eaf9](https://github.com/JiRaska/open-bank-oss/commit/699eaf9e7e0b3d2b0604d964d35497ab774367aa))

## [4.23.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.23.0...admin-ui-v4.23.1) (2026-11-23)


### Security

* **mcp-service:** caller-scoped opaque accountRef for MCP tool chaining ([#16863](https://github.com/JiRaska/open-bank-oss/issues/16863)) ([cdd8413](https://github.com/JiRaska/open-bank-oss/commit/cdd8413840c923f2d5f56a80f5c9615b55a94ab9))

## [4.23.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.22.1...admin-ui-v4.23.0) (2026-11-22)


### Features

* **fetch-broker:** gitops, egress policy and OPA host check (ADR-0387 S3) ([#16794](https://github.com/JiRaska/open-bank-oss/issues/16794)) ([69de3a7](https://github.com/JiRaska/open-bank-oss/commit/69de3a76661109ca7a70a22acba251cb79a1da96))


### Security

* **mcp-service:** shared fail-closed Valkey DPoP replay store and budgets ([#16791](https://github.com/JiRaska/open-bank-oss/issues/16791)) ([49b0b6c](https://github.com/JiRaska/open-bank-oss/commit/49b0b6cb70d888ef9cd468d203fb309f676b8789))

## [4.22.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.22.0...admin-ui-v4.22.1) (2026-11-22)


### Bug Fixes

* **admin-ui:** read merge-train knob defaults from repo-variable expressions ([#17047](https://github.com/JiRaska/open-bank-oss/issues/17047)) ([4cc61c7](https://github.com/JiRaska/open-bank-oss/commit/4cc61c799be149a5da040471b18a88d52f0b62a9)), closes [#17009](https://github.com/JiRaska/open-bank-oss/issues/17009)

## [4.22.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.21.1...admin-ui-v4.22.0) (2026-11-21)


### Features

* **mcp-service:** ADR-0384 slice 1 — customer MCP channel metrics, alerts and admin view ([#16779](https://github.com/JiRaska/open-bank-oss/issues/16779)) ([c421931](https://github.com/JiRaska/open-bank-oss/commit/c4219319f7fa372e8899c4a775ce3fa99c626299))

## [4.21.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.21.0...admin-ui-v4.21.1) (2026-11-18)


### Bug Fixes

* **admin-ui:** restore security excellence evidence ([#16493](https://github.com/JiRaska/open-bank-oss/issues/16493)) ([19698b6](https://github.com/JiRaska/open-bank-oss/commit/19698b6dd1984e30799d59afd17418b699e744ca))

## [4.21.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.20.0...admin-ui-v4.21.0) (2026-11-17)


### Features

* **admin-ui:** explain the customer MCP channel with repo-derived control status ([#16610](https://github.com/JiRaska/open-bank-oss/issues/16610)) ([88a1002](https://github.com/JiRaska/open-bank-oss/commit/88a10024593737e759ab70e8b95407657b8a1351))

## [4.20.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.19.1...admin-ui-v4.20.0) (2026-11-17)


### Features

* **infra:** produce the standing-critical digest in-cluster behind a GET-only Alertmanager relay ([#16557](https://github.com/JiRaska/open-bank-oss/issues/16557)) ([a1c1b84](https://github.com/JiRaska/open-bank-oss/commit/a1c1b8423cc79e5331d8f4302e60ee10114b5518))


### Security

* **sanctions:** agent as four-eyes maker on behalf of a person, human checker ([#16455](https://github.com/JiRaska/open-bank-oss/issues/16455)) ([5748892](https://github.com/JiRaska/open-bank-oss/commit/57488924909878bba2957fdf4a787e8dfaedde2b))

## [4.19.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.19.0...admin-ui-v4.19.1) (2026-11-16)


### Bug Fixes

* **admin-ui:** screen against sanctions v3 so CZ_TERRORISTS works ([#16383](https://github.com/JiRaska/open-bank-oss/issues/16383)) ([73e4470](https://github.com/JiRaska/open-bank-oss/commit/73e4470aae106e699736242e85145bf309044f68))

## [4.19.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.18.1...admin-ui-v4.19.0) (2026-11-16)


### Features

* **risk-engine:** expose snapshot-only liquidity runoff ([#16407](https://github.com/JiRaska/open-bank-oss/issues/16407)) ([69dc401](https://github.com/JiRaska/open-bank-oss/commit/69dc401972dbfda994d5f1e9c53723c7fa869b88))

## [4.18.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.18.0...admin-ui-v4.18.1) (2026-11-16)


### Bug Fixes

* **admin-ui:** attribute six live simulation scenarios in Test Intelligence ([#16409](https://github.com/JiRaska/open-bank-oss/issues/16409)) ([6b177b6](https://github.com/JiRaska/open-bank-oss/commit/6b177b624d7bb2d89632b5ae130a14e9ff54ea92)), closes [#14366](https://github.com/JiRaska/open-bank-oss/issues/14366)

## [4.18.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.17.1...admin-ui-v4.18.0) (2026-11-15)


### Features

* **admin-ui:** derive /docs/compliance from the obligation-control-evidence trace ([#16164](https://github.com/JiRaska/open-bank-oss/issues/16164)) ([d582cd8](https://github.com/JiRaska/open-bank-oss/commit/d582cd8cc81560f8d3d2441d45733f46cab0fe3d))

## [4.17.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.17.0...admin-ui-v4.17.1) (2026-11-15)


### Bug Fixes

* **admin-ui:** filter regulatory obligations and preserve filing entities ([#16362](https://github.com/JiRaska/open-bank-oss/issues/16362)) ([cf461e6](https://github.com/JiRaska/open-bank-oss/commit/cf461e6a42e0e0864e7748b07d4a95029873441e))

## [4.17.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.16.0...admin-ui-v4.17.0) (2026-11-15)


### Features

* **admin-ui:** Keys & Certificates section with a tool-free AI custodian ([#16312](https://github.com/JiRaska/open-bank-oss/issues/16312)) ([b246048](https://github.com/JiRaska/open-bank-oss/commit/b2460489f552e123739d7a5b4f3e45e63144f807))


### Bug Fixes

* **admin-ui:** show statutory returns (GSFT, CEU) in navigation and the regulatory catalogue ([#16259](https://github.com/JiRaska/open-bank-oss/issues/16259)) ([aa277de](https://github.com/JiRaska/open-bank-oss/commit/aa277de8cb6b41e64fb7b045d20378e1ae74052b))
* **simulation:** project fx/card/pension scenarios in Test Intelligence; drop duplicate dependency ([#16314](https://github.com/JiRaska/open-bank-oss/issues/16314)) ([b777e9d](https://github.com/JiRaska/open-bank-oss/commit/b777e9d9d639800aa26f4b391d68c34ac5e90392)), closes [#14366](https://github.com/JiRaska/open-bank-oss/issues/14366)

## [4.16.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.15.0...admin-ui-v4.16.0) (2026-11-15)


### Features

* **admin-ui:** explain the mobile app and admin portal test stacks under Test Intelligence ([#16189](https://github.com/JiRaska/open-bank-oss/issues/16189)) ([b29b058](https://github.com/JiRaska/open-bank-oss/commit/b29b058d43bd2d2144ee8ace89a30220efa0343f))


### Bug Fixes

* **admin-ui:** read the AML case movement owner as movementService ([#16188](https://github.com/JiRaska/open-bank-oss/issues/16188)) ([43eab06](https://github.com/JiRaska/open-bank-oss/commit/43eab06fb7188deac71b367151eef56fd87dee55)), closes [#15939](https://github.com/JiRaska/open-bank-oss/issues/15939)

## [4.15.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.14.1...admin-ui-v4.15.0) (2026-11-14)


### Features

* **admin-ui:** show statutory-return catalogues and operate their lifecycle ([#16154](https://github.com/JiRaska/open-bank-oss/issues/16154)) ([90412dc](https://github.com/JiRaska/open-bank-oss/commit/90412dc9f6b5b80268ba5feaa71a7a13b0b858c4))
* **flaky-test-hunter:** target a seeded qualification branch for the phase-3 write proof ([#16131](https://github.com/JiRaska/open-bank-oss/issues/16131)) ([819a4a9](https://github.com/JiRaska/open-bank-oss/commit/819a4a91439a570435b52c47dbd28ed26d7174f5))
* **kyb:** publish verified statutory representation rules ([#15662](https://github.com/JiRaska/open-bank-oss/issues/15662)) ([3e1956f](https://github.com/JiRaska/open-bank-oss/commit/3e1956fab5bc3cc9c83adffcc5351ddf1172289e))


### Bug Fixes

* **admin-ui:** what the AML screens got wrong with live data ([#16167](https://github.com/JiRaska/open-bank-oss/issues/16167)) ([e8816d3](https://github.com/JiRaska/open-bank-oss/commit/e8816d3d6753e7d97084856af8fdadd58edd084a))

## [4.14.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.14.0...admin-ui-v4.14.1) (2026-11-14)


### Bug Fixes

* **admin-ui:** override vulnerable nested qs and minimatch ([#16100](https://github.com/JiRaska/open-bank-oss/issues/16100)) ([765cd4c](https://github.com/JiRaska/open-bank-oss/commit/765cd4c20ea08f83831e5107a38a23aebf33b3ac))

## [4.14.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.13.0...admin-ui-v4.14.0) (2026-11-14)


### Features

* **admin-ui:** show HELD domestic payments and their reject reason ([#16040](https://github.com/JiRaska/open-bank-oss/issues/16040)) ([f418453](https://github.com/JiRaska/open-bank-oss/commit/f4184537133c18d309b9e1fa11bf016c9b207e19))

## [4.13.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.12.2...admin-ui-v4.13.0) (2026-11-13)


### Features

* **admin-ui:** AML case detail, four-eyes dispositions and FAU report for officers ([#15940](https://github.com/JiRaska/open-bank-oss/issues/15940)) ([d540b8d](https://github.com/JiRaska/open-bank-oss/commit/d540b8d18e963221222d0a0558ca024c11c1ee8a))


### Bug Fixes

* **admin-ui:** admit ROLE_COMPLIANCE to the party detail permission ([#15991](https://github.com/JiRaska/open-bank-oss/issues/15991)) ([e67a677](https://github.com/JiRaska/open-bank-oss/commit/e67a677cef2de241ef4ff20240189448c474715d)), closes [#15939](https://github.com/JiRaska/open-bank-oss/issues/15939)

## [4.12.2](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.12.1...admin-ui-v4.12.2) (2026-11-13)


### Bug Fixes

* **agent:** classify a missing OPA result as a PDP error, fail closed on unknown enforcement mode, correct stale fail-open text ([#15813](https://github.com/JiRaska/open-bank-oss/issues/15813)) ([bc62fba](https://github.com/JiRaska/open-bank-oss/commit/bc62fba7201951923ff5c790898a54d57b352118)), closes [#15758](https://github.com/JiRaska/open-bank-oss/issues/15758)

## [4.12.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.12.0...admin-ui-v4.12.1) (2026-11-12)


### Bug Fixes

* **infra:** move Kubernetes label/annotation keys to the open-bank.tech domain ([#15706](https://github.com/JiRaska/open-bank-oss/issues/15706)) ([fa0151e](https://github.com/JiRaska/open-bank-oss/commit/fa0151eb6c26db8ccb9ea9bdb737c9adb7533a7f))

## [4.12.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.11.0...admin-ui-v4.12.0) (2026-11-12)


### Features

* **card-issuance,card-processing:** scope issuer operations to named callers ([#15626](https://github.com/JiRaska/open-bank-oss/issues/15626)) ([ecdbbd0](https://github.com/JiRaska/open-bank-oss/commit/ecdbbd0cd4eb6a486cff3effbb4d08b59dde8890))

## [4.11.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.10.2...admin-ui-v4.11.0) (2026-11-12)


### Features

* **admin-ui:** read-only CEU daily overview on the statutory returns page ([#15307](https://github.com/JiRaska/open-bank-oss/issues/15307)) ([29b3709](https://github.com/JiRaska/open-bank-oss/commit/29b3709d60fa89ba52c3df5bfebc058b10e7acc8)), closes [#15292](https://github.com/JiRaska/open-bank-oss/issues/15292)
* **infra:** authenticated OTLP ingest for CI quality metrics ([#15676](https://github.com/JiRaska/open-bank-oss/issues/15676)) ([320fe24](https://github.com/JiRaska/open-bank-oss/commit/320fe24af4e6bc304e5e676b0564c4bf3f8aac28))
* **party,admin-ui,audit:** mask backoffice profiles and audit full access ([#15617](https://github.com/JiRaska/open-bank-oss/issues/15617)) ([548fa68](https://github.com/JiRaska/open-bank-oss/commit/548fa683b80260e3a82e57053c4600732faa00d7))

## [4.10.2](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.10.1...admin-ui-v4.10.2) (2026-11-10)


### Bug Fixes

* **ai-platform:** unblock the Langfuse → Prometheus bridge for FinOps AI costs ([#15506](https://github.com/JiRaska/open-bank-oss/issues/15506)) ([1a77eaa](https://github.com/JiRaska/open-bank-oss/commit/1a77eaa86a8f0f4f6d1b4dec10fb5f7974f56769))

## [4.10.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.10.0...admin-ui-v4.10.1) (2026-11-10)


### Bug Fixes

* **admin-ui:** address sanctions-service by its in-cluster Service name ([#15509](https://github.com/JiRaska/open-bank-oss/issues/15509)) ([5755a73](https://github.com/JiRaska/open-bank-oss/commit/5755a736035191bb17aaa7b9db1da0d81fe95e4e))

## [4.10.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.9.1...admin-ui-v4.10.0) (2026-11-10)


### Features

* **admin-ui:** regulatory obligations register sourced from law, with docs page and gate ([#15358](https://github.com/JiRaska/open-bank-oss/issues/15358)) ([f5ea955](https://github.com/JiRaska/open-bank-oss/commit/f5ea9552d1ab3bc1578f14fcfa114e96222b7917))


### Bug Fixes

* **admin-ui:** integrate train controls into a compact station ([#15451](https://github.com/JiRaska/open-bank-oss/issues/15451)) ([eb2b0ec](https://github.com/JiRaska/open-bank-oss/commit/eb2b0ecec104cdf18a1c2abca97ae5bc41d3729b))

## [4.9.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.9.0...admin-ui-v4.9.1) (2026-11-09)


### Bug Fixes

* **admin-ui:** show concurrent CI tracks in a realistic station ([#15409](https://github.com/JiRaska/open-bank-oss/issues/15409)) ([a4847e8](https://github.com/JiRaska/open-bank-oss/commit/a4847e8eba6175e6b11a04404e649b607c2bc2bf))

## [4.9.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.8.0...admin-ui-v4.9.0) (2026-11-09)


### Features

* **admin-ui:** add lion train CI and CD guides ([#15351](https://github.com/JiRaska/open-bank-oss/issues/15351)) ([1ebe1f7](https://github.com/JiRaska/open-bank-oss/commit/1ebe1f79801527fdd1d1e32f22aa7b7dadccad3b))

## [4.8.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.7.1...admin-ui-v4.8.0) (2026-11-09)


### Features

* **admin-ui:** add an evidence-linked expert testing matrix ([#15346](https://github.com/JiRaska/open-bank-oss/issues/15346)) ([7bd79ad](https://github.com/JiRaska/open-bank-oss/commit/7bd79ad095d3472db2e2751d9f916c74edb4b0a3))
* **ledger:** prove daily close completeness before enforcement ([#14179](https://github.com/JiRaska/open-bank-oss/issues/14179)) ([6107f91](https://github.com/JiRaska/open-bank-oss/commit/6107f91a8055fdf46f82b5b5eff701079fe1fdf5))


### Bug Fixes

* **admin-ui:** keep statutory returns visible when deadline status is unavailable ([#15343](https://github.com/JiRaska/open-bank-oss/issues/15343)) ([57d8a7c](https://github.com/JiRaska/open-bank-oss/commit/57d8a7c9ed4f5f97c95cfdb4caf580199a775cdc))
* **admin-ui:** read Temporal liveness from kube-state-metrics ([#15291](https://github.com/JiRaska/open-bank-oss/issues/15291)) ([a2830cd](https://github.com/JiRaska/open-bank-oss/commit/a2830cdc24b778f6d368962f67f38685d254a753))


### Performance

* **admin-ui:** load test evidence in bounded views ([#15310](https://github.com/JiRaska/open-bank-oss/issues/15310)) ([5a5030a](https://github.com/JiRaska/open-bank-oss/commit/5a5030ae78517c0a5be67a1f557877cba35a4271))

## [4.7.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.7.0...admin-ui-v4.7.1) (2026-11-08)


### Bug Fixes

* **admin-ui:** require system:view for the test explanation API ([#15282](https://github.com/JiRaska/open-bank-oss/issues/15282)) ([6b7d703](https://github.com/JiRaska/open-bank-oss/commit/6b7d7038048d427489459d4c1be4a46a2aaed222))

## [4.7.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.6.0...admin-ui-v4.7.0) (2026-11-08)


### Features

* **admin-ui:** make test evidence understandable and explorable ([#15236](https://github.com/JiRaska/open-bank-oss/issues/15236)) ([92a8d4a](https://github.com/JiRaska/open-bank-oss/commit/92a8d4aeea99f4dc084023bfeb25921a2932fc19))

## [4.6.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.5.1...admin-ui-v4.6.0) (2026-11-08)


### Features

* **admin-ui:** add visual Lion Quest course authoring for marketing ([#15227](https://github.com/JiRaska/open-bank-oss/issues/15227)) ([1274803](https://github.com/JiRaska/open-bank-oss/commit/127480353627a49e08d9108cdbc5259305ed32a5))


### Bug Fixes

* **admin-ui:** preserve every persisted sanctions schedule minute ([#15237](https://github.com/JiRaska/open-bank-oss/issues/15237)) ([e004f82](https://github.com/JiRaska/open-bank-oss/commit/e004f82afc982fe7452359d4bb232790a3d79d07)), closes [#13062](https://github.com/JiRaska/open-bank-oss/issues/13062)
* **admin-ui:** show Keycloak and Valkey versions instead of unknown ([#15256](https://github.com/JiRaska/open-bank-oss/issues/15256)) ([0907dc7](https://github.com/JiRaska/open-bank-oss/commit/0907dc74aab39526d5ce22c9daf5bac899371a15)), closes [#15128](https://github.com/JiRaska/open-bank-oss/issues/15128)

## [4.5.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.5.0...admin-ui-v4.5.1) (2026-11-08)


### Bug Fixes

* **admin-ui:** keep palette keys working off-input and keep customer identifiers out of pinned views ([#15206](https://github.com/JiRaska/open-bank-oss/issues/15206)) ([391b3fc](https://github.com/JiRaska/open-bank-oss/commit/391b3fc38d0084335b75c51efdd6e35618f767e4))

## [4.5.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.4.3...admin-ui-v4.5.0) (2026-11-08)


### Features

* **admin-ui:** unify workspace navigation, saved views and assistant search ([#15114](https://github.com/JiRaska/open-bank-oss/issues/15114)) ([7e6e555](https://github.com/JiRaska/open-bank-oss/commit/7e6e555324882d5cf44287f7a22da0e3bc42ae1b))

## [4.4.3](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.4.2...admin-ui-v4.4.3) (2026-11-07)


### Bug Fixes

* **admin-ui:** expose game management in loyalty navigation ([#15094](https://github.com/JiRaska/open-bank-oss/issues/15094)) ([af41e33](https://github.com/JiRaska/open-bank-oss/commit/af41e33c43e34e59ccbda5c0256cf901cfde1cdf))

## [4.4.2](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.4.1...admin-ui-v4.4.2) (2026-11-07)


### Bug Fixes

* **admin-ui:** preserve header commit badge contrast ([#15085](https://github.com/JiRaska/open-bank-oss/issues/15085)) ([4c59828](https://github.com/JiRaska/open-bank-oss/commit/4c598286b7315947e775f8df8e43c37b61a14926))
* **admin-ui:** refresh cluster-topology snapshot when GitOps inputs change ([#14599](https://github.com/JiRaska/open-bank-oss/issues/14599)) ([abbbf30](https://github.com/JiRaska/open-bank-oss/commit/abbbf309cd3a810a27abd54803e9b417ab58b0aa))

## [4.4.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.4.0...admin-ui-v4.4.1) (2026-11-07)


### Bug Fixes

* **admin-ui,mcp-service:** align remaining domain consumers ([#15040](https://github.com/JiRaska/open-bank-oss/issues/15040)) ([7e5b6d5](https://github.com/JiRaska/open-bank-oss/commit/7e5b6d552d94dd952dc1e5e0a549439e87896a18))

## [4.4.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.3.0...admin-ui-v4.4.0) (2026-11-07)


### Features

* **admin-ui:** make access matrix compact and compare selected roles ([#15032](https://github.com/JiRaska/open-bank-oss/issues/15032)) ([173c387](https://github.com/JiRaska/open-bank-oss/commit/173c3877b246b8a6710cb4536aeb87a466cea7d5))

## [4.3.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.2.0...admin-ui-v4.3.0) (2026-11-06)


### Features

* **admin-ui:** explain access preview roles and permissions in Czech and English ([#14997](https://github.com/JiRaska/open-bank-oss/issues/14997)) ([fe9b4d1](https://github.com/JiRaska/open-bank-oss/commit/fe9b4d17dd3ec06cbf5012ba752811279d8b523d))

## [4.2.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.1.0...admin-ui-v4.2.0) (2026-11-06)


### Features

* **admin-ui:** preview role and permission catalog in settings ([#14980](https://github.com/JiRaska/open-bank-oss/issues/14980)) ([e1530f5](https://github.com/JiRaska/open-bank-oss/commit/e1530f5b31a0bde3b73064c42c6f45d08bcc8b7f))
* **engagement,customer-edge,admin-ui:** manage Lion Quest chapters through the bank ([#14964](https://github.com/JiRaska/open-bank-oss/issues/14964)) ([beb444f](https://github.com/JiRaska/open-bank-oss/commit/beb444f56996633fa564719fe5dca1b8ec943a96))


### Bug Fixes

* **admin-ui:** derive business domains from canonical governance ([#14953](https://github.com/JiRaska/open-bank-oss/issues/14953)) ([20e2adf](https://github.com/JiRaska/open-bank-oss/commit/20e2adf3413cc2d484a1138228d2d843562fd4f1))

## [4.1.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v4.0.0...admin-ui-v4.1.0) (2026-11-06)


### Features

* **products:** obp CLI and MCP product tools over a shared ProductToolkit (ADR-0352 phase 5a) ([#14205](https://github.com/JiRaska/open-bank-oss/issues/14205)) ([ba97611](https://github.com/JiRaska/open-bank-oss/commit/ba9761178b8f2abbf3516ec679a49ab694f95b59))

## [4.0.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v3.18.0...admin-ui-v4.0.0) (2026-11-06)


### ⚠ BREAKING CHANGES

* **pension-fund:** version pinned fund API and transition clients ([#13207](https://github.com/JiRaska/open-bank-oss/issues/13207))

### Features

* **pension-fund:** version pinned fund API and transition clients ([#13207](https://github.com/JiRaska/open-bank-oss/issues/13207)) ([4592d82](https://github.com/JiRaska/open-bank-oss/commit/4592d82576861a903ecc1b7c2d0e62863395f68e))


### Bug Fixes

* **admin-ui:** keep the SSO button disabled until the login page hydrates ([#14782](https://github.com/JiRaska/open-bank-oss/issues/14782)) ([f82897e](https://github.com/JiRaska/open-bank-oss/commit/f82897efdebe95cac3b70f289174a787c93ecd58)), closes [#14779](https://github.com/JiRaska/open-bank-oss/issues/14779)
* **admin-ui:** override glob to 14.0.2 and minimatch to 11.0.1 for advisories ([#14761](https://github.com/JiRaska/open-bank-oss/issues/14761)) ([5bd6a1b](https://github.com/JiRaska/open-bank-oss/commit/5bd6a1b530a3a10aa57c83305cde0393c2425b78)), closes [#14757](https://github.com/JiRaska/open-bank-oss/issues/14757)
* **admin-ui:** queue sanctions list refresh on the v2 trigger and show the queued state ([#14789](https://github.com/JiRaska/open-bank-oss/issues/14789)) ([eb48aee](https://github.com/JiRaska/open-bank-oss/commit/eb48aee81a3af10444b4e0269f45825307a7e161)), closes [#14780](https://github.com/JiRaska/open-bank-oss/issues/14780)
* **admin-ui:** show auth-blocked fuzz operations as not run on the DAST tile ([#14778](https://github.com/JiRaska/open-bank-oss/issues/14778)) ([bee9491](https://github.com/JiRaska/open-bank-oss/commit/bee94917d748a5de85b63a6cc62bb76d0d0d8ef2))

## [3.18.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v3.17.0...admin-ui-v3.18.0) (2026-11-05)


### Features

* **admin-ui:** show statutory return status read only ([#14614](https://github.com/JiRaska/open-bank-oss/issues/14614)) ([08bb761](https://github.com/JiRaska/open-bank-oss/commit/08bb7612ba1d966ac9856bcd303344cd605bf4ba))


### Bug Fixes

* **admin-ui:** tolerate slow fleet documentation probes and discover agent namespaces ([#14168](https://github.com/JiRaska/open-bank-oss/issues/14168)) ([7280f51](https://github.com/JiRaska/open-bank-oss/commit/7280f51d45c53706cbd910f78fc881c25c11290e))
* **developer-portal:** audit developer portal accessibility in CI ([#14605](https://github.com/JiRaska/open-bank-oss/issues/14605)) ([654a9be](https://github.com/JiRaska/open-bank-oss/commit/654a9bec450ac43222cd68231bbf233174a192ed))

## [3.17.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v3.16.0...admin-ui-v3.17.0) (2026-11-03)


### Features

* **admin-ui:** bundle eight strict-lane CI and Test Intelligence fixes ([#14495](https://github.com/JiRaska/open-bank-oss/issues/14495)) ([5fee7a5](https://github.com/JiRaska/open-bank-oss/commit/5fee7a5772c4b9665f8dcf095930bb8c9604d530))

## [3.16.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v3.15.3...admin-ui-v3.16.0) (2026-11-01)


### Features

* **admin-ui:** show synthetic journey verdicts in the evidence matrix ([#14362](https://github.com/JiRaska/open-bank-oss/issues/14362)) ([4509c9a](https://github.com/JiRaska/open-bank-oss/commit/4509c9aaef9ae0f72a20515c5b7618cbeacca667))

## [3.15.3](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v3.15.2...admin-ui-v3.15.3) (2026-10-31)


### Bug Fixes

* **admin-ui:** read k6 journey p95 as seconds in Test Intelligence ([#14357](https://github.com/JiRaska/open-bank-oss/issues/14357)) ([1c8f2f1](https://github.com/JiRaska/open-bank-oss/commit/1c8f2f1a60c8ac2a28aea5ab88542752bfebfaad))

## [3.15.2](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v3.15.1...admin-ui-v3.15.2) (2026-10-30)


### Bug Fixes

* **admin-ui:** accept bilingual topology copy in the content snapshot validator ([#14323](https://github.com/JiRaska/open-bank-oss/issues/14323)) ([f27d366](https://github.com/JiRaska/open-bank-oss/commit/f27d366b1f6aab19a9bd88e1a583ac3425c42193))
* **admin-ui:** seed sidebar roles from the session cookie to paint operator nav in one pass ([#14319](https://github.com/JiRaska/open-bank-oss/issues/14319)) ([0a52218](https://github.com/JiRaska/open-bank-oss/commit/0a52218b038e25eb4d42aa8f29b6caaba88420a5)), closes [#14295](https://github.com/JiRaska/open-bank-oss/issues/14295)

## [3.15.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v3.15.0...admin-ui-v3.15.1) (2026-10-30)


### Bug Fixes

* **admin-ui:** read FinOps anomalies from Alertmanager's route prefix ([#14279](https://github.com/JiRaska/open-bank-oss/issues/14279)) ([21a23de](https://github.com/JiRaska/open-bank-oss/commit/21a23de382a5b78568b7b5107b216e79e4bafe5e))
* **product-catalog,admin-ui:** refuse duplicate JSON keys; keep unsaved Expert edits on IR save ([#14287](https://github.com/JiRaska/open-bank-oss/issues/14287)) ([e8c3978](https://github.com/JiRaska/open-bank-oss/commit/e8c3978adaf81c64394827733a0642914f368631))
* **treasury:** record a posting intent before the ledger call ([#14220](https://github.com/JiRaska/open-bank-oss/issues/14220)) ([059840b](https://github.com/JiRaska/open-bank-oss/commit/059840b74eb1f495df083e12296842ad4dbd4d80))

## [3.15.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v3.14.0...admin-ui-v3.15.0) (2026-10-30)


### Features

* **admin-ui:** make Test Intelligence readable at a glance ([#14272](https://github.com/JiRaska/open-bank-oss/issues/14272)) ([76d73e6](https://github.com/JiRaska/open-bank-oss/commit/76d73e6f2840125b62fdccea3e3ef84af683632a))
* **admin-ui:** render cluster and regulatory pages bilingually, guard Czech UI literals ([#14277](https://github.com/JiRaska/open-bank-oss/issues/14277)) ([ab7bebc](https://github.com/JiRaska/open-bank-oss/commit/ab7bebc0ef096be7dec8679ea4d8cd3facd10e38))
* **product-catalog,admin-ui:** Studio product IR editor with server-side lint (ADR-0352 5b, part 1) ([#14253](https://github.com/JiRaska/open-bank-oss/issues/14253)) ([40c80c7](https://github.com/JiRaska/open-bank-oss/commit/40c80c700aba881f05069999c34647b9c2912bf5))

## [3.14.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v3.13.1...admin-ui-v3.14.0) (2026-10-28)


### Features

* **admin-ui:** project new simulation scenarios onto their services (Refs [#667](https://github.com/JiRaska/open-bank-oss/issues/667)) ([#14118](https://github.com/JiRaska/open-bank-oss/issues/14118)) ([f4c4b37](https://github.com/JiRaska/open-bank-oss/commit/f4c4b371b8bfda07a388854eb5c48c86b3f1e6c8))

## [3.13.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v3.13.0...admin-ui-v3.13.1) (2026-10-28)


### Bug Fixes

* **admin-ui:** refresh cluster declarations from reviewed content ([#13469](https://github.com/JiRaska/open-bank-oss/issues/13469)) ([44fb070](https://github.com/JiRaska/open-bank-oss/commit/44fb0709c28b94750e3dddbc6c90b826f3495e96))

## [3.13.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v3.12.2...admin-ui-v3.13.0) (2026-10-27)


### Features

* **admin-ui:** feed the trace-contract layer of the Test Intelligence matrix ([#12865](https://github.com/JiRaska/open-bank-oss/issues/12865)) ([97b5086](https://github.com/JiRaska/open-bank-oss/commit/97b5086d5c6e2f67f64d4b6a29d6f2855b590245))

## [3.12.2](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v3.12.1...admin-ui-v3.12.2) (2026-10-26)


### Bug Fixes

* **treasury:** versioned deal saves, override eligibility and a reference-only editor role ([#13756](https://github.com/JiRaska/open-bank-oss/issues/13756)) ([e710754](https://github.com/JiRaska/open-bank-oss/commit/e71075488dcfb88c5deb10d426c00d27e5dfa051))

## [3.12.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v3.12.0...admin-ui-v3.12.1) (2026-10-26)


### Bug Fixes

* **agent-service:** preserve PR-scoped owner intent under reviewed policy ([#13798](https://github.com/JiRaska/open-bank-oss/issues/13798)) ([e9a5401](https://github.com/JiRaska/open-bank-oss/commit/e9a540196e0aa6181194adf8f3181386357ddc57))

## [3.12.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v3.11.0...admin-ui-v3.12.0) (2026-10-24)


### Features

* **treasury:** reference data and the cash-flow ledger for the five existing products (ADR-0344 phase 0) ([#13614](https://github.com/JiRaska/open-bank-oss/issues/13614)) ([42eec93](https://github.com/JiRaska/open-bank-oss/commit/42eec93ad9ee5c85728242d9b559515037391274))


### Bug Fixes

* **admin-ui:** Camera QR page describes the domain-verified link, not the bare scheme ([#13737](https://github.com/JiRaska/open-bank-oss/issues/13737)) ([4a84a1c](https://github.com/JiRaska/open-bank-oss/commit/4a84a1c77e8da18e73ef20cbc87d5b7573116b4b))
* **agent-service:** preserve merge actors and authorization evidence ([#13764](https://github.com/JiRaska/open-bank-oss/issues/13764)) ([5715671](https://github.com/JiRaska/open-bank-oss/commit/571567125e6762da9edd6c5d6adabac9848e6720))

## [3.11.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v3.10.3...admin-ui-v3.11.0) (2026-10-23)


### Features

* **products:** Product as Code phase 2 — openbank-products, signed publish-ir, pinned-revision loader (ADR-0352) ([#13644](https://github.com/JiRaska/open-bank-oss/issues/13644)) ([44b68d0](https://github.com/JiRaska/open-bank-oss/commit/44b68d002817537e5fbb1699522b8b1568b3d0ff))

## [3.10.3](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v3.10.2...admin-ui-v3.10.3) (2026-10-22)


### Bug Fixes

* **admin-ui:** honor opaque SDD creditor identifiers when reading mandates ([#13611](https://github.com/JiRaska/open-bank-oss/issues/13611)) ([62e70fd](https://github.com/JiRaska/open-bank-oss/commit/62e70fdb36d48322c7cd7a677208b7e5f8398159))
* **admin-ui:** observe Karpenter runtime version with honest provenance ([#13592](https://github.com/JiRaska/open-bank-oss/issues/13592)) ([0c41dfa](https://github.com/JiRaska/open-bank-oss/commit/0c41dfad12b0862fcb5ef7babbbc99802d3c5002))
* **admin-ui:** read published platform declarations independently of images ([#13591](https://github.com/JiRaska/open-bank-oss/issues/13591)) ([15ba450](https://github.com/JiRaska/open-bank-oss/commit/15ba450ee81b0eb0255ff90385db02d3c18cdb28))
* **admin-ui:** refresh FinOps domain classification from published governance ([#13598](https://github.com/JiRaska/open-bank-oss/issues/13598)) ([e56e860](https://github.com/JiRaska/open-bank-oss/commit/e56e860a1e25af0616df6420946c7234d10899f2))
* **admin-ui:** refresh repository documentation from reviewed content ([#13607](https://github.com/JiRaska/open-bank-oss/issues/13607)) ([a8de1db](https://github.com/JiRaska/open-bank-oss/commit/a8de1db7b1c8afb7f6f0175b768424be5819c67d))
* **admin-ui:** resolve staged IaC and published BPMN inventory ([#13590](https://github.com/JiRaska/open-bank-oss/issues/13590)) ([94852ab](https://github.com/JiRaska/open-bank-oss/commit/94852ab2836a638892c56fd2c8a6a86ceb9960bd))


### Performance

* **admin-ui:** reuse verified immutable evidence bodies ([#13600](https://github.com/JiRaska/open-bank-oss/issues/13600)) ([9d211e9](https://github.com/JiRaska/open-bank-oss/commit/9d211e9370a14b3ba3b3e5d454b558c48379e14f))

## [3.10.2](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v3.10.1...admin-ui-v3.10.2) (2026-10-22)


### Bug Fixes

* **admin-ui:** stop running the readiness collector inside the image build ([#13577](https://github.com/JiRaska/open-bank-oss/issues/13577)) ([00c6dfe](https://github.com/JiRaska/open-bank-oss/commit/00c6dfeca7b357d4bca7d72168230c5da12595b9)), closes [#13014](https://github.com/JiRaska/open-bank-oss/issues/13014)

## [3.10.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v3.10.0...admin-ui-v3.10.1) (2026-10-22)


### Bug Fixes

* **admin-ui:** correct the Camera QR pilot step for the bank chooser ([#13569](https://github.com/JiRaska/open-bank-oss/issues/13569)) ([c7f52bc](https://github.com/JiRaska/open-bank-oss/commit/c7f52bce3b4a447e9bedad6e676b2cb971da7f5c)), closes [#13541](https://github.com/JiRaska/open-bank-oss/issues/13541)

## [3.10.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v3.9.1...admin-ui-v3.10.0) (2026-10-22)


### Features

* **ledger:** day-close participants — the accounting day waits for product services (ADR-0342) ([#13197](https://github.com/JiRaska/open-bank-oss/issues/13197)) ([cc8b400](https://github.com/JiRaska/open-bank-oss/commit/cc8b40005ac00a2c73142a6890fa146556017950))

## [3.9.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v3.9.0...admin-ui-v3.9.1) (2026-10-21)


### Bug Fixes

* **admin-ui:** observe ClickHouse and resolve lifecycle release links ([#13497](https://github.com/JiRaska/open-bank-oss/issues/13497)) ([fd7f44d](https://github.com/JiRaska/open-bank-oss/commit/fd7f44dd42c223be3f63eea73360884d451beaad))


### Security

* **billing:** redact assessment logs and isolate role tests ([#13549](https://github.com/JiRaska/open-bank-oss/issues/13549)) ([9f80e96](https://github.com/JiRaska/open-bank-oss/commit/9f80e96a47c5abf33749c8b5d7c9bd20c488e8c9))

## [3.9.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v3.8.9...admin-ui-v3.9.0) (2026-10-21)


### Features

* **admin-ui:** Camera QR docs page — SPAYD the phone camera can read ([#13542](https://github.com/JiRaska/open-bank-oss/issues/13542)) ([12b5a19](https://github.com/JiRaska/open-bank-oss/commit/12b5a19855722ae5ddd838a5a3c9ed39006f1904))
* **admin-ui:** derive declared platform inventory from sources ([#13498](https://github.com/JiRaska/open-bank-oss/issues/13498)) ([fb129b0](https://github.com/JiRaska/open-bank-oss/commit/fb129b021422c84a0adc49d1d68f7ed039e00393))
* **product-catalog:** expose schema approval policy; move consumers off pension-approval aliases ([#13496](https://github.com/JiRaska/open-bank-oss/issues/13496)) ([6174564](https://github.com/JiRaska/open-bank-oss/commit/61745645e041c190e49bfe9d01d384a80bc7bce9))


### Bug Fixes

* **admin-ui:** derive catalog schema dependency closure ([#13494](https://github.com/JiRaska/open-bank-oss/issues/13494)) ([5fd0448](https://github.com/JiRaska/open-bank-oss/commit/5fd0448dccfbca541d8e02fc43d25873bab12fc2))
* **admin-ui:** preserve configuration freshness and workload identity ([#13493](https://github.com/JiRaska/open-bank-oss/issues/13493)) ([81c8396](https://github.com/JiRaska/open-bank-oss/commit/81c839601ee918eb216c6311e7a5b71635f5bd94))

## [3.8.9](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v3.8.8...admin-ui-v3.8.9) (2026-10-20)


### Bug Fixes

* **admin-ui:** derive complete inventory and Kafka versions from source evidence ([#13466](https://github.com/JiRaska/open-bank-oss/issues/13466)) ([b3944f4](https://github.com/JiRaska/open-bank-oss/commit/b3944f497cb395f3da82265c4f88dd1451dd4359))
* **admin-ui:** expose security evidence source and freshness ([#13465](https://github.com/JiRaska/open-bank-oss/issues/13465)) ([9e9545a](https://github.com/JiRaska/open-bank-oss/commit/9e9545a59bccb3b17d6f7deec14a57d6a5fe4505))

## [3.8.8](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v3.8.7...admin-ui-v3.8.8) (2026-10-20)


### Bug Fixes

* **admin-ui:** publish bounded evidence and report truthful health freshness ([#13458](https://github.com/JiRaska/open-bank-oss/issues/13458)) ([a911f62](https://github.com/JiRaska/open-bank-oss/commit/a911f62c386791c09b79fc35ceb758764445bdd7))

## [3.8.7](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v3.8.6...admin-ui-v3.8.7) (2026-10-19)


### Bug Fixes

* **admin-ui:** let the comms checker reach the four-eyes workbench ([#12884](https://github.com/JiRaska/open-bank-oss/issues/12884)) ([e1b898f](https://github.com/JiRaska/open-bank-oss/commit/e1b898ffbf0ff7c4fa4efb9172eeba1f8cbe4bed))

## [3.8.6](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v3.8.5...admin-ui-v3.8.6) (2026-10-19)


### Bug Fixes

* **admin-ui:** refresh operational evidence and restore source-backed views ([#13391](https://github.com/JiRaska/open-bank-oss/issues/13391)) ([e5cfe1a](https://github.com/JiRaska/open-bank-oss/commit/e5cfe1a3bb4898a5dbd4ffc3da3e8790baf88fd9))

## [3.8.5](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v3.8.4...admin-ui-v3.8.5) (2026-10-19)


### Bug Fixes

* **admin-ui:** show only the five newest EKS versions ([#13385](https://github.com/JiRaska/open-bank-oss/issues/13385)) ([a64d0f3](https://github.com/JiRaska/open-bank-oss/commit/a64d0f3fd882d9771d757525a7e39154b9484b84))

## [3.8.4](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v3.8.3...admin-ui-v3.8.4) (2026-10-19)


### Bug Fixes

* **admin-ui:** isolate operational evidence and enforce delivery boundaries ([#13372](https://github.com/JiRaska/open-bank-oss/issues/13372)) ([9da523d](https://github.com/JiRaska/open-bank-oss/commit/9da523d1f38f3e416e5428ad1ebe7070108474a1))

## [3.8.3](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v3.8.2...admin-ui-v3.8.3) (2026-10-19)


### Bug Fixes

* **admin-ui:** preserve unknown costs and skip inactive blob warm-up ([#13200](https://github.com/JiRaska/open-bank-oss/issues/13200)) ([a8c619b](https://github.com/JiRaska/open-bank-oss/commit/a8c619b14dbac8dbea9311ae57dd35e81e409f72))

## [3.8.2](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v3.8.1...admin-ui-v3.8.2) (2026-10-19)


### Bug Fixes

* **admin-ui:** preserve accessible labels with UI dependency updates ([#13329](https://github.com/JiRaska/open-bank-oss/issues/13329)) ([638a27c](https://github.com/JiRaska/open-bank-oss/commit/638a27c6ed541d8f6785af8f8b9571b87d84dcce))

## [3.8.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v3.8.0...admin-ui-v3.8.1) (2026-10-19)


### Bug Fixes

* **admin-ui:** preserve health identity across namespaces ([#13356](https://github.com/JiRaska/open-bank-oss/issues/13356)) ([8590616](https://github.com/JiRaska/open-bank-oss/commit/8590616bd329b141332ce43ddd0fa8d83c2f7872))

## [3.8.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v3.7.1...admin-ui-v3.8.0) (2026-10-19)


### Features

* **admin-ui:** publish runtime evidence and verify deployable images ([#13337](https://github.com/JiRaska/open-bank-oss/issues/13337)) ([83a53d7](https://github.com/JiRaska/open-bank-oss/commit/83a53d7c21149e093c569f283c98b10b5b9b0725))


### Bug Fixes

* **admin-ui:** distinguish collector failures from service outages ([#13334](https://github.com/JiRaska/open-bank-oss/issues/13334)) ([45aedc3](https://github.com/JiRaska/open-bank-oss/commit/45aedc3427d89028a81162a44fcad6391e5e5bc2))

## [3.7.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v3.7.0...admin-ui-v3.7.1) (2026-10-18)


### Security

* **admin-ui:** remove dynamic data from regulatory error logs ([#13288](https://github.com/JiRaska/open-bank-oss/issues/13288)) ([75d35f2](https://github.com/JiRaska/open-bank-oss/commit/75d35f2207bcec7c5d128fecc55a84a69ea13299))

## [3.7.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v3.6.0...admin-ui-v3.7.0) (2026-10-18)


### Features

* **admin-ui,party:** find clients by name, national ID or birth date instead of UUID; fix state incentives ([#13199](https://github.com/JiRaska/open-bank-oss/issues/13199)) ([3c3f742](https://github.com/JiRaska/open-bank-oss/commit/3c3f742dc0c39af010d9fa2fa8a3a7ad34b74713))
* **admin-ui:** generate the six catalogue-only regulatory reports ([#13219](https://github.com/JiRaska/open-bank-oss/issues/13219)) ([7d73b53](https://github.com/JiRaska/open-bank-oss/commit/7d73b536e278a558487f4c3af3f05bd7da5302fe))

## [3.6.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v3.5.2...admin-ui-v3.6.0) (2026-10-18)


### Features

* **admin-ui:** publish Test Intelligence evidence per running commit ([#13208](https://github.com/JiRaska/open-bank-oss/issues/13208)) ([de6d9ac](https://github.com/JiRaska/open-bank-oss/commit/de6d9ac2c8c02ee8d0b9efb42d4092878e2dece8))


### Bug Fixes

* **admin-ui:** join Test Intelligence to the running commit behind one cached snapshot ([#13203](https://github.com/JiRaska/open-bank-oss/issues/13203)) ([5b2ac4e](https://github.com/JiRaska/open-bank-oss/commit/5b2ac4ef59e698368cb3c6fcfe0884fe58ab9f29))

## [3.5.2](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v3.5.1...admin-ui-v3.5.2) (2026-10-18)


### Bug Fixes

* **flaky-test-hunter:** drop the inputless weekly sweep and open real tracking issues ([#13155](https://github.com/JiRaska/open-bank-oss/issues/13155)) ([5fd2d53](https://github.com/JiRaska/open-bank-oss/commit/5fd2d5368e48e2f225b0bde1518b52d2b354a209))

## [3.5.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v3.5.0...admin-ui-v3.5.1) (2026-10-18)


### Bug Fixes

* **admin-ui:** make DWH reports work against the live ClickHouse ([#13218](https://github.com/JiRaska/open-bank-oss/issues/13218)) ([01ad53e](https://github.com/JiRaska/open-bank-oss/commit/01ad53eac2c28997c671160f384b7988c4320e78))


### Security

* **notification:** reserve commstemplate.publish for ROLE_COMMS_APPROVER ([#13133](https://github.com/JiRaska/open-bank-oss/issues/13133)) ([de2b093](https://github.com/JiRaska/open-bank-oss/commit/de2b0936fd079f9affd5f24b4eaf7532c54d6f55))

## [3.5.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v3.4.2...admin-ui-v3.5.0) (2026-10-17)


### Features

* **campaign:** bound bulk admission and define communication governance ([#12166](https://github.com/JiRaska/open-bank-oss/issues/12166)) ([2693719](https://github.com/JiRaska/open-bank-oss/commit/2693719ec0e122f9d019a9c7b6b8b8246437e950))


### Bug Fixes

* **admin-ui:** request catalog:read so Product Studio can read the v2 catalog ([#12809](https://github.com/JiRaska/open-bank-oss/issues/12809)) ([1ea8f25](https://github.com/JiRaska/open-bank-oss/commit/1ea8f254a717b91dd301c3d11adede531dd30d19))

## [3.4.2](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v3.4.1...admin-ui-v3.4.2) (2026-10-16)


### Bug Fixes

* **pension:** staff contract search and state-contribution deadlines NPE ([#12943](https://github.com/JiRaska/open-bank-oss/issues/12943)) ([a012019](https://github.com/JiRaska/open-bank-oss/commit/a012019c14d530e454bc1c4aa3a323294a31e7e0))

## [3.4.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v3.4.0...admin-ui-v3.4.1) (2026-10-16)


### Security

* **admin-ui:** patch inherited KaTeX rendering trust ([#12551](https://github.com/JiRaska/open-bank-oss/issues/12551)) ([82e97b2](https://github.com/JiRaska/open-bank-oss/commit/82e97b24fef656fb83422f778b83e363580d3fba))

## [3.4.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v3.3.0...admin-ui-v3.4.0) (2026-10-16)


### Features

* **agent-service:** record merges and stage gated development ([#12883](https://github.com/JiRaska/open-bank-oss/issues/12883)) ([86de551](https://github.com/JiRaska/open-bank-oss/commit/86de551e12b23564b6addce940508be73339e94c))

## [3.3.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v3.2.0...admin-ui-v3.3.0) (2026-10-16)


### Features

* **referral,admin-ui,infra:** marketing self-serve MGM programs (create → approve → publish) ([#13000](https://github.com/JiRaska/open-bank-oss/issues/13000)) ([feee4f3](https://github.com/JiRaska/open-bank-oss/commit/feee4f3b3c751f7f38622d7a40062355b274d70f))

## [3.2.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v3.1.1...admin-ui-v3.2.0) (2026-10-16)


### Features

* **approval:** ADR-0227 D1 canonical ApprovalItem + D3 inbox amount/risk/age filters ([#12768](https://github.com/JiRaska/open-bank-oss/issues/12768)) ([5cc84e1](https://github.com/JiRaska/open-bank-oss/commit/5cc84e195a86d8453e3af84d73d70329940cd006))

## [3.1.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v3.1.0...admin-ui-v3.1.1) (2026-10-16)


### Bug Fixes

* **admin-ui:** let the comms checker reach the style editor — OR-set route guard ([#12864](https://github.com/JiRaska/open-bank-oss/issues/12864)) ([f52bd78](https://github.com/JiRaska/open-bank-oss/commit/f52bd78169a1e567440c1eb4b75c6b6a751c361d)), closes [#12830](https://github.com/JiRaska/open-bank-oss/issues/12830)

## [3.1.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v3.0.0...admin-ui-v3.1.0) (2026-10-14)


### Features

* **campaign:** pin published MGM programme versions ([#12820](https://github.com/JiRaska/open-bank-oss/issues/12820)) ([b7d7d76](https://github.com/JiRaska/open-bank-oss/commit/b7d7d7614769915158e01febec715cfdbc8621c6))
* **referral:** shareable referral link e2e + activate referral-service on sandbox ([#12813](https://github.com/JiRaska/open-bank-oss/issues/12813)) ([b2e006a](https://github.com/JiRaska/open-bank-oss/commit/b2e006aca9f2485e08599f5d782fbc86485a7270))

## [3.0.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v2.0.0...admin-ui-v3.0.0) (2026-10-14)


### ⚠ BREAKING CHANGES

* **customer-edge,admin-ui:** pension-service API moves to /api/v2; POST /api/v1/pension/contracts/{id}/activate and /early-termination are removed, and PUT .../strategy requires SCA.

### Features

* **customer-edge,admin-ui:** pension lifecycle UI and BFF (ADR-0334 S6) ([#12359](https://github.com/JiRaska/open-bank-oss/issues/12359)) ([542d3aa](https://github.com/JiRaska/open-bank-oss/commit/542d3aa3d8b6daef4da9f254dda257231e0bdbf2))

## [2.0.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v1.0.0...admin-ui-v2.0.0) (2026-10-14)


### ⚠ BREAKING CHANGES

* **pension:** pension-service API moves to /api/v2; POST /api/v1/pension/contracts/{id}/activate and /early-termination are removed, and PUT .../strategy requires SCA.

### Features

* **pension:** final integration of follow-ups F1-F7 (ADR-0334 final integration) ([#12435](https://github.com/JiRaska/open-bank-oss/issues/12435)) ([1a7bd7e](https://github.com/JiRaska/open-bank-oss/commit/1a7bd7e31b28ed2c938abbb95cf4a73757c26eed))

## [1.0.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.277.3...admin-ui-v1.0.0) (2026-10-12)


### ⚠ BREAKING CHANGES

* **communication:** Style writes now use /api/v2/personas and require basePublishedVersion. The v1 published-style read remains available.

### Bug Fixes

* **communication:** reject stale style publication ([#12294](https://github.com/JiRaska/open-bank-oss/issues/12294)) ([aea8ae9](https://github.com/JiRaska/open-bank-oss/commit/aea8ae95b291dcf7548f82b5482839b5747430da))

## [0.277.3](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.277.2...admin-ui-v0.277.3) (2026-10-11)


### Bug Fixes

* **admin-ui:** derive the service registry from the catalog instead of eight hand-kept lists ([#12487](https://github.com/JiRaska/open-bank-oss/issues/12487)) ([6bb5662](https://github.com/JiRaska/open-bank-oss/commit/6bb5662771c96c5954e3078e39c56b9c107352ae))

## [0.277.2](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.277.1...admin-ui-v0.277.2) (2026-10-11)


### Bug Fixes

* **admin-ui:** derive platform versions from infra sources instead of literals ([#12469](https://github.com/JiRaska/open-bank-oss/issues/12469)) ([fff7b94](https://github.com/JiRaska/open-bank-oss/commit/fff7b94ca61a86ce8e5aea0a4f1ec6780895acc8))

## [0.277.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.277.0...admin-ui-v0.277.1) (2026-10-08)


### Bug Fixes

* **infra:** improve public portal metadata and contrast ([#12279](https://github.com/JiRaska/open-bank-oss/issues/12279)) ([b94fee2](https://github.com/JiRaska/open-bank-oss/commit/b94fee283612664a84aada74464a0486cc91d5d4))

## [0.277.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.276.2...admin-ui-v0.277.0) (2026-10-08)


### Features

* **communication:** publish editable app copy catalog ([#12276](https://github.com/JiRaska/open-bank-oss/issues/12276)) ([93a6479](https://github.com/JiRaska/open-bank-oss/commit/93a6479d28b56c57efb381b3f550e5c10aa92958))

## [0.276.2](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.276.1...admin-ui-v0.276.2) (2026-10-07)


### Bug Fixes

* **approval:** preserve verified maker actor kind ([#12159](https://github.com/JiRaska/open-bank-oss/issues/12159)) ([74cba34](https://github.com/JiRaska/open-bank-oss/commit/74cba348b75c0b318902c033bf81356ddba32393))

## [0.276.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.276.0...admin-ui-v0.276.1) (2026-10-07)


### Security

* **admin-ui:** remediate source-map-js and refresh CI actions ([ac03f98](https://github.com/JiRaska/open-bank-oss/commit/ac03f98211e8b5bdc68ecb19dc2c092403081d06))

## [0.276.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.275.0...admin-ui-v0.276.0) (2026-10-04)


### Features

* **admin-ui:** answer the ADR-0234 tool gate in Envoy ext_authz's contract ([#12054](https://github.com/JiRaska/open-bank-oss/issues/12054)) ([2911238](https://github.com/JiRaska/open-bank-oss/commit/2911238bc245f138f320adc84bb2b303af956222)), closes [#11258](https://github.com/JiRaska/open-bank-oss/issues/11258)
* **admin-ui:** show the evidence trail's integrity verdict on the loan application page ([#11973](https://github.com/JiRaska/open-bank-oss/issues/11973)) ([aa4073a](https://github.com/JiRaska/open-bank-oss/commit/aa4073ac75428608a2c67c6839034676479ea8ee)), closes [#11900](https://github.com/JiRaska/open-bank-oss/issues/11900)
* **risk-engine:** IRRBB data gaps, default curve set and limit-based outlier test, with an admin-ui panel ([#12032](https://github.com/JiRaska/open-bank-oss/issues/12032)) ([6cf7d47](https://github.com/JiRaska/open-bank-oss/commit/6cf7d479c2733a54ec6036388e465f9430b134b9))
* **risk-engine:** project treasury money-market deals into IRRBB gap, EVE and NII ([#12051](https://github.com/JiRaska/open-bank-oss/issues/12051)) ([8f4633a](https://github.com/JiRaska/open-bank-oss/commit/8f4633a6cfb93a4422fb9a749d2fcf9f670a8dde))
* **sca:** show reviewers what an operator approval binds (device and payment summary) ([#11965](https://github.com/JiRaska/open-bank-oss/issues/11965)) ([a93caba](https://github.com/JiRaska/open-bank-oss/commit/a93caba29a636bd286301d6118d07dd863e1da49))
* **treasury:** enforce product limits at submit and re-check at approval ([#11997](https://github.com/JiRaska/open-bank-oss/issues/11997)) ([b17185e](https://github.com/JiRaska/open-bank-oss/commit/b17185e44d1ac92709f178ea663ef0cef84d5bdd))


### Bug Fixes

* **admin-ui:** restore approval source routing and notification Redis ([#12082](https://github.com/JiRaska/open-bank-oss/issues/12082)) ([962977c](https://github.com/JiRaska/open-bank-oss/commit/962977c0195852a1d42f719e73d8ae5081f54670))
* **card-processing:** require idempotency keys on token status and dispute refresh ([#12031](https://github.com/JiRaska/open-bank-oss/issues/12031)) ([dfe96df](https://github.com/JiRaska/open-bank-oss/commit/dfe96dffa0265d4c6c224098f4705aa8bede40fb))
* **docs:** keep every runnable service documentation current ([#11989](https://github.com/JiRaska/open-bank-oss/issues/11989)) ([88b6e08](https://github.com/JiRaska/open-bank-oss/commit/88b6e087386cd885badf22f75cc4694faa0f30bd))
* **lending:** require a decision to leave the four-eyes state ([#12081](https://github.com/JiRaska/open-bank-oss/issues/12081)) ([9ea7d14](https://github.com/JiRaska/open-bank-oss/commit/9ea7d1494450d9a1522bfbce9c6da65dc0e35c8f))

## [0.275.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.274.0...admin-ui-v0.275.0) (2026-10-03)


### Features

* **card-processing:** network-token and dispute-case lifecycle — the callers for the phase-2 ports (ADR-0283 phase 3) ([#8864](https://github.com/JiRaska/open-bank-oss/issues/8864)) ([1851c09](https://github.com/JiRaska/open-bank-oss/commit/1851c09ad884c1778e753ff9c162438da27296a7))

## [0.274.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.273.0...admin-ui-v0.274.0) (2026-10-03)


### Features

* **admin-ui:** review SCA and settlement operator approvals in the inbox ([#11949](https://github.com/JiRaska/open-bank-oss/issues/11949)) ([dcdf4e2](https://github.com/JiRaska/open-bank-oss/commit/dcdf4e2706b4c8d3dde3895b81246e22fb76473a)), closes [#10041](https://github.com/JiRaska/open-bank-oss/issues/10041)
* **settlement:** query a settlement's status, with an operator page ([#11935](https://github.com/JiRaska/open-bank-oss/issues/11935)) ([ec34f5a](https://github.com/JiRaska/open-bank-oss/commit/ec34f5a6fb6cb37e4170c12d522c32603b3f468b)), closes [#10041](https://github.com/JiRaska/open-bank-oss/issues/10041)

## [0.273.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.272.0...admin-ui-v0.273.0) (2026-10-03)


### Features

* **admin-ui:** publish build-versioned service documentation ([#11585](https://github.com/JiRaska/open-bank-oss/issues/11585)) ([795a703](https://github.com/JiRaska/open-bank-oss/commit/795a703a5ad6cbbe96cc33ac3ef6d99434e30eaf))

## [0.272.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.271.0...admin-ui-v0.272.0) (2026-10-03)


### Features

* **admin-ui:** guided curve-set upload form ([#11704](https://github.com/JiRaska/open-bank-oss/issues/11704)) ([089d5bc](https://github.com/JiRaska/open-bank-oss/commit/089d5bce5a00d674013e4c1a61ab7c5a4794dcd9)), closes [#11107](https://github.com/JiRaska/open-bank-oss/issues/11107)

## [0.271.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.270.1...admin-ui-v0.271.0) (2026-10-03)


### Features

* **risk-engine:** sandbox reference curve sets, CZK IRRBB aggregate, usable IRRBB/forecast pages ([#11719](https://github.com/JiRaska/open-bank-oss/issues/11719)) ([9cfbc7a](https://github.com/JiRaska/open-bank-oss/commit/9cfbc7a882d7de062c165977e239dc09c343c6d9))

## [0.270.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.270.0...admin-ui-v0.270.1) (2026-10-02)


### Bug Fixes

* **risk-engine:** reject a snapshot as-of after the current business date ([#11718](https://github.com/JiRaska/open-bank-oss/issues/11718)) ([a56389b](https://github.com/JiRaska/open-bank-oss/commit/a56389b05fd559348f5717c3a657d6feb1e0ec6c))

## [0.270.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.269.0...admin-ui-v0.270.0) (2026-10-02)


### Features

* **admin-ui:** let risk officers see obligor names ([#11702](https://github.com/JiRaska/open-bank-oss/issues/11702)) ([f33def2](https://github.com/JiRaska/open-bank-oss/commit/f33def290221af3fe33127f1964440585f263eef))
* **admin-ui:** make the treasury deal detail readable for a dealer ([#11711](https://github.com/JiRaska/open-bank-oss/issues/11711)) ([b6efd39](https://github.com/JiRaska/open-bank-oss/commit/b6efd395b570f42a68ca561ecb06440e561d03a0))
* **admin-ui:** readable snapshot instruments for risk officers ([#11700](https://github.com/JiRaska/open-bank-oss/issues/11700)) ([e751e59](https://github.com/JiRaska/open-bank-oss/commit/e751e59b07a525c60f2f7a182b44b0f4c275f7c0)), closes [#11107](https://github.com/JiRaska/open-bank-oss/issues/11107)
* **context:** investigate authority, AML, complaints and incident scope ([#11734](https://github.com/JiRaska/open-bank-oss/issues/11734)) ([ac9d433](https://github.com/JiRaska/open-bank-oss/commit/ac9d4335af112e9154d52340225ffacd89bfb813))
* **lending,risk-engine,admin-ui:** immutable human loan contract number ([#11722](https://github.com/JiRaska/open-bank-oss/issues/11722)) ([f19ab46](https://github.com/JiRaska/open-bank-oss/commit/f19ab4629b01673c29c8d4c1f1f8b01a6db89915))
* **risk-engine,admin-ui:** read liquidity and capital by category, not by raw loan id ([#11716](https://github.com/JiRaska/open-bank-oss/issues/11716)) ([e93fa1d](https://github.com/JiRaska/open-bank-oss/commit/e93fa1dffd2fe045fb638f0236361d2807cb1573))
* **risk-engine:** average minimum-reserve holdings over the maintenance period ([#11546](https://github.com/JiRaska/open-bank-oss/issues/11546)) ([67af0c5](https://github.com/JiRaska/open-bank-oss/commit/67af0c5533ef2ea3c4e1540818e5be2fcb078498))
* **risk-engine:** evaluate declarative risk limits on every snapshot ([#11549](https://github.com/JiRaska/open-bank-oss/issues/11549)) ([c46453f](https://github.com/JiRaska/open-bank-oss/commit/c46453fd72d565e4b9aa8e56d2caba18cb08ca00))
* **treasury:** age nostro reconciliation breaks, alert on aged ones, accept MT940 ([#11673](https://github.com/JiRaska/open-bank-oss/issues/11673)) ([396fff7](https://github.com/JiRaska/open-bank-oss/commit/396fff740047221b2d820d311648344ec590c65c))


### Bug Fixes

* **admin-ui:** make the back-post void page readable for finance ([#11703](https://github.com/JiRaska/open-bank-oss/issues/11703)) ([314f875](https://github.com/JiRaska/open-bank-oss/commit/314f8753c5af7bb8389fb601f54e501b5e3d2380))
* **admin-ui:** score source migrations and render coverage without rerunning tests ([#11757](https://github.com/JiRaska/open-bank-oss/issues/11757)) ([0a4d645](https://github.com/JiRaska/open-bank-oss/commit/0a4d6459dbab9e5eb308742a54766feca3b8dd0b))
* **treasury:** actual vs projected daily position, Prague day, Czech UI ([#11708](https://github.com/JiRaska/open-bank-oss/issues/11708)) ([c5470b8](https://github.com/JiRaska/open-bank-oss/commit/c5470b871282135b61e77a23408f35fdaf3f28d4))

## [0.269.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.268.1...admin-ui-v0.269.0) (2026-09-30)


### Features

* **finrep:** carry the risk snapshot's provenance onto COREP templates ([#11538](https://github.com/JiRaska/open-bank-oss/issues/11538)) ([3961c7d](https://github.com/JiRaska/open-bank-oss/commit/3961c7df54357a43bddc5b9f2b1a1a92e19405ef))
* **treasury:** simulated counterparties quote off the risk engine's curve set ([#11555](https://github.com/JiRaska/open-bank-oss/issues/11555)) ([6933a2b](https://github.com/JiRaska/open-bank-oss/commit/6933a2b9da6ae25cff16ab11c2fe548764fa68b2))


### Bug Fixes

* **admin-ui:** show approval source failure states ([#11564](https://github.com/JiRaska/open-bank-oss/issues/11564)) ([3cfb110](https://github.com/JiRaska/open-bank-oss/commit/3cfb110cda39ffc10807175b7d54034ab63ff47d))


### Security

* **infra:** enforce the image-signature + SBOM policy as a CEL ImageValidatingPolicy ([#11581](https://github.com/JiRaska/open-bank-oss/issues/11581)) ([7b1a0dc](https://github.com/JiRaska/open-bank-oss/commit/7b1a0dce1a479bbb35f4b85ff9af0820652854cf)), closes [#11437](https://github.com/JiRaska/open-bank-oss/issues/11437)

## [0.268.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.268.0...admin-ui-v0.268.1) (2026-09-30)


### Bug Fixes

* **admin-ui:** align treasury and risk workbenches ([#11565](https://github.com/JiRaska/open-bank-oss/issues/11565)) ([0d97c99](https://github.com/JiRaska/open-bank-oss/commit/0d97c9984537340dcb609b32db3680438cb26319))

## [0.268.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.267.0...admin-ui-v0.268.0) (2026-09-30)


### Features

* **admin-ui:** four-eyes console for voiding back-posted loans ([#11537](https://github.com/JiRaska/open-bank-oss/issues/11537)) ([b7a59d2](https://github.com/JiRaska/open-bank-oss/commit/b7a59d216c045001b96cc34d0444940bdfb6cb04)), closes [#11487](https://github.com/JiRaska/open-bank-oss/issues/11487)

## [0.267.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.266.0...admin-ui-v0.267.0) (2026-09-29)


### Features

* **admin-ui:** book FX spot deals ([#11048](https://github.com/JiRaska/open-bank-oss/issues/11048)) ([9688749](https://github.com/JiRaska/open-bank-oss/commit/9688749512b66697efc82913b021e1ee10b05df8))
* **treasury:** let an AI assistant draft deals it can never book ([#11121](https://github.com/JiRaska/open-bank-oss/issues/11121)) ([41a371c](https://github.com/JiRaska/open-bank-oss/commit/41a371c0952a0ff7555839041e192680e429dea2))

## [0.266.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.265.0...admin-ui-v0.266.0) (2026-09-29)


### Features

* **admin-ui:** nostro reconciliation upload and result ([#11077](https://github.com/JiRaska/open-bank-oss/issues/11077)) ([fb76cea](https://github.com/JiRaska/open-bank-oss/commit/fb76cead571b3d592f458592536a9696f68746dc))
* **risk-engine:** forecast the liquidity survival horizon from a snapshot ([#11040](https://github.com/JiRaska/open-bank-oss/issues/11040)) ([44cbf58](https://github.com/JiRaska/open-bank-oss/commit/44cbf58b03a562ad31fd0ae6e1697a80f8c9b6f1))

## [0.265.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.264.1...admin-ui-v0.265.0) (2026-09-29)


### Features

* **admin-ui:** book ČNB lombard borrowings ([#11120](https://github.com/JiRaska/open-bank-oss/issues/11120)) ([9a43293](https://github.com/JiRaska/open-bank-oss/commit/9a432938bfcf383791eb9a96a5111c63b7577546))

## [0.264.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.264.0...admin-ui-v0.264.1) (2026-09-29)


### Bug Fixes

* **admin-ui:** restore trustworthy Test Intelligence evidence ([#10276](https://github.com/JiRaska/open-bank-oss/issues/10276)) ([2c05c91](https://github.com/JiRaska/open-bank-oss/commit/2c05c9161431f3122001c701f24650333ceb4456))

## [0.264.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.263.0...admin-ui-v0.264.0) (2026-09-29)


### Features

* **admin-ui:** show who requested each risk snapshot ([#11054](https://github.com/JiRaska/open-bank-oss/issues/11054)) ([21a6b52](https://github.com/JiRaska/open-bank-oss/commit/21a6b52079368ba5cb60ec590fe7723000961f42))
* **admin-ui:** verify unified approval inbox identity and audit context ([#11400](https://github.com/JiRaska/open-bank-oss/issues/11400)) ([a12d9be](https://github.com/JiRaska/open-bank-oss/commit/a12d9be97efa1af05460899e39d5c3baa0b965b0))

## [0.263.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.262.2...admin-ui-v0.263.0) (2026-09-29)


### Features

* **admin-ui:** minimum reserve requirement page ([#11045](https://github.com/JiRaska/open-bank-oss/issues/11045)) ([2eec3bf](https://github.com/JiRaska/open-bank-oss/commit/2eec3bfcb8a9f5078b2b05f294d6fcc75f8c736b))

## [0.262.2](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.262.1...admin-ui-v0.262.2) (2026-09-29)


### Bug Fixes

* **admin-ui:** secure gate evidence and verify CI dependencies ([#10899](https://github.com/JiRaska/open-bank-oss/issues/10899)) ([0172e3b](https://github.com/JiRaska/open-bank-oss/commit/0172e3bb08b6232a74fd67fab2406ccea8cd3728))

## [0.262.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.262.0...admin-ui-v0.262.1) (2026-09-28)


### Security

* **kafka:** replace abandoned kafka-ui with kafbat fork v1.5.0 ([#11254](https://github.com/JiRaska/open-bank-oss/issues/11254)) ([eda65ac](https://github.com/JiRaska/open-bank-oss/commit/eda65ac12e5980d6d449ee4ebabefb6af49b951d)), closes [#11253](https://github.com/JiRaska/open-bank-oss/issues/11253)

## [0.262.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.261.0...admin-ui-v0.262.0) (2026-09-28)


### Features

* **treasury:** show counterparty limit utilisation ([#11036](https://github.com/JiRaska/open-bank-oss/issues/11036)) ([64c0aeb](https://github.com/JiRaska/open-bank-oss/commit/64c0aeb0c1749445075490f3f5758fb15427b492))

## [0.261.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.260.0...admin-ui-v0.261.0) (2026-09-27)


### Features

* **admin-ui:** list the COREP LCR templates ([#11114](https://github.com/JiRaska/open-bank-oss/issues/11114)) ([30448ec](https://github.com/JiRaska/open-bank-oss/commit/30448ec3ae61f3161b27848688497711919189df)), closes [#10896](https://github.com/JiRaska/open-bank-oss/issues/10896)

## [0.260.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.259.0...admin-ui-v0.260.0) (2026-09-27)


### Features

* **admin-ui:** render COREP C 02.00 with its data gaps ([#11106](https://github.com/JiRaska/open-bank-oss/issues/11106)) ([42c7f37](https://github.com/JiRaska/open-bank-oss/commit/42c7f3702d57c1427ae8e881a527d10ad31d0fe3)), closes [#10896](https://github.com/JiRaska/open-bank-oss/issues/10896)

## [0.259.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.258.0...admin-ui-v0.259.0) (2026-09-27)


### Features

* **admin-ui:** add treasury senior limit-override action ([#11006](https://github.com/JiRaska/open-bank-oss/issues/11006)) ([847a5a1](https://github.com/JiRaska/open-bank-oss/commit/847a5a177eff554db4859c16ce538a6a70990d8b))

## [0.258.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.257.0...admin-ui-v0.258.0) (2026-09-26)


### Features

* **risk-engine:** Pillar 1 credit-risk capital, standardised approach (BCBS d424), with an admin-ui page (ADR-0313 phase 2) ([#10900](https://github.com/JiRaska/open-bank-oss/issues/10900)) ([67ae139](https://github.com/JiRaska/open-bank-oss/commit/67ae1397d549e5000d05dce095ba45658aea458b))

## [0.257.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.256.0...admin-ui-v0.257.0) (2026-09-25)


### Features

* **admin-ui:** treasury section — blotter, new deal, four-eyes approval inbox, limits, daily position (ADR-0315) ([#10877](https://github.com/JiRaska/open-bank-oss/issues/10877)) ([c7de662](https://github.com/JiRaska/open-bank-oss/commit/c7de662d992be3f4f7e1475c8cf11e9406aeb12c))

## [0.256.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.255.0...admin-ui-v0.256.0) (2026-09-25)


### Features

* **risk-engine:** LCR and NSFR on BCBS factors, with an admin-ui page (ADR-0313 phase 1) ([#10860](https://github.com/JiRaska/open-bank-oss/issues/10860)) ([6998a83](https://github.com/JiRaska/open-bank-oss/commit/6998a831635be984d661da2cb89f4aa9c5f469dd))

## [0.255.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.254.0...admin-ui-v0.255.0) (2026-09-25)


### Features

* **risk-engine:** IRRBB — repricing gap, supervisory shocks, ΔEVE/ΔNII, with an admin-ui page (ADR-0313 phase 1) ([#10853](https://github.com/JiRaska/open-bank-oss/issues/10853)) ([5f5518f](https://github.com/JiRaska/open-bank-oss/commit/5f5518faefaf99fc041a06a0aed5c807b512bf64))

## [0.254.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.253.0...admin-ui-v0.254.0) (2026-09-25)


### Features

* **admin-ui:** balance sheet & risk workspace, with the four-eyes ledger backfill ([#10618](https://github.com/JiRaska/open-bank-oss/issues/10618)) ([#10842](https://github.com/JiRaska/open-bank-oss/issues/10842)) ([5499e3a](https://github.com/JiRaska/open-bank-oss/commit/5499e3a11cd22f7b0c0e00b987b7622c935ffb7f))

## [0.253.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.252.1...admin-ui-v0.253.0) (2026-09-25)


### Features

* **admin-ui:** explain and expose every CI quality gate ([#10828](https://github.com/JiRaska/open-bank-oss/issues/10828)) ([8c46ca2](https://github.com/JiRaska/open-bank-oss/commit/8c46ca2828271e0e1646cde891f60f9c992661ef))

## [0.252.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.252.0...admin-ui-v0.252.1) (2026-09-24)


### Bug Fixes

* **admin-ui:** distinguish enforced SDLC controls from policy goals ([#10800](https://github.com/JiRaska/open-bank-oss/issues/10800)) ([a71a92c](https://github.com/JiRaska/open-bank-oss/commit/a71a92c2ed5c5008973a5ab03ebd858417b25bd3))

## [0.252.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.251.1...admin-ui-v0.252.0) (2026-09-24)


### Features

* **admin-ui:** explain SDLC and quality gates ([#10790](https://github.com/JiRaska/open-bank-oss/issues/10790)) ([a7810fa](https://github.com/JiRaska/open-bank-oss/commit/a7810fa74ff124c35971e3d301ea4046aa674cc3))

## [0.251.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.251.0...admin-ui-v0.251.1) (2026-09-24)


### Bug Fixes

* **admin-ui:** retain Test Intelligence runtime evidence ([a53e86b](https://github.com/JiRaska/open-bank-oss/commit/a53e86baa8c4496508e97994af6dcbe791c159ab)), closes [#6613](https://github.com/JiRaska/open-bank-oss/issues/6613)

## [0.251.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.250.0...admin-ui-v0.251.0) (2026-09-23)


### Features

* **case-coordinator:** P3 swarm guardrails ([#10662](https://github.com/JiRaska/open-bank-oss/issues/10662)) ([a386d82](https://github.com/JiRaska/open-bank-oss/commit/a386d82a79abadce9fa7ffd8a73b1d95fd5fc8e7))

## [0.250.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.249.0...admin-ui-v0.250.0) (2026-09-22)


### Features

* **case-coordinator:** cancel cases on kill-switch halt ([#10572](https://github.com/JiRaska/open-bank-oss/issues/10572)) ([f8bff32](https://github.com/JiRaska/open-bank-oss/commit/f8bff32da82390aca2ac6605286fa1deaf1188f4))

## [0.249.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.248.2...admin-ui-v0.249.0) (2026-09-22)


### Features

* **case-coordinator:** start the governed RCA shadow pilot ([#10570](https://github.com/JiRaska/open-bank-oss/issues/10570)) ([e673381](https://github.com/JiRaska/open-bank-oss/commit/e673381d76b64d6968d0973046f45edc9671b96e))

## [0.248.2](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.248.1...admin-ui-v0.248.2) (2026-09-22)


### Bug Fixes

* **admin-ui:** count only on-book loans as active and label originated principal honestly ([#10562](https://github.com/JiRaska/open-bank-oss/issues/10562)) ([cbababa](https://github.com/JiRaska/open-bank-oss/commit/cbababa897c5754bd3c170250c5b0ba42570e69f)), closes [#10561](https://github.com/JiRaska/open-bank-oss/issues/10561)
* **admin-ui:** render lending currency codes and sum the whole-book principal ([#10559](https://github.com/JiRaska/open-bank-oss/issues/10559)) ([2a54e83](https://github.com/JiRaska/open-bank-oss/commit/2a54e83cb26c7c805a9dfa0f35abf398461b4c84)), closes [#10558](https://github.com/JiRaska/open-bank-oss/issues/10558)

## [0.248.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.248.0...admin-ui-v0.248.1) (2026-09-17)


### Bug Fixes

* **admin-ui:** harden operator evidence, contrast and table access ([#10205](https://github.com/JiRaska/open-bank-oss/issues/10205)) ([3b981fe](https://github.com/JiRaska/open-bank-oss/commit/3b981fe2d87cc128b87412198cf5cc196fa0edc1))

## [0.248.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.247.2...admin-ui-v0.248.0) (2026-09-17)


### Features

* **admin-ui:** advance incident and complaint context investigations ([#10194](https://github.com/JiRaska/open-bank-oss/issues/10194)) ([34614d0](https://github.com/JiRaska/open-bank-oss/commit/34614d08ebeaa92b9caa20cf1c7c0c4df12a6b85))

## [0.247.2](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.247.1...admin-ui-v0.247.2) (2026-09-17)


### Bug Fixes

* **admin-ui:** harden and accelerate operator workflows ([#10138](https://github.com/JiRaska/open-bank-oss/issues/10138)) ([2828fa1](https://github.com/JiRaska/open-bank-oss/commit/2828fa10ffdee9d5bd5d7916951c5b52f4301360))

## [0.247.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.247.0...admin-ui-v0.247.1) (2026-09-16)


### Bug Fixes

* **admin-ui:** upgrade Mermaid with patched parser dependencies ([#10045](https://github.com/JiRaska/open-bank-oss/issues/10045)) ([4c041a1](https://github.com/JiRaska/open-bank-oss/commit/4c041a1a8d4ca138fa851748899a1252c1d92bdf))

## [0.247.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.246.1...admin-ui-v0.247.0) (2026-09-16)


### Features

* **admin-ui:** transform context graph into investigation field ([#10095](https://github.com/JiRaska/open-bank-oss/issues/10095)) ([37f82a1](https://github.com/JiRaska/open-bank-oss/commit/37f82a140f232f6e96daa97454c4cac2dcdae50b))


### Bug Fixes

* **lending:** preserve credit risk evidence and reconcile allowances ([#9466](https://github.com/JiRaska/open-bank-oss/issues/9466)) ([1f8b96c](https://github.com/JiRaska/open-bank-oss/commit/1f8b96c7d7f00c3900392dd080b1c9d34e886179)), closes [#9464](https://github.com/JiRaska/open-bank-oss/issues/9464)

## [0.246.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.246.0...admin-ui-v0.246.1) (2026-09-14)


### Bug Fixes

* **admin-ui:** populate customer graph from domain owners ([#10081](https://github.com/JiRaska/open-bank-oss/issues/10081)) ([81e8c12](https://github.com/JiRaska/open-bank-oss/commit/81e8c12712d631f952e623b3a601e22a7a25a7fe))
* **admin-ui:** resolve card feed in payments namespace ([#10084](https://github.com/JiRaska/open-bank-oss/issues/10084)) ([0933f6e](https://github.com/JiRaska/open-bank-oss/commit/0933f6eeea003b15dd51502eeda3b8960fe0ab03))

## [0.246.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.245.0...admin-ui-v0.246.0) (2026-09-14)


### Features

* **context:** deliver controlled P0/P1 banking context investigations ([#9959](https://github.com/JiRaska/open-bank-oss/issues/9959)) ([9f9a84e](https://github.com/JiRaska/open-bank-oss/commit/9f9a84ee09e3570b08d22e3eaabc8a2179ea45e4))

## [0.245.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.244.0...admin-ui-v0.245.0) (2026-09-14)


### Features

* **admin-ui:** redesign loyalty workspace for marketing ([#10053](https://github.com/JiRaska/open-bank-oss/issues/10053)) ([4f44883](https://github.com/JiRaska/open-bank-oss/commit/4f44883c0240e5630cbdc80bee422385fcf3a1db))

## [0.244.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.243.3...admin-ui-v0.244.0) (2026-09-13)


### Features

* **admin-ui:** surface operational evidence ([#9988](https://github.com/JiRaska/open-bank-oss/issues/9988)) ([a3c4ed0](https://github.com/JiRaska/open-bank-oss/commit/a3c4ed08242c1c1d442c4351742c6fa606e0f4b3))

## [0.243.3](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.243.2...admin-ui-v0.243.3) (2026-09-13)


### Bug Fixes

* **infra:** verify image signature and SBOM in one Kyverno entry, for one verdict ([#9950](https://github.com/JiRaska/open-bank-oss/issues/9950)) ([ed77bae](https://github.com/JiRaska/open-bank-oss/commit/ed77baea9eab65b662a2a0e461bbd2e5e345fb1a))

## [0.243.2](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.243.1...admin-ui-v0.243.2) (2026-09-13)


### Bug Fixes

* **admin-ui:** remove dead bindings and preserve theme contrast ([#9972](https://github.com/JiRaska/open-bank-oss/issues/9972)) ([25c544d](https://github.com/JiRaska/open-bank-oss/commit/25c544dbe9ec74bba94672a1e18d9afec282876e))

## [0.243.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.243.0...admin-ui-v0.243.1) (2026-09-13)


### Bug Fixes

* **admin-ui:** review notification decisions ([#9352](https://github.com/JiRaska/open-bank-oss/issues/9352)) ([0f241ae](https://github.com/JiRaska/open-bank-oss/commit/0f241aefb66eca1a85ef3f299829270bd81e18f7))
* **admin-ui:** stage governance registries in image builds ([#9969](https://github.com/JiRaska/open-bank-oss/issues/9969)) ([9b36367](https://github.com/JiRaska/open-bank-oss/commit/9b363672f5e8c6624b4773a45066634d494b5b5a))

## [0.243.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.242.0...admin-ui-v0.243.0) (2026-09-13)


### Features

* **admin-ui:** Card Center — the capability matrix screen (ADR-0283 phase 3) ([#8842](https://github.com/JiRaska/open-bank-oss/issues/8842)) ([0362988](https://github.com/JiRaska/open-bank-oss/commit/0362988c7aecadedb6aa29ddcd9eeef596e9bcd7))
* **admin-ui:** render rollout-attested browser evidence distinctly from CI evidence ([#9917](https://github.com/JiRaska/open-bank-oss/issues/9917)) ([c7752a4](https://github.com/JiRaska/open-bank-oss/commit/c7752a43615a41cf694358682dc9434e5d32d99d)), closes [#7451](https://github.com/JiRaska/open-bank-oss/issues/7451)


### Bug Fixes

* **admin-ui:** keep embedded insights populated ([#9954](https://github.com/JiRaska/open-bank-oss/issues/9954)) ([79f84cd](https://github.com/JiRaska/open-bank-oss/commit/79f84cda1a35d501b349f160771b3b7e60fdf489))
* **admin-ui:** keep operational insights live ([#9962](https://github.com/JiRaska/open-bank-oss/issues/9962)) ([865829f](https://github.com/JiRaska/open-bank-oss/commit/865829fc7f19929bc6bfd4f1adc966f9f9f86c5b))


### Security

* point every security.txt at the public disclosure policy, and check it stays there ([#9922](https://github.com/JiRaska/open-bank-oss/issues/9922)) ([9804804](https://github.com/JiRaska/open-bank-oss/commit/9804804309fd22c2c9c4a5e8d45c76b684f05037)), closes [#9880](https://github.com/JiRaska/open-bank-oss/issues/9880)

## [0.242.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.241.0...admin-ui-v0.242.0) (2026-09-13)


### Features

* **admin-ui:** add contextual operational insights ([#9500](https://github.com/JiRaska/open-bank-oss/issues/9500)) ([4cfcac2](https://github.com/JiRaska/open-bank-oss/commit/4cfcac26f849886abc8b3b11f3d52efaa7914166))
* **admin-ui:** add explanatory empty states ([#9278](https://github.com/JiRaska/open-bank-oss/issues/9278)) ([588a51e](https://github.com/JiRaska/open-bank-oss/commit/588a51e39f763efed8f407dcef7ad953a0a972c5))
* **admin-ui:** add the financial and managerial reporting packs ([#9828](https://github.com/JiRaska/open-bank-oss/issues/9828)) ([1aa6a16](https://github.com/JiRaska/open-bank-oss/commit/1aa6a1631e6144a95539418c7b77d0227b6b13e4)), closes [#8976](https://github.com/JiRaska/open-bank-oss/issues/8976)
* **admin-ui:** ADR-0285 D4 golden-set editor panel (CRUD only) ([#9634](https://github.com/JiRaska/open-bank-oss/issues/9634)) ([c0f0a85](https://github.com/JiRaska/open-bank-oss/commit/c0f0a854d11a19425bd765d65e8a4826a29a2ae1))
* **admin-ui:** ADR-0285 D6/D7 style editor + checker workbench ([#9173](https://github.com/JiRaska/open-bank-oss/issues/9173)) ([cee22bc](https://github.com/JiRaska/open-bank-oss/commit/cee22bcb2301725ef47375dae721d5f109e60660))
* **admin-ui:** business onboarding console — confirm how a company is represented ([#9717](https://github.com/JiRaska/open-bank-oss/issues/9717)) ([0474f0d](https://github.com/JiRaska/open-bank-oss/commit/0474f0dd13517a441d13622c3b1aee551659522f))
* **admin-ui:** explain fee waiver eligibility ([#9378](https://github.com/JiRaska/open-bank-oss/issues/9378)) ([879c421](https://github.com/JiRaska/open-bank-oss/commit/879c421783ed0d1326c32141883046b4a688ea97))
* **admin-ui:** modernize DORA incident triage ([#9527](https://github.com/JiRaska/open-bank-oss/issues/9527)) ([d9897c8](https://github.com/JiRaska/open-bank-oss/commit/d9897c8bf3148efe0c763acda938322c71d17bb3))
* **admin-ui:** unify accessible detail drawers ([#9326](https://github.com/JiRaska/open-bank-oss/issues/9326)) ([435c052](https://github.com/JiRaska/open-bank-oss/commit/435c0527cead40a803d5ae12cd6680973e736821))
* **admin-ui:** unify accessible tabs ([#9287](https://github.com/JiRaska/open-bank-oss/issues/9287)) ([5186e0a](https://github.com/JiRaska/open-bank-oss/commit/5186e0a585af8be2b0dd1a7a15c1ef65c737a99c))
* **admin-ui:** unify bounded result pagination ([#9308](https://github.com/JiRaska/open-bank-oss/issues/9308)) ([3f1fa0a](https://github.com/JiRaska/open-bank-oss/commit/3f1fa0a97a935e7a6d63c354e0d2aca4bdcfef8f))
* **admin-ui:** unify operator loading states ([#9284](https://github.com/JiRaska/open-bank-oss/issues/9284)) ([2993f19](https://github.com/JiRaska/open-bank-oss/commit/2993f19869c81b01b72fb44145c50e9f46afe40f))
* **copilot:** ADR-0285 D5 published-style client (infra only, not wired) ([#9729](https://github.com/JiRaska/open-bank-oss/issues/9729)) ([cbdee07](https://github.com/JiRaska/open-bank-oss/commit/cbdee0763a5b6c355bba94b97bcb583fbfdf1b63))
* **governance:** card dispute evidence agent charter (ADR-0283 phase 4) ([#8873](https://github.com/JiRaska/open-bank-oss/issues/8873)) ([a262184](https://github.com/JiRaska/open-bank-oss/commit/a26218483e6514a5b81f0e91f3f6a8f7325a7953))
* **governance:** card scheme release-bulletin agent charter (ADR-0283 phase 4) ([#8843](https://github.com/JiRaska/open-bank-oss/issues/8843)) ([960641f](https://github.com/JiRaska/open-bank-oss/commit/960641f021a643a3cda198b10dd14b0540eeff13))
* **referral:** re-land the published MGM programme catalogue ([#9866](https://github.com/JiRaska/open-bank-oss/issues/9866)) ([905d653](https://github.com/JiRaska/open-bank-oss/commit/905d65319a182b689192b6ce1907885195258065))
* **sanctions:** answer 202 on refresh-all and defer imports to the scheduler ([#9184](https://github.com/JiRaska/open-bank-oss/issues/9184)) ([056d5e7](https://github.com/JiRaska/open-bank-oss/commit/056d5e774a16702e590030c6d6b74295b9920c15))
* **transaction:** say what a merchant coordinate can actually answer ([#9115](https://github.com/JiRaska/open-bank-oss/issues/9115)) ([6c01167](https://github.com/JiRaska/open-bank-oss/commit/6c01167cbd64ec75c77738457cecd667f2840a0b))


### Bug Fixes

* **admin-ui:** accept UUIDv7 in the ICT incident parser ([#9819](https://github.com/JiRaska/open-bank-oss/issues/9819)) ([baf65b6](https://github.com/JiRaska/open-bank-oss/commit/baf65b6b726025ada85f1b1b633de10f1fc810da)), closes [#9782](https://github.com/JiRaska/open-bank-oss/issues/9782)
* **admin-ui:** accept UUIDv7 in the six strict evidence parsers ([#9782](https://github.com/JiRaska/open-bank-oss/issues/9782)) ([6b67423](https://github.com/JiRaska/open-bank-oss/commit/6b67423888f3f7c07a73eeef4b3df49c03bf6fa3)), closes [#9738](https://github.com/JiRaska/open-bank-oss/issues/9738)
* **admin-ui:** align AML case evidence ([#9381](https://github.com/JiRaska/open-bank-oss/issues/9381)) ([ef167d0](https://github.com/JiRaska/open-bank-oss/commit/ef167d0faee389dc44161e4858594077fe1e5afa))
* **admin-ui:** align clearing batch evidence ([#9376](https://github.com/JiRaska/open-bank-oss/issues/9376)) ([cbcdbf8](https://github.com/JiRaska/open-bank-oss/commit/cbcdbf8814614c74b7bffa07bdcae68cc67cbf7d))
* **admin-ui:** align dispute portfolio contract ([#9364](https://github.com/JiRaska/open-bank-oss/issues/9364)) ([4008881](https://github.com/JiRaska/open-bank-oss/commit/4008881eabe17b230861e0aa452043488e9a77a7))
* **admin-ui:** align standing order contract ([#9373](https://github.com/JiRaska/open-bank-oss/issues/9373)) ([46df089](https://github.com/JiRaska/open-bank-oss/commit/46df089f63e0f05740e810c2edc9cdd836857e64)), closes [#9372](https://github.com/JiRaska/open-bank-oss/issues/9372)
* **admin-ui:** align SWIFT lifecycle evidence ([#9422](https://github.com/JiRaska/open-bank-oss/issues/9422)) ([cd67fcc](https://github.com/JiRaska/open-bank-oss/commit/cd67fcccead0326743afbc1e96e06533174d5d8d))
* **admin-ui:** announce screen recovery state ([#9351](https://github.com/JiRaska/open-bank-oss/issues/9351)) ([17b5b0b](https://github.com/JiRaska/open-bank-oss/commit/17b5b0b7146d4933d2664041c82945364b715185))
* **admin-ui:** bind account detail evidence ([#9563](https://github.com/JiRaska/open-bank-oss/issues/9563)) ([642d93c](https://github.com/JiRaska/open-bank-oss/commit/642d93c4d8655c2d66e6f0ae186c697e66b88f49))
* **admin-ui:** bring hardcoded badge and toggle colours to AA ([#9870](https://github.com/JiRaska/open-bank-oss/issues/9870)) ([9f39ada](https://github.com/JiRaska/open-bank-oss/commit/9f39adaa0d51c8b0a2922f6c5b77e6384bcc7849)), closes [#9749](https://github.com/JiRaska/open-bank-oss/issues/9749)
* **admin-ui:** clarify payment verification states ([#9503](https://github.com/JiRaska/open-bank-oss/issues/9503)) ([dd4bbb9](https://github.com/JiRaska/open-bank-oss/commit/dd4bbb98546f0d7d3de5ad8973a200627751e058))
* **admin-ui:** clarify regulatory evidence states ([#9501](https://github.com/JiRaska/open-bank-oss/issues/9501)) ([48ce61d](https://github.com/JiRaska/open-bank-oss/commit/48ce61d237b9f08764266213d73beb16f4447182))
* **admin-ui:** clarify security scanner risk states ([#9506](https://github.com/JiRaska/open-bank-oss/issues/9506)) ([e0e2ecd](https://github.com/JiRaska/open-bank-oss/commit/e0e2ecd568ba610eaa24777e3de46bb1b21f191f))
* **admin-ui:** clarify serverless tier disclosure ([#9348](https://github.com/JiRaska/open-bank-oss/issues/9348)) ([a2bac70](https://github.com/JiRaska/open-bank-oss/commit/a2bac7048e6a43142b59a9c8c555a99fc9721999))
* **admin-ui:** contain compliance review focus ([#9331](https://github.com/JiRaska/open-bank-oss/issues/9331)) ([5cfcd3e](https://github.com/JiRaska/open-bank-oss/commit/5cfcd3e2c3ba4a92a9c2770aa798d2a0473f2f83))
* **admin-ui:** contain payment review focus ([#9330](https://github.com/JiRaska/open-bank-oss/issues/9330)) ([daa6c28](https://github.com/JiRaska/open-bank-oss/commit/daa6c2801dc05214662ba47157b7819a696917c9))
* **admin-ui:** contain template editor focus ([#9327](https://github.com/JiRaska/open-bank-oss/issues/9327)) ([e2f5cc5](https://github.com/JiRaska/open-bank-oss/commit/e2f5cc596222aeb950596774dba544dd7b8e339b))
* **admin-ui:** darken --text-tertiary so it clears AA on every light background ([#9788](https://github.com/JiRaska/open-bank-oss/issues/9788)) ([c8f2082](https://github.com/JiRaska/open-bank-oss/commit/c8f2082129928158a0f47aaa3452085d02c2c632)), closes [#9749](https://github.com/JiRaska/open-bank-oss/issues/9749) [#9736](https://github.com/JiRaska/open-bank-oss/issues/9736)
* **admin-ui:** distinguish agent failure states ([#9629](https://github.com/JiRaska/open-bank-oss/issues/9629)) ([59b738b](https://github.com/JiRaska/open-bank-oss/commit/59b738bea92f0d2c82a548600aae07aa49b5eb0a))
* **admin-ui:** distinguish corporate mandate delivery ([#9282](https://github.com/JiRaska/open-bank-oss/issues/9282)) ([f37b674](https://github.com/JiRaska/open-bank-oss/commit/f37b674345789885f784c473ec6d87224201ea0a))
* **admin-ui:** explain audit evidence provenance ([#9371](https://github.com/JiRaska/open-bank-oss/issues/9371)) ([51f6307](https://github.com/JiRaska/open-bank-oss/commit/51f630709d76ee51ef72d24fc3cd6803f74536d9)), closes [#9370](https://github.com/JiRaska/open-bank-oss/issues/9370)
* **admin-ui:** expose complete payment evidence ([#9456](https://github.com/JiRaska/open-bank-oss/issues/9456)) ([7112709](https://github.com/JiRaska/open-bank-oss/commit/7112709f2ce90879d585e57a65c481ad3ab469b4))
* **admin-ui:** expose Service Map evidence health ([#9472](https://github.com/JiRaska/open-bank-oss/issues/9472)) ([aba58f9](https://github.com/JiRaska/open-bank-oss/commit/aba58f9884145a32b4d8aa2fc2ae0acf052b2756))
* **admin-ui:** fix impure sanctions list-scope state updater ([#9751](https://github.com/JiRaska/open-bank-oss/issues/9751)) ([44a441b](https://github.com/JiRaska/open-bank-oss/commit/44a441ba254c3dae4ae7976eb9e633e94e032ef0)), closes [#9736](https://github.com/JiRaska/open-bank-oss/issues/9736)
* **admin-ui:** follow account search cursors ([#9369](https://github.com/JiRaska/open-bank-oss/issues/9369)) ([c6de0b5](https://github.com/JiRaska/open-bank-oss/commit/c6de0b591aca4008ee97f46cb5dd2564a14c1963)), closes [#9368](https://github.com/JiRaska/open-bank-oss/issues/9368)
* **admin-ui:** guide audience draft recovery ([#9229](https://github.com/JiRaska/open-bank-oss/issues/9229)) ([3326046](https://github.com/JiRaska/open-bank-oss/commit/3326046e43aab064b773f04e9f7df02e43774c9c))
* **admin-ui:** hide Grafana chrome in reporting embed ([#9386](https://github.com/JiRaska/open-bank-oss/issues/9386)) ([4e9a374](https://github.com/JiRaska/open-bank-oss/commit/4e9a3740857671f2684e555975b7e04a250d4d9c))
* **admin-ui:** hydrate Playwright under development CSP ([#9577](https://github.com/JiRaska/open-bank-oss/issues/9577)) ([00da7d9](https://github.com/JiRaska/open-bank-oss/commit/00da7d9aa4a52da944a7459e59451d3db0e9e805))
* **admin-ui:** integrate warehouse reports with period-aware charts ([#9249](https://github.com/JiRaska/open-bank-oss/issues/9249)) ([e9cec97](https://github.com/JiRaska/open-bank-oss/commit/e9cec97228cabe68890b5b3364cd9b6410e419cf))
* **admin-ui:** keep interest summaries currency-safe ([#9383](https://github.com/JiRaska/open-bank-oss/issues/9383)) ([c125665](https://github.com/JiRaska/open-bank-oss/commit/c125665a768392c12afb66c7730ee1040a892e82))
* **admin-ui:** keep onboarding evidence current ([#9473](https://github.com/JiRaska/open-bank-oss/issues/9473)) ([9c00826](https://github.com/JiRaska/open-bank-oss/commit/9c008267d4ed78b6f5ff5ddebfac3a53250930cf))
* **admin-ui:** let the docs/api security-scanner card find its catalog data ([#8974](https://github.com/JiRaska/open-bank-oss/issues/8974)) ([3fdcaa2](https://github.com/JiRaska/open-bank-oss/commit/3fdcaa2ae3ef4eb612c9c2fc176c80469cb3633c)), closes [#8407](https://github.com/JiRaska/open-bank-oss/issues/8407)
* **admin-ui:** lift the selected sanctions row's metadata off the AA floor ([#9765](https://github.com/JiRaska/open-bank-oss/issues/9765)) ([e81574b](https://github.com/JiRaska/open-bank-oss/commit/e81574bac8078c1e7988e2cb6ca1365b7cba84c9))
* **admin-ui:** localize test intelligence evidence ([#9258](https://github.com/JiRaska/open-bank-oss/issues/9258)) ([4c5afa9](https://github.com/JiRaska/open-bank-oss/commit/4c5afa9fc66b1077f6064661e2683fa6399a8e45)), closes [#9256](https://github.com/JiRaska/open-bank-oss/issues/9256)
* **admin-ui:** make campaign lifecycle dialog focus-safe ([#9153](https://github.com/JiRaska/open-bank-oss/issues/9153)) ([be4ced4](https://github.com/JiRaska/open-bank-oss/commit/be4ced46486336fcc0e12bbfc211e4856cb8eaac)), closes [#9152](https://github.com/JiRaska/open-bank-oss/issues/9152)
* **admin-ui:** make catalog editor focus safe ([#9175](https://github.com/JiRaska/open-bank-oss/issues/9175)) ([91416f5](https://github.com/JiRaska/open-bank-oss/commit/91416f58fb9b32caf341924172f56c7c0364807a))
* **admin-ui:** make compliance pack review focus-safe ([#9194](https://github.com/JiRaska/open-bank-oss/issues/9194)) ([7d8a0a5](https://github.com/JiRaska/open-bank-oss/commit/7d8a0a5ea6a35a3c4a4382eb212e6fc4e31a0ea3))
* **admin-ui:** make FinOps colours theme aware ([#9480](https://github.com/JiRaska/open-bank-oss/issues/9480)) ([8ea371a](https://github.com/JiRaska/open-bank-oss/commit/8ea371afe0f7ffff6c4cd607bdba722d2ab85d6f)), closes [#9479](https://github.com/JiRaska/open-bank-oss/issues/9479) [#7654](https://github.com/JiRaska/open-bank-oss/issues/7654)
* **admin-ui:** make infrastructure topology theme adaptive ([#9627](https://github.com/JiRaska/open-bank-oss/issues/9627)) ([dd46194](https://github.com/JiRaska/open-bank-oss/commit/dd46194e92771f226e8d4e2f2b63839094fae2f8))
* **admin-ui:** make month-end close dialog focus-safe ([#9170](https://github.com/JiRaska/open-bank-oss/issues/9170)) ([5c963c9](https://github.com/JiRaska/open-bank-oss/commit/5c963c9ac7ccefa3ce9f3493d54e622ce0e525ee)), closes [#9169](https://github.com/JiRaska/open-bank-oss/issues/9169)
* **admin-ui:** make payment review focus-safe ([#9209](https://github.com/JiRaska/open-bank-oss/issues/9209)) ([723426e](https://github.com/JiRaska/open-bank-oss/commit/723426ebbc4dc39deac867319ffdeb24ffcce3be))
* **admin-ui:** make transaction evidence truthful ([#9410](https://github.com/JiRaska/open-bank-oss/issues/9410)) ([94bf83b](https://github.com/JiRaska/open-bank-oss/commit/94bf83b1787aac712523df9000efcbcf15d6cf75))
* **admin-ui:** make upgrade feedback actionable ([#9350](https://github.com/JiRaska/open-bank-oss/issues/9350)) ([b7d9eb1](https://github.com/JiRaska/open-bank-oss/commit/b7d9eb1b479b4bff5368ab06c5fea2276dac3e7e))
* **admin-ui:** modernize approval decision states ([#9494](https://github.com/JiRaska/open-bank-oss/issues/9494)) ([ee8b27a](https://github.com/JiRaska/open-bank-oss/commit/ee8b27a3a1a2d6a7442c5b14e3d5201e0aff9b58))
* **admin-ui:** modernize command palette dialog ([#9181](https://github.com/JiRaska/open-bank-oss/issues/9181)) ([8353e93](https://github.com/JiRaska/open-bank-oss/commit/8353e9317296b5be7bcfaeecc3d3712bf83338d2))
* **admin-ui:** modernize IAOps governance states ([#9498](https://github.com/JiRaska/open-bank-oss/issues/9498)) ([836eadd](https://github.com/JiRaska/open-bank-oss/commit/836eadd1ca636b189bd0b42987282104977ef1dd))
* **admin-ui:** modernize remediation review dialog ([#9183](https://github.com/JiRaska/open-bank-oss/issues/9183)) ([bdbd0ec](https://github.com/JiRaska/open-bank-oss/commit/bdbd0ecb889ac5d364f54f860600bdd2b7ff92bc))
* **admin-ui:** modernize sanctions approval dialog ([#9222](https://github.com/JiRaska/open-bank-oss/issues/9222)) ([b83adc4](https://github.com/JiRaska/open-bank-oss/commit/b83adc4c082a4887eca78e82b95f1c002e36738a))
* **admin-ui:** modernize sanctions list review dialog ([#9213](https://github.com/JiRaska/open-bank-oss/issues/9213)) ([f4751db](https://github.com/JiRaska/open-bank-oss/commit/f4751db54149699dac04413f90ae08c6a6b51d9f))
* **admin-ui:** modernize Temporal lifecycle semantics ([#9492](https://github.com/JiRaska/open-bank-oss/issues/9492)) ([cbc70dd](https://github.com/JiRaska/open-bank-oss/commit/cbc70ddadf597643c68335f82734edf351183130))
* **admin-ui:** own lending evidence loads ([#9561](https://github.com/JiRaska/open-bank-oss/issues/9561)) ([d6e5b29](https://github.com/JiRaska/open-bank-oss/commit/d6e5b293993f384cbc34f105e64fb75a0134ab21)), closes [#9560](https://github.com/JiRaska/open-bank-oss/issues/9560)
* **admin-ui:** paginate complete party list ([#9453](https://github.com/JiRaska/open-bank-oss/issues/9453)) ([2e5c0cb](https://github.com/JiRaska/open-bank-oss/commit/2e5c0cb513de4646e7bce6c541adb965447bb550))
* **admin-ui:** paginate the full merchant catalogue (re-land [#9425](https://github.com/JiRaska/open-bank-oss/issues/9425)) ([#9780](https://github.com/JiRaska/open-bank-oss/issues/9780)) ([2d81596](https://github.com/JiRaska/open-bank-oss/commit/2d81596a31d1dea7d450b3ac9d23e0c85e9736f5))
* **admin-ui:** preserve approval queue evidence ([#9462](https://github.com/JiRaska/open-bank-oss/issues/9462)) ([c6f3a48](https://github.com/JiRaska/open-bank-oss/commit/c6f3a4846d653f6abefea2c49dbb98b99d1b7d79))
* **admin-ui:** preserve dashboard health evidence ([#9547](https://github.com/JiRaska/open-bank-oss/issues/9547)) ([79cca91](https://github.com/JiRaska/open-bank-oss/commit/79cca91d783563c43117cb52ae4606ffa964dadb))
* **admin-ui:** preserve data lineage evidence ([#9469](https://github.com/JiRaska/open-bank-oss/issues/9469)) ([28214d7](https://github.com/JiRaska/open-bank-oss/commit/28214d7be81cbc491250a7ac31dfa644fa697274))
* **admin-ui:** preserve infrastructure snapshot ([#9437](https://github.com/JiRaska/open-bank-oss/issues/9437)) ([bbe7b5a](https://github.com/JiRaska/open-bank-oss/commit/bbe7b5a63fad8b121f81c2b6a6f4ca2a0f52f9a7))
* **admin-ui:** preserve inventory evidence ([#9459](https://github.com/JiRaska/open-bank-oss/issues/9459)) ([746c768](https://github.com/JiRaska/open-bank-oss/commit/746c7682b83ecc6a61e531c1c5a10c792ca057fe))
* **admin-ui:** preserve onboarding analytics evidence ([#9549](https://github.com/JiRaska/open-bank-oss/issues/9549)) ([dfe32e8](https://github.com/JiRaska/open-bank-oss/commit/dfe32e820c72f51635fd9278d07f986c60a744a0))
* **admin-ui:** preserve trustworthy DORA incident evidence ([#9538](https://github.com/JiRaska/open-bank-oss/issues/9538)) ([4f7aa2f](https://github.com/JiRaska/open-bank-oss/commit/4f7aa2f46fb1b36f70bee13ea7132122f1b89547))
* **admin-ui:** preserve trustworthy security posture evidence ([#9541](https://github.com/JiRaska/open-bank-oss/issues/9541)) ([e6382b9](https://github.com/JiRaska/open-bank-oss/commit/e6382b973b6af0401af5d0c871cd712a0fecd7ac))
* **admin-ui:** protect document template drafts ([#9187](https://github.com/JiRaska/open-bank-oss/issues/9187)) ([ac859d2](https://github.com/JiRaska/open-bank-oss/commit/ac859d21bfc0c59e147f6728f70133c57cd47613))
* **admin-ui:** qualify portfolio counts ([#9732](https://github.com/JiRaska/open-bank-oss/issues/9732)) ([75946f9](https://github.com/JiRaska/open-bank-oss/commit/75946f91b7f61811adbbe5f1293e8b9580cfeade)), closes [#9433](https://github.com/JiRaska/open-bank-oss/issues/9433) [#9713](https://github.com/JiRaska/open-bank-oss/issues/9713)
* **admin-ui:** remove duplicate FX trend ([#9236](https://github.com/JiRaska/open-bank-oss/issues/9236)) ([708d8b0](https://github.com/JiRaska/open-bank-oss/commit/708d8b0cbb2623c35a7a801f356b211b762de8e8))
* **admin-ui:** report PID list availability ([#9447](https://github.com/JiRaska/open-bank-oss/issues/9447)) ([f6f8c28](https://github.com/JiRaska/open-bank-oss/commit/f6f8c28aaca6baf85ceeb923a7f3275e13bddb48))
* **admin-ui:** request the service-supported audit evidence window ([#9791](https://github.com/JiRaska/open-bank-oss/issues/9791)) ([22dee21](https://github.com/JiRaska/open-bank-oss/commit/22dee215606fbd0742beb0c9edb55f24c416c014))
* **admin-ui:** restore merchant removal focus ([#9477](https://github.com/JiRaska/open-bank-oss/issues/9477)) ([596be4b](https://github.com/JiRaska/open-bank-oss/commit/596be4b54f30bb024eabef9b5d060a32e60ecc7b)), closes [#9476](https://github.com/JiRaska/open-bank-oss/issues/9476)
* **admin-ui:** retain authz mutation evidence ([#9245](https://github.com/JiRaska/open-bank-oss/issues/9245)) ([bd6becd](https://github.com/JiRaska/open-bank-oss/commit/bd6becdb5d888a163ba412e0d419652d05c125f2))
* **admin-ui:** retain test agent evidence ([#9248](https://github.com/JiRaska/open-bank-oss/issues/9248)) ([ae0a76f](https://github.com/JiRaska/open-bank-oss/commit/ae0a76f40e5d29710199f4d2dba3a646898ccd80)), closes [#9247](https://github.com/JiRaska/open-bank-oss/issues/9247)
* **admin-ui:** reveal loaded Grafana insight panels ([#9553](https://github.com/JiRaska/open-bank-oss/issues/9553)) ([fad8e1f](https://github.com/JiRaska/open-bank-oss/commit/fad8e1f9f5b521bd4ec6dfc55ab8b6641c43371e))
* **admin-ui:** review merchant deletions ([#9244](https://github.com/JiRaska/open-bank-oss/issues/9244)) ([c4bf470](https://github.com/JiRaska/open-bank-oss/commit/c4bf47060fd377fe3d8aaad0b9e70c9fb78dd4ca)), closes [#9243](https://github.com/JiRaska/open-bank-oss/issues/9243)
* **admin-ui:** serialize Grafana OAuth loading ([#9590](https://github.com/JiRaska/open-bank-oss/issues/9590)) ([befec7b](https://github.com/JiRaska/open-bank-oss/commit/befec7b7926f30db57abc18e1447f7519ca3b054))
* **admin-ui:** standardize approval review dialog ([#9335](https://github.com/JiRaska/open-bank-oss/issues/9335)) ([e437ed4](https://github.com/JiRaska/open-bank-oss/commit/e437ed46410b68935ea252a1216c9ff57efd3e4a))
* **admin-ui:** standardize delegation role dialogs ([#9177](https://github.com/JiRaska/open-bank-oss/issues/9177)) ([3a96f00](https://github.com/JiRaska/open-bank-oss/commit/3a96f0047b383cd9544f4f8eb9ce57f789134a02))
* **admin-ui:** standardize identity decision dialog ([#9345](https://github.com/JiRaska/open-bank-oss/issues/9345)) ([154a6e8](https://github.com/JiRaska/open-bank-oss/commit/154a6e8d9621aacb45c5ebbcedfe386c2b961f9f))
* **admin-ui:** stop a contract error reading as a cold pod, and fix the checked-row contrast ([#9754](https://github.com/JiRaska/open-bank-oss/issues/9754)) ([d5c81bd](https://github.com/JiRaska/open-bank-oss/commit/d5c81bdce7caa77a532e7fb2cbd8e6450320a4ba))
* **admin-ui:** stop status badges rendering tone colour as text below AA ([#9854](https://github.com/JiRaska/open-bank-oss/issues/9854)) ([3630933](https://github.com/JiRaska/open-bank-oss/commit/3630933e8c578011560f05d19361bb227d24f862)), closes [#9749](https://github.com/JiRaska/open-bank-oss/issues/9749)
* **admin-ui:** surface SDD mandate evidence ([#9423](https://github.com/JiRaska/open-bank-oss/issues/9423)) ([0bd09f6](https://github.com/JiRaska/open-bank-oss/commit/0bd09f60e8ccc0176d71395eb5ef0746b806c432))
* **admin-ui:** theme system configuration semantics ([#9483](https://github.com/JiRaska/open-bank-oss/issues/9483)) ([bfa314e](https://github.com/JiRaska/open-bank-oss/commit/bfa314e4f076edd157c61eee8af27c2a942fcc43)), closes [#9482](https://github.com/JiRaska/open-bank-oss/issues/9482) [#7654](https://github.com/JiRaska/open-bank-oss/issues/7654)
* **admin-ui:** theme test intelligence semantics ([#9488](https://github.com/JiRaska/open-bank-oss/issues/9488)) ([a51dc96](https://github.com/JiRaska/open-bank-oss/commit/a51dc96ae2e11b027c1744cb1b933f182241aac3))
* **admin-ui:** unify BPMN service status presentation ([#9270](https://github.com/JiRaska/open-bank-oss/issues/9270)) ([3b8cd72](https://github.com/JiRaska/open-bank-oss/commit/3b8cd721d637357870e709d9205c6b16f82a6070))
* **admin-ui:** unify process status presentation ([#9275](https://github.com/JiRaska/open-bank-oss/issues/9275)) ([b2a2702](https://github.com/JiRaska/open-bank-oss/commit/b2a27026f5666584d84cfb959685de21c22832a3))
* **admin-ui:** use native regulatory disclosures ([#9346](https://github.com/JiRaska/open-bank-oss/issues/9346)) ([18b19a4](https://github.com/JiRaska/open-bank-oss/commit/18b19a481e0e79337d7b699a524a55ff0a2fc7a7))
* **admin-ui:** validate AML case evidence ([#9511](https://github.com/JiRaska/open-bank-oss/issues/9511)) ([d4e137b](https://github.com/JiRaska/open-bank-oss/commit/d4e137b12fcc84bc735bba52c031ba9e75572e4f))
* **admin-ui:** validate audience reach ([#9440](https://github.com/JiRaska/open-bank-oss/issues/9440)) ([89a2330](https://github.com/JiRaska/open-bank-oss/commit/89a233069fbb961657a5efa11440e0e29405e2ab))
* **admin-ui:** validate card detail evidence ([#9552](https://github.com/JiRaska/open-bank-oss/issues/9552)) ([85f642c](https://github.com/JiRaska/open-bank-oss/commit/85f642c5c6f3226ec15f6735dc0282466f6964a7)), closes [#9550](https://github.com/JiRaska/open-bank-oss/issues/9550)
* **admin-ui:** validate closing cockpit evidence ([#9515](https://github.com/JiRaska/open-bank-oss/issues/9515)) ([d7701e3](https://github.com/JiRaska/open-bank-oss/commit/d7701e377b2f423c418643eeed00faecc8d11bba))
* **admin-ui:** validate consent evidence ([#9406](https://github.com/JiRaska/open-bank-oss/issues/9406)) ([02bbdb8](https://github.com/JiRaska/open-bank-oss/commit/02bbdb88ab53fe1bb45aa86e76b7e312ba572bb1))
* **admin-ui:** validate Customer 360 evidence ([#9525](https://github.com/JiRaska/open-bank-oss/issues/9525)) ([4f4d4bf](https://github.com/JiRaska/open-bank-oss/commit/4f4d4bf267358a4e6bde520fdef4828516b98bb8))
* **admin-ui:** validate fraud review evidence ([#9414](https://github.com/JiRaska/open-bank-oss/issues/9414)) ([48f67f1](https://github.com/JiRaska/open-bank-oss/commit/48f67f1d66469f35b33a8d32b13c02c6311d2f85))
* **admin-ui:** validate loyalty evidence ([#9442](https://github.com/JiRaska/open-bank-oss/issues/9442)) ([6d081c7](https://github.com/JiRaska/open-bank-oss/commit/6d081c738b52b6d5403720da1e9ed2483393043f))
* **admin-ui:** validate payment detail evidence ([#9521](https://github.com/JiRaska/open-bank-oss/issues/9521)) ([2ec6fe8](https://github.com/JiRaska/open-bank-oss/commit/2ec6fe81d6dbdf81e47f2d4aef0b5fab10f922cc))
* **admin-ui:** validate reporting evidence ([#9545](https://github.com/JiRaska/open-bank-oss/issues/9545)) ([32bb101](https://github.com/JiRaska/open-bank-oss/commit/32bb10151d7ea8ceea9a951be8f16201825f9292))
* **admin-ui:** validate security KPI evidence ([#9543](https://github.com/JiRaska/open-bank-oss/issues/9543)) ([2c6e09c](https://github.com/JiRaska/open-bank-oss/commit/2c6e09ca34f454f604644461e7c272cc49821f83))
* **admin-ui:** validate Tempo trace evidence ([#9465](https://github.com/JiRaska/open-bank-oss/issues/9465)) ([1adbd82](https://github.com/JiRaska/open-bank-oss/commit/1adbd82fbe8e06a728c85830b379f274966375a1))
* **admin-ui:** verify account opening evidence ([#9557](https://github.com/JiRaska/open-bank-oss/issues/9557)) ([b4777c5](https://github.com/JiRaska/open-bank-oss/commit/b4777c51f2a97414a53b0665b38ac6507713ce52)), closes [#9556](https://github.com/JiRaska/open-bank-oss/issues/9556)
* **admin-ui:** verify created party response ([#9450](https://github.com/JiRaska/open-bank-oss/issues/9450)) ([ddc7a0a](https://github.com/JiRaska/open-bank-oss/commit/ddc7a0a0fcd085da20b3e80c874cb367e6a1c7f2))
* **admin-ui:** verify KYC evidence across operator views ([#9565](https://github.com/JiRaska/open-bank-oss/issues/9565)) ([740a0f8](https://github.com/JiRaska/open-bank-oss/commit/740a0f8c1307cceb671a2b61ac91644162a50f9d))
* **admin-ui:** verify ledger query evidence ([#9572](https://github.com/JiRaska/open-bank-oss/issues/9572)) ([7c304f4](https://github.com/JiRaska/open-bank-oss/commit/7c304f4ce494c610db547f567f6393362deea90e))
* **admin-ui:** white text on an accent fill, and three tone-as-text leftovers ([#9906](https://github.com/JiRaska/open-bank-oss/issues/9906)) ([90f1126](https://github.com/JiRaska/open-bank-oss/commit/90f11268af9598b58e05bfb2a033fbe0949a259e)), closes [#9749](https://github.com/JiRaska/open-bank-oss/issues/9749)


### Performance

* **admin-ui:** de-duplicate security KPI signals ([#9509](https://github.com/JiRaska/open-bank-oss/issues/9509)) ([082f6aa](https://github.com/JiRaska/open-bank-oss/commit/082f6aa35702b69980d0496c937aaea14e34fe66))
* **admin-ui:** defer advisory test agent ([#9283](https://github.com/JiRaska/open-bank-oss/issues/9283)) ([9a54e60](https://github.com/JiRaska/open-bank-oss/commit/9a54e607d15bfe22f06908ccb4687c52b87f8a84))


### Security

* **admin-ui:** contain dynamic API path segments ([#9475](https://github.com/JiRaska/open-bank-oss/issues/9475)) ([4016295](https://github.com/JiRaska/open-bank-oss/commit/40162951c900e9b4292d00313bdd24b9806857b2))
* **admin-ui:** upgrade sharp to 0.35.4 ([#9367](https://github.com/JiRaska/open-bank-oss/issues/9367)) ([ee6af00](https://github.com/JiRaska/open-bank-oss/commit/ee6af00f35fa6667e02087ffd02d5436bf95e538))

## [0.241.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.240.1...admin-ui-v0.241.0) (2026-09-08)


### Features

* **admin-ui:** a screen for maintaining the merchant catalogue ([#8878](https://github.com/JiRaska/open-bank-oss/issues/8878)) ([7365283](https://github.com/JiRaska/open-bank-oss/commit/7365283456fb5e33db8011558f071fd66a150464))
* **admin-ui:** export security KPI metrics with Prometheus alerts and Grafana dashboard ([#9052](https://github.com/JiRaska/open-bank-oss/issues/9052)) ([8adcc19](https://github.com/JiRaska/open-bank-oss/commit/8adcc194647d3ddec6a0c512ec12e7c042f74aaf))
* **admin-ui:** governed query registry + /reporting warehouse surface (ADR-0286) ([#8949](https://github.com/JiRaska/open-bank-oss/issues/8949)) ([07bddef](https://github.com/JiRaska/open-bank-oss/commit/07bddefb8bf1c686d62b035f803fad9112a12e66))
* **admin-ui:** security KPIs on the excellence console — segmentation, freshness, credentials ([#8708](https://github.com/JiRaska/open-bank-oss/issues/8708)) ([a78dc11](https://github.com/JiRaska/open-bank-oss/commit/a78dc117d752a66edd16f6c123e0a10195cb51c0))
* **admin-ui:** the Lípa console — teach the programme and administer it in one place ([#8820](https://github.com/JiRaska/open-bank-oss/issues/8820)) ([94ee096](https://github.com/JiRaska/open-bank-oss/commit/94ee096b189e7046ce165977054b392a3c0bec55))
* **analytics-sink:** give party scoping one definition and materialise the per-party profile ([#8897](https://github.com/JiRaska/open-bank-oss/issues/8897)) ([5163df0](https://github.com/JiRaska/open-bank-oss/commit/5163df08fc3ac1f1a7c0fcfcdc98e946b076bf38))
* **campaign:** a campaign must say whether it sells credit ([#8773](https://github.com/JiRaska/open-bank-oss/issues/8773)) ([#8862](https://github.com/JiRaska/open-bank-oss/issues/8862)) ([c7f8d97](https://github.com/JiRaska/open-bank-oss/commit/c7f8d977b159a975a215ace8f6d9987e47323a76))
* **delegation:** add lifecycle approval evidence ([#8310](https://github.com/JiRaska/open-bank-oss/issues/8310)) ([ded789d](https://github.com/JiRaska/open-bank-oss/commit/ded789d3c8fb62b27fbcf4ea45f83c19f6c7876d))
* **governance:** charter the two business-plane agents before their runtime exists ([#8903](https://github.com/JiRaska/open-bank-oss/issues/8903)) ([f077330](https://github.com/JiRaska/open-bank-oss/commit/f07733059d6872b7d8e832719a4c1d0ceb878a22))
* **kyb:** legal-entity onboarding, representation mandates and profile switching (ADR-0284) ([#8863](https://github.com/JiRaska/open-bank-oss/issues/8863)) ([3766d3d](https://github.com/JiRaska/open-bank-oss/commit/3766d3de2281dbeb17e0b7a6a4e6c754988d1145))
* **lending:** credit-risk & decisioning console — and the engine evidence that was never persisted ([#8898](https://github.com/JiRaska/open-bank-oss/issues/8898)) ([e8a085f](https://github.com/JiRaska/open-bank-oss/commit/e8a085f4bac736226e408b5febd6e2d28bfedf79))
* **security:** DAST fuzz coverage KPI end to end — nightly cadence, aggregate record, console domain ([#8750](https://github.com/JiRaska/open-bank-oss/issues/8750)) ([291fb4b](https://github.com/JiRaska/open-bank-oss/commit/291fb4b20a939a1f59f13e7b56afee17badc786d))
* **security:** threat-model freshness and CVE MTTR on the excellence hub ([#8771](https://github.com/JiRaska/open-bank-oss/issues/8771)) ([39ca922](https://github.com/JiRaska/open-bank-oss/commit/39ca922165ed1e0d5f0c21b0829105f42ff94e06))


### Bug Fixes

* **admin-ui:** align payment rail read roles ([#7791](https://github.com/JiRaska/open-bank-oss/issues/7791)) ([c67d663](https://github.com/JiRaska/open-bank-oss/commit/c67d663e5853fa64b0e9b6f7bb5b3799bebf9764))
* **kyc:** replay the published case-page contract and consume it in the Admin UI ([#8482](https://github.com/JiRaska/open-bank-oss/issues/8482)) ([68c2c69](https://github.com/JiRaska/open-bank-oss/commit/68c2c69428c6b7d4f7cceddc983039dffc55b3ba))
* **party:** make GDPR Art. 15 and Art. 20 exports reachable by the data subject ([#8487](https://github.com/JiRaska/open-bank-oss/issues/8487)) ([2ba4787](https://github.com/JiRaska/open-bank-oss/commit/2ba4787544aeaf723cd1e867f04777c32978f68b))


### Performance

* **ci:** lower gate-health detail runs 5 -&gt; 3, and record what the history cap really costs ([#8691](https://github.com/JiRaska/open-bank-oss/issues/8691)) ([a70267f](https://github.com/JiRaska/open-bank-oss/commit/a70267f758fb7c7522824a056e3b6c88aedbe886)), closes [#8690](https://github.com/JiRaska/open-bank-oss/issues/8690) [#6853](https://github.com/JiRaska/open-bank-oss/issues/6853)

## [0.240.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.240.0...admin-ui-v0.240.1) (2026-09-03)


### Bug Fixes

* **admin-ui:** give the Interest console its own interest:view permission ([#8500](https://github.com/JiRaska/open-bank-oss/issues/8500)) ([97ebfe2](https://github.com/JiRaska/open-bank-oss/commit/97ebfe2bac1fba8491bfec4458d9e154480935b4)), closes [#7788](https://github.com/JiRaska/open-bank-oss/issues/7788)

## [0.240.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.239.1...admin-ui-v0.240.0) (2026-09-03)


### Features

* **admin-ui:** add supply-chain (SBOM drift) pillar to security excellence ([#8480](https://github.com/JiRaska/open-bank-oss/issues/8480)) ([92b3d14](https://github.com/JiRaska/open-bank-oss/commit/92b3d145107cf9bbbf3ac29b6557f8a8fe4a94dc)), closes [#8386](https://github.com/JiRaska/open-bank-oss/issues/8386)

## [0.239.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.239.0...admin-ui-v0.239.1) (2026-09-03)


### Bug Fixes

* **admin-ui:** retain Playwright retry evidence ([#8246](https://github.com/JiRaska/open-bank-oss/issues/8246)) ([ba2c81b](https://github.com/JiRaska/open-bank-oss/commit/ba2c81b2de24a9f2da8f32f04851bfc6b19f9c55))

## [0.239.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.238.0...admin-ui-v0.239.0) (2026-09-03)


### Features

* **admin-ui:** monitor /security/excellence in the browser synthetic ([#8427](https://github.com/JiRaska/open-bank-oss/issues/8427)) ([f4ba461](https://github.com/JiRaska/open-bank-oss/commit/f4ba461de1f6ca1419594f5636cf2cb7c9791575)), closes [#8386](https://github.com/JiRaska/open-bank-oss/issues/8386)

## [0.238.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.237.3...admin-ui-v0.238.0) (2026-09-03)


### Features

* **admin-ui:** security excellence hub — consolidated ecosystem-wide security view ([#8387](https://github.com/JiRaska/open-bank-oss/issues/8387)) ([eb3763d](https://github.com/JiRaska/open-bank-oss/commit/eb3763d25a417998086f4971c0164cd29f5b4af6))

## [0.237.3](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.237.2...admin-ui-v0.237.3) (2026-09-03)


### Bug Fixes

* **admin-ui:** make audience approval dialog focus-safe ([#8324](https://github.com/JiRaska/open-bank-oss/issues/8324)) ([d260477](https://github.com/JiRaska/open-bank-oss/commit/d260477e6f744d24890524b4157afaa5a8200622)), closes [#8298](https://github.com/JiRaska/open-bank-oss/issues/8298)

## [0.237.2](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.237.1...admin-ui-v0.237.2) (2026-09-03)


### Bug Fixes

* **admin-ui:** make compliance pack details accessible ([#8253](https://github.com/JiRaska/open-bank-oss/issues/8253)) ([27478f6](https://github.com/JiRaska/open-bank-oss/commit/27478f68c133b9b0c9b5e3acef58935b8d14f138))

## [0.237.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.237.0...admin-ui-v0.237.1) (2026-09-02)


### Bug Fixes

* **admin-ui:** make template lifecycle dialogs focus-safe ([#8297](https://github.com/JiRaska/open-bank-oss/issues/8297)) ([b83e7d5](https://github.com/JiRaska/open-bank-oss/commit/b83e7d52d1a860814fa8d49f53bb0acfaacfbc81)), closes [#8294](https://github.com/JiRaska/open-bank-oss/issues/8294)

## [0.237.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.236.1...admin-ui-v0.237.0) (2026-09-02)


### Features

* **admin-ui:** add shared App Router route-transition loading state ([#8273](https://github.com/JiRaska/open-bank-oss/issues/8273)) ([4d7f881](https://github.com/JiRaska/open-bank-oss/commit/4d7f8813ecaf44a5747da216089a6ab5f651f49f)), closes [#8225](https://github.com/JiRaska/open-bank-oss/issues/8225)


### Bug Fixes

* **admin-ui:** make regulatory preview an accessible dialog ([#8250](https://github.com/JiRaska/open-bank-oss/issues/8250)) ([b870def](https://github.com/JiRaska/open-bank-oss/commit/b870def961a1df85c5914d6192a3ba13bb105ce8))
* **admin-ui:** single-flight delegation role saves ([#8280](https://github.com/JiRaska/open-bank-oss/issues/8280)) ([589779b](https://github.com/JiRaska/open-bank-oss/commit/589779b4343538456468538056750b54f739e6e4))

## [0.236.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.236.0...admin-ui-v0.236.1) (2026-09-02)


### Bug Fixes

* **admin-ui:** render unknown observability metrics neutrally ([#8243](https://github.com/JiRaska/open-bank-oss/issues/8243)) ([2f39ac0](https://github.com/JiRaska/open-bank-oss/commit/2f39ac039aa3308f53c7cbc018d8700162ab6bf2)), closes [#8242](https://github.com/JiRaska/open-bank-oss/issues/8242)

## [0.236.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.235.0...admin-ui-v0.236.0) (2026-09-02)


### Features

* **admin-ui:** capture Core Web Vitals ([#8223](https://github.com/JiRaska/open-bank-oss/issues/8223)) ([6adc1c3](https://github.com/JiRaska/open-bank-oss/commit/6adc1c3c37bf4ed1cbbcfaa528c161b0a1ad5309))


### Bug Fixes

* **admin-ui:** retain onboarding analytics context ([#8231](https://github.com/JiRaska/open-bank-oss/issues/8231)) ([dc801c6](https://github.com/JiRaska/open-bank-oss/commit/dc801c6bd656e982c07288683c8fc9c37cbadffb))

## [0.235.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.234.0...admin-ui-v0.235.0) (2026-09-02)


### Features

* **admin-ui:** add final review for DevOps remediation decisions ([#8215](https://github.com/JiRaska/open-bank-oss/issues/8215)) ([f69f1af](https://github.com/JiRaska/open-bank-oss/commit/f69f1af51c2346572d1c185c5f38b70aea9a8345)), closes [#7895](https://github.com/JiRaska/open-bank-oss/issues/7895)


### Bug Fixes

* **admin-ui:** enforce core workflow contrast ([#8202](https://github.com/JiRaska/open-bank-oss/issues/8202)) ([ab9d882](https://github.com/JiRaska/open-bank-oss/commit/ab9d882b54a2ce0a5a51879bd86f37f79ece9177))
* **admin-ui:** enforce dark workflow contrast ([#8214](https://github.com/JiRaska/open-bank-oss/issues/8214)) ([c768ed9](https://github.com/JiRaska/open-bank-oss/commit/c768ed957cbf3a7c3ed1df9f9464a7cf88f9cc2c))
* **admin-ui:** pin Pact verification to provider main ([#8192](https://github.com/JiRaska/open-bank-oss/issues/8192)) ([1e76e5d](https://github.com/JiRaska/open-bank-oss/commit/1e76e5d5a4828ef7eea04f1b024ed9aecc5a32b7))
* **admin-ui:** restore sanctions toggle focus after refresh ([#8219](https://github.com/JiRaska/open-bank-oss/issues/8219)) ([9a0da66](https://github.com/JiRaska/open-bank-oss/commit/9a0da66fe8574e873e411eed8f09fcb700fdcb21))
* **admin-ui:** stabilize mobile drawer focus ([#8198](https://github.com/JiRaska/open-bank-oss/issues/8198)) ([f661831](https://github.com/JiRaska/open-bank-oss/commit/f6618319b6ebd5dfa64013958e88bd24d9ac56f4))

## [0.234.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.233.0...admin-ui-v0.234.0) (2026-09-02)


### Features

* **admin-ui:** triage identity verification cases ([#8161](https://github.com/JiRaska/open-bank-oss/issues/8161)) ([8ebf58e](https://github.com/JiRaska/open-bank-oss/commit/8ebf58e6b122ca5ab12003dcadb04cdab8ad06da))


### Bug Fixes

* **admin-ui:** let visible interest retries run ([#8169](https://github.com/JiRaska/open-bank-oss/issues/8169)) ([b9788f1](https://github.com/JiRaska/open-bank-oss/commit/b9788f102613cfa57797c4b741afa2486a7fdb28))

## [0.233.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.232.4...admin-ui-v0.233.0) (2026-09-02)


### Features

* **admin-ui:** review payment orders before submission ([#7899](https://github.com/JiRaska/open-bank-oss/issues/7899)) ([69de3e8](https://github.com/JiRaska/open-bank-oss/commit/69de3e86047a63eb98cb3d9a3a7ddbe74857ef72))
* **admin-ui:** teach delegated access across segments ([#8149](https://github.com/JiRaska/open-bank-oss/issues/8149)) ([dd87c79](https://github.com/JiRaska/open-bank-oss/commit/dd87c79560d714fd32fae19359a4541fcb85afcb))


### Bug Fixes

* **admin-ui:** expose client gaps in test health ([#8155](https://github.com/JiRaska/open-bank-oss/issues/8155)) ([547f8d2](https://github.com/JiRaska/open-bank-oss/commit/547f8d29a4bd9721315f83e98c81b70cae89b704)), closes [#8148](https://github.com/JiRaska/open-bank-oss/issues/8148)
* **admin-ui:** hide closed mobile navigation from focus ([#7911](https://github.com/JiRaska/open-bank-oss/issues/7911)) ([e55fa7c](https://github.com/JiRaska/open-bank-oss/commit/e55fa7ccc25964d23475a7f7bb898eaa824db611))
* **admin-ui:** make FX controls accessible ([#7906](https://github.com/JiRaska/open-bank-oss/issues/7906)) ([202b66c](https://github.com/JiRaska/open-bank-oss/commit/202b66c513da339fe0bf3443d0ea360e58dec3b2))
* **flaky-test-hunter:** make operator admission idempotent ([#8142](https://github.com/JiRaska/open-bank-oss/issues/8142)) ([9fe0f7d](https://github.com/JiRaska/open-bank-oss/commit/9fe0f7d895439df0529954a283f8c5a43c18a8a4))

## [0.232.4](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.232.3...admin-ui-v0.232.4) (2026-09-02)


### Bug Fixes

* **admin-ui:** name a failed recent-runs query instead of an empty list ([#8108](https://github.com/JiRaska/open-bank-oss/issues/8108)) ([d5a7153](https://github.com/JiRaska/open-bank-oss/commit/d5a715357a4961468715323f8165df4a56789348)), closes [#7943](https://github.com/JiRaska/open-bank-oss/issues/7943)


### Security

* **admin-ui:** enforce sensitive BFF permissions ([#8017](https://github.com/JiRaska/open-bank-oss/issues/8017)) ([7acf5bd](https://github.com/JiRaska/open-bank-oss/commit/7acf5bd4d4230a38eaeac1f64d8929fcad13d591)), closes [#8016](https://github.com/JiRaska/open-bank-oss/issues/8016)

## [0.232.3](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.232.2...admin-ui-v0.232.3) (2026-09-02)


### Bug Fixes

* **admin-ui:** honor notification page contract ([#8103](https://github.com/JiRaska/open-bank-oss/issues/8103)) ([33e5ab8](https://github.com/JiRaska/open-bank-oss/commit/33e5ab841e46c61f0fbff0f20ae781463bdda7df))
* **admin-ui:** refuse healthy unavailable test evidence ([#8100](https://github.com/JiRaska/open-bank-oss/issues/8100)) ([7bd91ae](https://github.com/JiRaska/open-bank-oss/commit/7bd91ae55527031011aad4251fc03ac773f20462))

## [0.232.2](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.232.1...admin-ui-v0.232.2) (2026-09-02)


### Bug Fixes

* **admin-ui:** distinguish ownership from delegated authority ([#8101](https://github.com/JiRaska/open-bank-oss/issues/8101)) ([c649eb9](https://github.com/JiRaska/open-bank-oss/commit/c649eb99e737cf98f26ecad093bce889ea6412ae))

## [0.232.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.232.0...admin-ui-v0.232.1) (2026-09-02)


### Bug Fixes

* **admin-ui:** age required test controls ([#8092](https://github.com/JiRaska/open-bank-oss/issues/8092)) ([a7786c9](https://github.com/JiRaska/open-bank-oss/commit/a7786c9bb5a93817bdcdad7b7f28ceb613ba5939))
* **admin-ui:** improve dashboard contrast and LCP ([#7908](https://github.com/JiRaska/open-bank-oss/issues/7908)) ([4605d11](https://github.com/JiRaska/open-bank-oss/commit/4605d11a5c88821b513516728b414eaa37d60a53))
* **admin-ui:** load payment details by ID ([#8081](https://github.com/JiRaska/open-bank-oss/issues/8081)) ([2243c90](https://github.com/JiRaska/open-bank-oss/commit/2243c90cc764d3077c5e2f248c6d28864e45b4c4))
* **admin-ui:** make interest refresh failures recoverable ([#8096](https://github.com/JiRaska/open-bank-oss/issues/8096)) ([36c283f](https://github.com/JiRaska/open-bank-oss/commit/36c283f6ba4534d624e51b27c5fb7095075c9e11))
* **admin-ui:** make party registration retry-safe ([#7915](https://github.com/JiRaska/open-bank-oss/issues/7915)) ([ff5191e](https://github.com/JiRaska/open-bank-oss/commit/ff5191efc8e996644bca716c8e8865aea85f6295))
* **admin-ui:** make quick-search states truthful ([#7913](https://github.com/JiRaska/open-bank-oss/issues/7913)) ([ccc22c6](https://github.com/JiRaska/open-bank-oss/commit/ccc22c66e167c271b75eb99c39e2607df8acef2d))
* **admin-ui:** make sanctions list changes recoverable ([#8069](https://github.com/JiRaska/open-bank-oss/issues/8069)) ([4332d15](https://github.com/JiRaska/open-bank-oss/commit/4332d15e4553a9607c229c94995243f8de678882))
* **admin-ui:** paginate transaction search results ([#8089](https://github.com/JiRaska/open-bank-oss/issues/8089)) ([43be4fa](https://github.com/JiRaska/open-bank-oss/commit/43be4faece96ca6accb925b89da60a7132d231f6))
* **admin-ui:** prevent stale account search results ([#7917](https://github.com/JiRaska/open-bank-oss/issues/7917)) ([9ef2b8a](https://github.com/JiRaska/open-bank-oss/commit/9ef2b8a7610712f5f94351b2bebf6dc5b8393d72))
* **admin-ui:** prioritize critical test findings ([#8094](https://github.com/JiRaska/open-bank-oss/issues/8094)) ([fd5e9c0](https://github.com/JiRaska/open-bank-oss/commit/fd5e9c0b18d32ef9c139211e9d1b6995ce3f7bd0))
* **admin-ui:** reject thresholdless test evidence ([#8083](https://github.com/JiRaska/open-bank-oss/issues/8083)) ([bb2f05f](https://github.com/JiRaska/open-bank-oss/commit/bb2f05f502581853f5a4f7412819e1c7c6ffc9fa))

## [0.232.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.231.0...admin-ui-v0.232.0) (2026-09-01)


### Features

* **admin-ui:** add immutable delegation audit timeline ([#8075](https://github.com/JiRaska/open-bank-oss/issues/8075)) ([151f5e8](https://github.com/JiRaska/open-bank-oss/commit/151f5e862389c83bbe10acbc3c69447165ffcb4f))
* **admin-ui:** add truthful approval inbox triage ([#8061](https://github.com/JiRaska/open-bank-oss/issues/8061)) ([bf2eac1](https://github.com/JiRaska/open-bank-oss/commit/bf2eac1627a62cef9d2bf359471908d34e3b7f00))


### Bug Fixes

* **admin-ui:** cancel superseded BFF resource reads ([#8045](https://github.com/JiRaska/open-bank-oss/issues/8045)) ([2d1034c](https://github.com/JiRaska/open-bank-oss/commit/2d1034cad4cd6bda56187b61bfb39bfe3d6e7531)), closes [#8037](https://github.com/JiRaska/open-bank-oss/issues/8037)
* **admin-ui:** keep staged namespaces outside discovery ([#8035](https://github.com/JiRaska/open-bank-oss/issues/8035)) ([3e1106c](https://github.com/JiRaska/open-bank-oss/commit/3e1106c7c65168a6e92e4329daafcea422c55b2a)), closes [#8030](https://github.com/JiRaska/open-bank-oss/issues/8030)
* **admin-ui:** make card transition dialog outcomes accessible ([#8071](https://github.com/JiRaska/open-bank-oss/issues/8071)) ([2b1a6db](https://github.com/JiRaska/open-bank-oss/commit/2b1a6dbb82e9831dfa19c8d41f9f011a5ce43ea3))
* **admin-ui:** make PID sync retries recoverable ([#8032](https://github.com/JiRaska/open-bank-oss/issues/8032)) ([0ff0c12](https://github.com/JiRaska/open-bank-oss/commit/0ff0c126b32b552dc1e0dee2fbb8de795b5457c0)), closes [#8025](https://github.com/JiRaska/open-bank-oss/issues/8025)
* **admin-ui:** synchronize document language ([#8021](https://github.com/JiRaska/open-bank-oss/issues/8021)) ([c5508a4](https://github.com/JiRaska/open-bank-oss/commit/c5508a4abcac1fdaf4d107844423fb0149f01d97)), closes [#8019](https://github.com/JiRaska/open-bank-oss/issues/8019)

## [0.231.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.230.0...admin-ui-v0.231.0) (2026-09-01)


### Features

* **balance:** expose pending approvals in unified inbox ([#7031](https://github.com/JiRaska/open-bank-oss/issues/7031)) ([541a03d](https://github.com/JiRaska/open-bank-oss/commit/541a03d739528a503725f03020e75fbd67bd5058))
* **billing:** expose pending approvals in unified inbox ([#7034](https://github.com/JiRaska/open-bank-oss/issues/7034)) ([234f53f](https://github.com/JiRaska/open-bank-oss/commit/234f53f7fe84db29ab40b5ed9d25b9439f99f273))


### Bug Fixes

* **admin-ui:** bind delegated access to latest party ([#8026](https://github.com/JiRaska/open-bank-oss/issues/8026)) ([f19267c](https://github.com/JiRaska/open-bank-oss/commit/f19267c69640a77cd75c4b8b0f625d0dc0ae0b60)), closes [#8018](https://github.com/JiRaska/open-bank-oss/issues/8018)
* **admin-ui:** require observed execution evidence ([#8028](https://github.com/JiRaska/open-bank-oss/issues/8028)) ([4a2a5d3](https://github.com/JiRaska/open-bank-oss/commit/4a2a5d392ec023b01b31ba7f6aa2b7a72251fa9a))
* **admin-ui:** surface strongest matrix verdict ([#8036](https://github.com/JiRaska/open-bank-oss/issues/8036)) ([8503e80](https://github.com/JiRaska/open-bank-oss/commit/8503e8006d357d286bc3c135d3f4f71a6420631c))

## [0.230.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.229.1...admin-ui-v0.230.0) (2026-09-01)


### Features

* **admin-ui:** attest browser checks to build ([#7453](https://github.com/JiRaska/open-bank-oss/issues/7453)) ([e1ea859](https://github.com/JiRaska/open-bank-oss/commit/e1ea859c73c2a9eb44ec61a86ec9706f3f095d2d))
* **admin-ui:** explain delegation history ([#7972](https://github.com/JiRaska/open-bank-oss/issues/7972)) ([8ea5df6](https://github.com/JiRaska/open-bank-oss/commit/8ea5df6e9119a7a1428239fa92a04b4808eb7bd6)), closes [#7971](https://github.com/JiRaska/open-bank-oss/issues/7971)
* **consent:** expose pending approvals in unified inbox ([#7037](https://github.com/JiRaska/open-bank-oss/issues/7037)) ([77573dc](https://github.com/JiRaska/open-bank-oss/commit/77573dc07495e784dc325a656c47f067217606ba))


### Bug Fixes

* **admin-ui:** align PID console RBAC ([#7785](https://github.com/JiRaska/open-bank-oss/issues/7785)) ([1b01e15](https://github.com/JiRaska/open-bank-oss/commit/1b01e15a772a744420f0b74b942b5ac0453809f8)), closes [#7783](https://github.com/JiRaska/open-bank-oss/issues/7783)
* **admin-ui:** report a failed BFF read as a failure, not an empty collection ([#7988](https://github.com/JiRaska/open-bank-oss/issues/7988)) ([d3bdc2f](https://github.com/JiRaska/open-bank-oss/commit/d3bdc2f44b50914bdfac4f1992c138c520e0629e)), closes [#7943](https://github.com/JiRaska/open-bank-oss/issues/7943)
* **admin-ui:** restore incentive discovery and matrix access ([#8015](https://github.com/JiRaska/open-bank-oss/issues/8015)) ([5c5d3a8](https://github.com/JiRaska/open-bank-oss/commit/5c5d3a82e4a950a6cae83eb452d14cfd0ff4a022))
* **admin-ui:** secure SWIFT outage recovery ([#7825](https://github.com/JiRaska/open-bank-oss/issues/7825)) ([93b999f](https://github.com/JiRaska/open-bank-oss/commit/93b999fbc36cd72053639d7a747c930efde0eedf))
* **admin-ui:** stop the lending KPIs asserting an unconfirmed zero ([#7975](https://github.com/JiRaska/open-bank-oss/issues/7975)) ([20d1b4e](https://github.com/JiRaska/open-bank-oss/commit/20d1b4e78acaae2eb2ccc7cc063fd9a79669f94c)), closes [#7918](https://github.com/JiRaska/open-bank-oss/issues/7918)

## [0.229.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.229.0...admin-ui-v0.229.1) (2026-09-01)


### Bug Fixes

* **admin-ui:** review compliance pack decisions ([#7894](https://github.com/JiRaska/open-bank-oss/issues/7894)) ([d0de712](https://github.com/JiRaska/open-bank-oss/commit/d0de712ed6bc460f2c2e02a41d7088a94f8d0f30))
* **admin-ui:** unify the three-month FX rate trend on a real CNB series ([#7744](https://github.com/JiRaska/open-bank-oss/issues/7744)) ([630d5af](https://github.com/JiRaska/open-bank-oss/commit/630d5af952613e9dbd5385853dd6319bddf04462))
* **test-intelligence:** validate capability register structure ([#7959](https://github.com/JiRaska/open-bank-oss/issues/7959)) ([9e2b0c3](https://github.com/JiRaska/open-bank-oss/commit/9e2b0c32ce6a046f4f4c56d12e785f4cbc903f0a))

## [0.229.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.228.1...admin-ui-v0.229.0) (2026-09-01)


### Features

* **admin-ui:** surface delegation review conditions ([#7958](https://github.com/JiRaska/open-bank-oss/issues/7958)) ([106e50c](https://github.com/JiRaska/open-bank-oss/commit/106e50c1d2acf66c416a6304c9ba66f143c59af6)), closes [#7956](https://github.com/JiRaska/open-bank-oss/issues/7956)

## [0.228.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.228.0...admin-ui-v0.228.1) (2026-09-01)


### Bug Fixes

* **admin-ui:** relay the operator bearer to fx-service, and report a failed read ([#7945](https://github.com/JiRaska/open-bank-oss/issues/7945)) ([1de03f3](https://github.com/JiRaska/open-bank-oss/commit/1de03f3ddf69cf822e3eaee928fba7cce4fc188c)), closes [#7943](https://github.com/JiRaska/open-bank-oss/issues/7943)

## [0.228.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.227.0...admin-ui-v0.228.0) (2026-09-01)


### Features

* **admin-ui:** explain delegation guardrails ([#7939](https://github.com/JiRaska/open-bank-oss/issues/7939)) ([4844624](https://github.com/JiRaska/open-bank-oss/commit/4844624814bf2209f2e8b42f4a57388030299e90))
* **admin-ui:** explain FX trend at a glance ([#7902](https://github.com/JiRaska/open-bank-oss/issues/7902)) ([b62d9be](https://github.com/JiRaska/open-bank-oss/commit/b62d9be8ae47e4d7c6aa0debba200b1f2b0fca10))

## [0.227.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.226.3...admin-ui-v0.227.0) (2026-09-01)


### Features

* **admin-ui:** explain delegated resource context ([#7925](https://github.com/JiRaska/open-bank-oss/issues/7925)) ([0fb3458](https://github.com/JiRaska/open-bank-oss/commit/0fb3458f71910ea609d2c1a79e8e34d29f555329))

## [0.226.3](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.226.2...admin-ui-v0.226.3) (2026-09-01)


### Bug Fixes

* **admin-ui:** require review for agent decisions ([#7875](https://github.com/JiRaska/open-bank-oss/issues/7875)) ([4e5f925](https://github.com/JiRaska/open-bank-oss/commit/4e5f925697920e85910b999ca120e7e47e379377))
* **admin-ui:** restore capability matrix ([#7927](https://github.com/JiRaska/open-bank-oss/issues/7927)) ([cd1f704](https://github.com/JiRaska/open-bank-oss/commit/cd1f70453a2ada0bee43c7b9910300b08f3e85bf)), closes [#7926](https://github.com/JiRaska/open-bank-oss/issues/7926)
* **admin-ui:** review audience approvals ([#7883](https://github.com/JiRaska/open-bank-oss/issues/7883)) ([a1d7db9](https://github.com/JiRaska/open-bank-oss/commit/a1d7db9586a05a03baaa7a882196c338f05a94e1))
* **admin-ui:** review campaign lifecycle actions ([#7886](https://github.com/JiRaska/open-bank-oss/issues/7886)) ([786a19d](https://github.com/JiRaska/open-bank-oss/commit/786a19dff95557aff26bb59ee164379872c3baa4))
* **admin-ui:** review identity case decisions ([#7889](https://github.com/JiRaska/open-bank-oss/issues/7889)) ([b02a856](https://github.com/JiRaska/open-bank-oss/commit/b02a856e5ed39e3bb82062c8180f54db5994c43e))
* **admin-ui:** review manual catch-up close ([#7892](https://github.com/JiRaska/open-bank-oss/issues/7892)) ([8bf04c4](https://github.com/JiRaska/open-bank-oss/commit/8bf04c407078e1955d4afb0121ab78a60211e18c))
* **admin-ui:** review sanctions approval decisions ([#7879](https://github.com/JiRaska/open-bank-oss/issues/7879)) ([8711245](https://github.com/JiRaska/open-bank-oss/commit/87112456f47dc5a983a602e0db1a57467bfd095e))

## [0.226.2](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.226.1...admin-ui-v0.226.2) (2026-08-31)


### Bug Fixes

* **admin-ui:** make card filters recoverable ([#7872](https://github.com/JiRaska/open-bank-oss/issues/7872)) ([0622d11](https://github.com/JiRaska/open-bank-oss/commit/0622d11b35206822395d7b22befb96c0beb4f7d5))
* **admin-ui:** serialize regulatory period actions ([#7869](https://github.com/JiRaska/open-bank-oss/issues/7869)) ([9f8bb28](https://github.com/JiRaska/open-bank-oss/commit/9f8bb28cfadb3111ad906e7015f7a75dce3faf62))

## [0.226.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.226.0...admin-ui-v0.226.1) (2026-08-31)


### Bug Fixes

* **admin-ui:** make role deletion recoverable ([#7863](https://github.com/JiRaska/open-bank-oss/issues/7863)) ([6a8c65b](https://github.com/JiRaska/open-bank-oss/commit/6a8c65bbe951c62cfacf2d0cb4145b1226cc769b))

## [0.226.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.225.0...admin-ui-v0.226.0) (2026-08-31)


### Features

* **admin-ui:** show customer effective access ([#7840](https://github.com/JiRaska/open-bank-oss/issues/7840)) ([52eb2e3](https://github.com/JiRaska/open-bank-oss/commit/52eb2e320d66c7bba3887c9500a2a3bef19531a8))
* **test-intelligence:** correlate shared resource lifecycle evidence ([#7689](https://github.com/JiRaska/open-bank-oss/issues/7689)) ([9ca8884](https://github.com/JiRaska/open-bank-oss/commit/9ca8884613bb9164cc65d4a82885bf9974f37752))

## [0.225.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.224.1...admin-ui-v0.225.0) (2026-08-31)


### Features

* **admin-ui:** unify the three-month FX rate trend ([#7736](https://github.com/JiRaska/open-bank-oss/issues/7736)) ([5e85aa6](https://github.com/JiRaska/open-bank-oss/commit/5e85aa60dab75048024186ff7072c0918cddaeea))


### Bug Fixes

* **admin-ui:** preserve clearing evidence during outages ([#7822](https://github.com/JiRaska/open-bank-oss/issues/7822)) ([853b827](https://github.com/JiRaska/open-bank-oss/commit/853b827063ea02d3f25c5edf5b88a82b36328ca3))
* **admin-ui:** preserve ledger evidence after failed searches ([#7831](https://github.com/JiRaska/open-bank-oss/issues/7831)) ([9b03e28](https://github.com/JiRaska/open-bank-oss/commit/9b03e283b3477c1824377907d5926f6de2393a0d))
* **admin-ui:** preserve masked card detail during outages ([#7829](https://github.com/JiRaska/open-bank-oss/issues/7829)) ([1da0759](https://github.com/JiRaska/open-bank-oss/commit/1da07598978ad2fb51866e009bd9ea46f68183ca))

## [0.224.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.224.0...admin-ui-v0.224.1) (2026-08-31)


### Bug Fixes

* **admin-ui:** bind consent recovery snapshot ([#7807](https://github.com/JiRaska/open-bank-oss/issues/7807)) ([78155a0](https://github.com/JiRaska/open-bank-oss/commit/78155a0d5399edce7e9bc6869ea51c1634c9b80b))
* **admin-ui:** distinguish unavailable related accounts ([#7769](https://github.com/JiRaska/open-bank-oss/issues/7769)) ([dc6f9fb](https://github.com/JiRaska/open-bank-oss/commit/dc6f9fb72d199a9150847f39514eb093b89bceb1))
* **admin-ui:** make KYC filtering outage-safe ([#7787](https://github.com/JiRaska/open-bank-oss/issues/7787)) ([f681a8e](https://github.com/JiRaska/open-bank-oss/commit/f681a8e9357d7ca94b4b5a48d309a2c67f2c1f82))
* **admin-ui:** preserve AML evidence during outages ([#7820](https://github.com/JiRaska/open-bank-oss/issues/7820)) ([01716bf](https://github.com/JiRaska/open-bank-oss/commit/01716bf6367a355a3742fccf5a74c03fa0e1203c))
* **admin-ui:** preserve audit lookup evidence ([#7782](https://github.com/JiRaska/open-bank-oss/issues/7782)) ([1564362](https://github.com/JiRaska/open-bank-oss/commit/15643624ae47eb5de76aed065936a65faab3d907)), closes [#7780](https://github.com/JiRaska/open-bank-oss/issues/7780)
* **admin-ui:** preserve dispute SLA evidence ([#7815](https://github.com/JiRaska/open-bank-oss/issues/7815)) ([b60ec60](https://github.com/JiRaska/open-bank-oss/commit/b60ec60c335f1def28bffd940d34eed12654c23a))
* **admin-ui:** preserve document templates on outage ([#7766](https://github.com/JiRaska/open-bank-oss/issues/7766)) ([328562a](https://github.com/JiRaska/open-bank-oss/commit/328562a6af1a6dcf50ae75b855ef0e907fcc2110))
* **admin-ui:** preserve fee schedule snapshot ([#7775](https://github.com/JiRaska/open-bank-oss/issues/7775)) ([44c320c](https://github.com/JiRaska/open-bank-oss/commit/44c320cfa5a7327d3a7c66575ddfc5f82f72249d)), closes [#7774](https://github.com/JiRaska/open-bank-oss/issues/7774)
* **admin-ui:** preserve fraud review evidence ([#7812](https://github.com/JiRaska/open-bank-oss/issues/7812)) ([91a35f2](https://github.com/JiRaska/open-bank-oss/commit/91a35f24f07da5e1364adca5cf6f5fce85e0a2e3))
* **admin-ui:** preserve masked card evidence ([#7802](https://github.com/JiRaska/open-bank-oss/issues/7802)) ([f00097f](https://github.com/JiRaska/open-bank-oss/commit/f00097f1660a545f860a4633c2d754ca89faff42))
* **admin-ui:** preserve notification log snapshot ([#7778](https://github.com/JiRaska/open-bank-oss/issues/7778)) ([f40fc1d](https://github.com/JiRaska/open-bank-oss/commit/f40fc1d6f1871da3ce2834979f1ec9f72844c47b)), closes [#7777](https://github.com/JiRaska/open-bank-oss/issues/7777)
* **admin-ui:** preserve SCT instant monitor snapshot ([#7773](https://github.com/JiRaska/open-bank-oss/issues/7773)) ([48ed3e3](https://github.com/JiRaska/open-bank-oss/commit/48ed3e3929797d3fdc320b80821415ba97f547f2)), closes [#7770](https://github.com/JiRaska/open-bank-oss/issues/7770)
* **admin-ui:** preserve SDD mandate evidence ([#7796](https://github.com/JiRaska/open-bank-oss/issues/7796)) ([7279e87](https://github.com/JiRaska/open-bank-oss/commit/7279e87ee4d760b2193239fd089082329e0e991a))
* **admin-ui:** preserve standing-order evidence ([#7799](https://github.com/JiRaska/open-bank-oss/issues/7799)) ([76e4914](https://github.com/JiRaska/open-bank-oss/commit/76e4914229c0fed6f6752083e479e021581727d9))
* **admin-ui:** preserve transaction search evidence ([#7793](https://github.com/JiRaska/open-bank-oss/issues/7793)) ([31c6780](https://github.com/JiRaska/open-bank-oss/commit/31c67806d0fbd6f1f10162c40678ba7c716a7106))

## [0.224.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.223.0...admin-ui-v0.224.0) (2026-08-31)


### Features

* **admin-ui:** make delegated access clear and comparable ([#7758](https://github.com/JiRaska/open-bank-oss/issues/7758)) ([040c30a](https://github.com/JiRaska/open-bank-oss/commit/040c30a843b49261bdbdde15d6701f99104f45fe))


### Bug Fixes

* **admin-ui:** preserve product catalog on outage ([#7764](https://github.com/JiRaska/open-bank-oss/issues/7764)) ([2192682](https://github.com/JiRaska/open-bank-oss/commit/2192682a3e0bf18993bc94844a356377797f9c5e))
* **admin-ui:** preserve readiness report on outage ([#7760](https://github.com/JiRaska/open-bank-oss/issues/7760)) ([c3ffd0c](https://github.com/JiRaska/open-bank-oss/commit/c3ffd0cea3b601d8187252b0cf4effc9ee7c1731))
* **admin-ui:** preserve sanctions lists on outage ([#7762](https://github.com/JiRaska/open-bank-oss/issues/7762)) ([3d3a37f](https://github.com/JiRaska/open-bank-oss/commit/3d3a37f32f1b643774f188a6986e2cff850915f9))

## [0.223.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.222.2...admin-ui-v0.223.0) (2026-08-31)


### Features

* **delegation:** expand role capability catalog ([#7732](https://github.com/JiRaska/open-bank-oss/issues/7732)) ([4fdd0d3](https://github.com/JiRaska/open-bank-oss/commit/4fdd0d3e3c3a3d4b85c37c759300af60600a6cfb))

## [0.222.2](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.222.1...admin-ui-v0.222.2) (2026-08-31)


### Bug Fixes

* **admin-ui:** stop the screening panel asserting CLEAR RECORD for a potential hit ([#7702](https://github.com/JiRaska/open-bank-oss/issues/7702)) ([bba6c74](https://github.com/JiRaska/open-bank-oss/commit/bba6c7470b6af10e9e3d6b68042f63706ef0358a)), closes [#1035](https://github.com/JiRaska/open-bank-oss/issues/1035)

## [0.222.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.222.0...admin-ui-v0.222.1) (2026-08-31)


### Bug Fixes

* **libs-testing:** record one logical Testcontainers lifecycle per resource ([#7690](https://github.com/JiRaska/open-bank-oss/issues/7690)) ([18d8ebb](https://github.com/JiRaska/open-bank-oss/commit/18d8ebb6bfda23be07e97da6a44797a0f56af7b8))

## [0.222.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.221.0...admin-ui-v0.222.0) (2026-08-31)


### Features

* **delegation:** manage reusable role presets ([#7697](https://github.com/JiRaska/open-bank-oss/issues/7697)) ([c3f21ee](https://github.com/JiRaska/open-bank-oss/commit/c3f21ee63cc482a7ab27e6002967b23654812abe))


### Bug Fixes

* **admin-ui:** stop the sanctions table rendering ESCALATED as a green pass ([#7698](https://github.com/JiRaska/open-bank-oss/issues/7698)) ([ea5e57c](https://github.com/JiRaska/open-bank-oss/commit/ea5e57cd750d86628344b20cb644bc357c377a44)), closes [#1035](https://github.com/JiRaska/open-bank-oss/issues/1035)

## [0.221.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.220.0...admin-ui-v0.221.0) (2026-08-31)


### Features

* **admin-ui:** establish theme token foundation ([#7678](https://github.com/JiRaska/open-bank-oss/issues/7678)) ([0168a54](https://github.com/JiRaska/open-bank-oss/commit/0168a54e464b92ff4b3afbbbbef504c77e9fe631))


### Bug Fixes

* **admin-ui:** announce unavailable data states ([#7665](https://github.com/JiRaska/open-bank-oss/issues/7665)) ([3cbdac5](https://github.com/JiRaska/open-bank-oss/commit/3cbdac5c93cbb54af2491e56831e46f35694581c))
* **admin-ui:** qualify unmatched runtime evidence ([#7679](https://github.com/JiRaska/open-bank-oss/issues/7679)) ([a867341](https://github.com/JiRaska/open-bank-oss/commit/a867341dd5b79c4027ae10bafe18d70260e44d12))
* **admin-ui:** trap focus in mobile navigation ([#7662](https://github.com/JiRaska/open-bank-oss/issues/7662)) ([b6337dc](https://github.com/JiRaska/open-bank-oss/commit/b6337dc8d9b0bc96e0a9f795e678c72eabe5228c))

## [0.220.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.219.1...admin-ui-v0.220.0) (2026-08-31)


### Features

* **account:** expose pending approvals in unified inbox ([#7028](https://github.com/JiRaska/open-bank-oss/issues/7028)) ([82512a4](https://github.com/JiRaska/open-bank-oss/commit/82512a459701f9cbc9742a9b06fb5e7e94e5be37))

## [0.219.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.219.0...admin-ui-v0.219.1) (2026-08-30)


### Bug Fixes

* **test-intelligence:** expose deterministic fleet gaps ([938f031](https://github.com/JiRaska/open-bank-oss/commit/938f03118ec1d5fcaa481f4c684a70c2f143360d))

## [0.219.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.218.5...admin-ui-v0.219.0) (2026-08-30)


### Features

* **admin-ui:** classify why a Pact Broker verdict is unresolved ([#7574](https://github.com/JiRaska/open-bank-oss/issues/7574)) ([227b3fb](https://github.com/JiRaska/open-bank-oss/commit/227b3fb9888fcea62806adefd5078380b653f31e))

## [0.218.5](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.218.4...admin-ui-v0.218.5) (2026-08-30)


### Bug Fixes

* **admin-ui:** stop the /temporal page claiming components that do not exist ([#7591](https://github.com/JiRaska/open-bank-oss/issues/7591)) ([6ec5a26](https://github.com/JiRaska/open-bank-oss/commit/6ec5a26da4a84bc454a28b3205991ce2cde69ee9)), closes [#6066](https://github.com/JiRaska/open-bank-oss/issues/6066)

## [0.218.4](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.218.3...admin-ui-v0.218.4) (2026-08-30)


### Bug Fixes

* **admin-ui:** separate browser RUM from BFF trace identity ([#7566](https://github.com/JiRaska/open-bank-oss/issues/7566)) ([b432dde](https://github.com/JiRaska/open-bank-oss/commit/b432ddef95a49cab20c1dd3fca8f2a5f939f538f)), closes [#7536](https://github.com/JiRaska/open-bank-oss/issues/7536)

## [0.218.3](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.218.2...admin-ui-v0.218.3) (2026-08-30)


### Bug Fixes

* **admin-ui:** mark sandbox regulatory exports ([#7581](https://github.com/JiRaska/open-bank-oss/issues/7581)) ([9f92886](https://github.com/JiRaska/open-bank-oss/commit/9f92886eeedf04f0df2ef9f5589f7229583c8311)), closes [#7580](https://github.com/JiRaska/open-bank-oss/issues/7580)

## [0.218.2](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.218.1...admin-ui-v0.218.2) (2026-08-30)


### Bug Fixes

* **testing:** pin Pact evidence to contract version ([#7148](https://github.com/JiRaska/open-bank-oss/issues/7148)) ([7c53c6b](https://github.com/JiRaska/open-bank-oss/commit/7c53c6b7025c99c2c9067b4e308ef39583de5193))

## [0.218.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.218.0...admin-ui-v0.218.1) (2026-08-29)


### Bug Fixes

* **admin-ui:** close public-surface guard gaps in the auth gate and font sweep ([#7288](https://github.com/JiRaska/open-bank-oss/issues/7288)) ([b15d93a](https://github.com/JiRaska/open-bank-oss/commit/b15d93a38eeb05a90f93760a3ff5099ecce24c28)), closes [#7073](https://github.com/JiRaska/open-bank-oss/issues/7073) [#7184](https://github.com/JiRaska/open-bank-oss/issues/7184)

## [0.218.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.217.0...admin-ui-v0.218.0) (2026-08-28)


### Features

* **referral:** stage sandbox workload ([#7174](https://github.com/JiRaska/open-bank-oss/issues/7174)) ([05e4a7d](https://github.com/JiRaska/open-bank-oss/commit/05e4a7d54f7d408f329407b2b496a5b23f6ea12d))

## [0.217.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.216.1...admin-ui-v0.217.0) (2026-08-28)


### Features

* **party:** expose pending approvals in unified inbox ([#7020](https://github.com/JiRaska/open-bank-oss/issues/7020)) ([0445a3e](https://github.com/JiRaska/open-bank-oss/commit/0445a3ec6c9fafc25c3640998b3872cb118aa94b))

## [0.216.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.216.0...admin-ui-v0.216.1) (2026-08-28)


### Bug Fixes

* **admin-ui:** stop duplicate mutations with one single-flight mechanism ([#7290](https://github.com/JiRaska/open-bank-oss/issues/7290)) ([e8eb451](https://github.com/JiRaska/open-bank-oss/commit/e8eb451830bee519499e452494b8486611b4cb7e))

## [0.216.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.215.1...admin-ui-v0.216.0) (2026-08-28)


### Features

* **admin-ui:** expose browser evidence details ([#7505](https://github.com/JiRaska/open-bank-oss/issues/7505)) ([b235637](https://github.com/JiRaska/open-bank-oss/commit/b235637cecd941af11939749573de4fa06111707))

## [0.215.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.215.0...admin-ui-v0.215.1) (2026-08-27)


### Bug Fixes

* **admin-ui:** remove remote font build dependency ([#7490](https://github.com/JiRaska/open-bank-oss/issues/7490)) ([1019b4a](https://github.com/JiRaska/open-bank-oss/commit/1019b4aae75c4bc434ee0b380452c24b9cec7878))

## [0.215.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.214.0...admin-ui-v0.215.0) (2026-08-27)


### Features

* **admin-ui:** correlate browser RUM evidence ([#7482](https://github.com/JiRaska/open-bank-oss/issues/7482)) ([c15addc](https://github.com/JiRaska/open-bank-oss/commit/c15addc8296fd749373e86e3ec6b1d458586df01))

## [0.214.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.213.0...admin-ui-v0.214.0) (2026-08-27)


### Features

* **admin-ui:** surface AI eval assurance ([#7469](https://github.com/JiRaska/open-bank-oss/issues/7469)) ([eff3dc1](https://github.com/JiRaska/open-bank-oss/commit/eff3dc1bc0d70e6359531724e67d9b5db4a668c1))

## [0.213.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.212.0...admin-ui-v0.213.0) (2026-08-27)


### Features

* **admin-ui:** retain browser matrix evidence ([#7449](https://github.com/JiRaska/open-bank-oss/issues/7449)) ([d687627](https://github.com/JiRaska/open-bank-oss/commit/d6876279bccbc94a1ff98ff9940bd6480df4f81e))

## [0.212.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.211.0...admin-ui-v0.212.0) (2026-08-27)


### Features

* **admin-ui:** surface RUM audit freshness ([#7142](https://github.com/JiRaska/open-bank-oss/issues/7142)) ([beb5860](https://github.com/JiRaska/open-bank-oss/commit/beb58603ad6586d91926246c49f0bc3fc005f48f))
* **testing:** retain browser Web Vitals evidence ([#7444](https://github.com/JiRaska/open-bank-oss/issues/7444)) ([fdb3fb4](https://github.com/JiRaska/open-bank-oss/commit/fdb3fb414ad3d2a20ef54309ace0a8202cf5c307))

## [0.211.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.210.0...admin-ui-v0.211.0) (2026-08-27)


### Features

* **admin-ui:** retain performance evidence history ([#7408](https://github.com/JiRaska/open-bank-oss/issues/7408)) ([d9531a3](https://github.com/JiRaska/open-bank-oss/commit/d9531a368141c8ad04aa1f76eecd110e3977d2c9))

## [0.210.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.209.1...admin-ui-v0.210.0) (2026-08-27)


### Features

* **admin-ui:** rotate Prague Explorer duo ([#7389](https://github.com/JiRaska/open-bank-oss/issues/7389)) ([9b7d20c](https://github.com/JiRaska/open-bank-oss/commit/9b7d20ce89033f5191ced3c0fa5980ed26b2a684)), closes [#7385](https://github.com/JiRaska/open-bank-oss/issues/7385)

## [0.209.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.209.0...admin-ui-v0.209.1) (2026-08-27)


### Bug Fixes

* **admin-ui:** keep Explorer head visible ([#7362](https://github.com/JiRaska/open-bank-oss/issues/7362)) ([4bb2f11](https://github.com/JiRaska/open-bank-oss/commit/4bb2f115eba4a9d02ebb97f5286836f28c22ec64)), closes [#7361](https://github.com/JiRaska/open-bank-oss/issues/7361)

## [0.209.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.208.0...admin-ui-v0.209.0) (2026-08-27)


### Features

* **testing:** govern browser synthetic journeys ([#7351](https://github.com/JiRaska/open-bank-oss/issues/7351)) ([1b2747e](https://github.com/JiRaska/open-bank-oss/commit/1b2747e50af53a04fd93f1f660d7ae94991c39b9))

## [0.208.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.207.0...admin-ui-v0.208.0) (2026-08-27)


### Features

* **admin-ui:** surface RUM platform evidence ([#7340](https://github.com/JiRaska/open-bank-oss/issues/7340)) ([03ed9c9](https://github.com/JiRaska/open-bank-oss/commit/03ed9c995d319d9029a686c00678f598c6299084))
* **campaign:** project incentive outcomes ([#7289](https://github.com/JiRaska/open-bank-oss/issues/7289)) ([3a89e9a](https://github.com/JiRaska/open-bank-oss/commit/3a89e9a2c4c809f1bc6edfb155bf3c67bbcebb73))
* **testing:** add admin UI browser synthetic ([#7343](https://github.com/JiRaska/open-bank-oss/issues/7343)) ([4d8e4ef](https://github.com/JiRaska/open-bank-oss/commit/4d8e4ef35d1349cc54ede6fbf6d1953b6368fe26))
* **testing:** expose synthetic runtime prerequisites ([#7332](https://github.com/JiRaska/open-bank-oss/issues/7332)) ([7bd4135](https://github.com/JiRaska/open-bank-oss/commit/7bd4135bf1601a3bf3d875db8d0d4806e1312df7))


### Bug Fixes

* **admin-ui:** expose Explorer brand asset ([#7336](https://github.com/JiRaska/open-bank-oss/issues/7336)) ([e501e48](https://github.com/JiRaska/open-bank-oss/commit/e501e483dea0b6f91daa8e79733d457343d71edd)), closes [#7335](https://github.com/JiRaska/open-bank-oss/issues/7335)
* **admin-ui:** serialize audience lifecycle writes ([#7325](https://github.com/JiRaska/open-bank-oss/issues/7325)) ([94ed998](https://github.com/JiRaska/open-bank-oss/commit/94ed998758eb3bc83272320e54fdc789c4bca498)), closes [#7100](https://github.com/JiRaska/open-bank-oss/issues/7100)

## [0.207.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.206.0...admin-ui-v0.207.0) (2026-08-27)


### Features

* **admin-ui:** add Explorer brand guide ([#7215](https://github.com/JiRaska/open-bank-oss/issues/7215)) ([53d9bad](https://github.com/JiRaska/open-bank-oss/commit/53d9bad38528baae1af961cd11c35e8753082c16))
* **admin-ui:** explain testcontainer lifecycles ([#7322](https://github.com/JiRaska/open-bank-oss/issues/7322)) ([886b77c](https://github.com/JiRaska/open-bank-oss/commit/886b77c528fcb98cc82713d09a192dbb01e86345))
* **admin-ui:** project runtime synthetic performance ([#7298](https://github.com/JiRaska/open-bank-oss/issues/7298)) ([c004a6a](https://github.com/JiRaska/open-bank-oss/commit/c004a6a5cc899d8c2059a41d0711e3fad5602f36))
* **admin-ui:** surface assurance evidence gaps ([#7312](https://github.com/JiRaska/open-bank-oss/issues/7312)) ([9aebaba](https://github.com/JiRaska/open-bank-oss/commit/9aebaba2f00167fb31ee75400b6d06d7b52bb197))


### Bug Fixes

* **regulatory:** complete FINREP and COREP previews ([#7296](https://github.com/JiRaska/open-bank-oss/issues/7296)) ([d387b3e](https://github.com/JiRaska/open-bank-oss/commit/d387b3ea51293416dc15a243d248564c2eeacf84))
* **test-intelligence:** retain named E2E evidence ([#7302](https://github.com/JiRaska/open-bank-oss/issues/7302)) ([61775c0](https://github.com/JiRaska/open-bank-oss/commit/61775c08e61eca5805c04758b6091552374a2db3))


### Performance

* **admin-ui:** self-host operator shell fonts, drop Google Fonts requests ([#7274](https://github.com/JiRaska/open-bank-oss/issues/7274)) ([44dc805](https://github.com/JiRaska/open-bank-oss/commit/44dc8053201a149d0054ded17206c048da5c15cf)), closes [#7184](https://github.com/JiRaska/open-bank-oss/issues/7184)

## [0.206.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.205.1...admin-ui-v0.206.0) (2026-08-27)


### Features

* **admin-ui:** select published incentive offers ([#7255](https://github.com/JiRaska/open-bank-oss/issues/7255)) ([e20d375](https://github.com/JiRaska/open-bank-oss/commit/e20d375b0efdf3c5444e897f21d9adde56383619))

## [0.205.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.205.0...admin-ui-v0.205.1) (2026-08-26)


### Bug Fixes

* **test-intelligence:** verify mobile RUM source contract ([#7241](https://github.com/JiRaska/open-bank-oss/issues/7241)) ([11553c4](https://github.com/JiRaska/open-bank-oss/commit/11553c4c28f21ad4000602f059fe9cd72483ae3a))

## [0.205.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.204.1...admin-ui-v0.205.0) (2026-08-26)


### Features

* **test-intelligence:** expose shadow impact evidence ([#7233](https://github.com/JiRaska/open-bank-oss/issues/7233)) ([964b926](https://github.com/JiRaska/open-bank-oss/commit/964b92633a2f449b43f305f4b4cbfe24ff442acb))

## [0.204.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.204.0...admin-ui-v0.204.1) (2026-08-26)


### Bug Fixes

* **regulatory:** show actual values before first close ([#7228](https://github.com/JiRaska/open-bank-oss/issues/7228)) ([c700d8f](https://github.com/JiRaska/open-bank-oss/commit/c700d8fc091fd2a73547942ea5020d4ee58af959))

## [0.204.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.203.1...admin-ui-v0.204.0) (2026-08-26)


### Features

* **test-intelligence:** retain test definition provenance ([#7211](https://github.com/JiRaska/open-bank-oss/issues/7211)) ([29dc20e](https://github.com/JiRaska/open-bank-oss/commit/29dc20e2c4e6b9c8296416db9f1ecec0bcb99abb))


### Bug Fixes

* **admin-ui:** link unresolved agent eval evidence ([#7217](https://github.com/JiRaska/open-bank-oss/issues/7217)) ([f7417cd](https://github.com/JiRaska/open-bank-oss/commit/f7417cdfd3c433aed5aae64e0993a71010a6dbee))

## [0.203.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.203.0...admin-ui-v0.203.1) (2026-08-26)


### Bug Fixes

* **admin-ui:** keep campaign drafts single-flight ([#7178](https://github.com/JiRaska/open-bank-oss/issues/7178)) ([#7179](https://github.com/JiRaska/open-bank-oss/issues/7179)) ([87b5ba7](https://github.com/JiRaska/open-bank-oss/commit/87b5ba70cba76c1e8b856ddf28f66a57e259c1f1))
* **admin-ui:** meet AA contrast for muted text ([#7182](https://github.com/JiRaska/open-bank-oss/issues/7182)) ([#7183](https://github.com/JiRaska/open-bank-oss/issues/7183)) ([c748318](https://github.com/JiRaska/open-bank-oss/commit/c748318ddad12b18ba60a665d92a7232a1a36d81))
* **admin-ui:** preserve account opening idempotency closes [#7167](https://github.com/JiRaska/open-bank-oss/issues/7167) ([#7168](https://github.com/JiRaska/open-bank-oss/issues/7168)) ([0c444f0](https://github.com/JiRaska/open-bank-oss/commit/0c444f0661db2c51df6b83ef28fc59fb110e0ffe))
* **admin-ui:** prevent duplicate audience drafts ([#7175](https://github.com/JiRaska/open-bank-oss/issues/7175)) ([#7177](https://github.com/JiRaska/open-bank-oss/issues/7177)) ([25f4342](https://github.com/JiRaska/open-bank-oss/commit/25f4342e11751380d0fbffd849999f9b41ff16e9))
* **admin-ui:** prevent duplicate card issuance closes [#7170](https://github.com/JiRaska/open-bank-oss/issues/7170) ([#7171](https://github.com/JiRaska/open-bank-oss/issues/7171)) ([0d1482a](https://github.com/JiRaska/open-bank-oss/commit/0d1482a8b69ab47ae4be83d67bf9135ca072f37c))
* **admin-ui:** prevent duplicate party creation closes [#7165](https://github.com/JiRaska/open-bank-oss/issues/7165) ([#7166](https://github.com/JiRaska/open-bank-oss/issues/7166)) ([9c2bba9](https://github.com/JiRaska/open-bank-oss/commit/9c2bba920e6f587f97ccdc48fc14c91892fe09bd))

## [0.203.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.202.0...admin-ui-v0.203.0) (2026-08-26)


### Features

* **admin-ui:** add regulatory period control ([#7143](https://github.com/JiRaska/open-bank-oss/issues/7143)) ([d628407](https://github.com/JiRaska/open-bank-oss/commit/d628407b42c9a8b53d319369985ec4ea1f8adf24))

## [0.202.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.201.1...admin-ui-v0.202.0) (2026-08-26)


### Features

* **admin-ui:** add test evidence triage ([#7150](https://github.com/JiRaska/open-bank-oss/issues/7150)) ([9ae16ff](https://github.com/JiRaska/open-bank-oss/commit/9ae16ffcc11405048a8d1cef1a75068d9b01a1a7))
* **admin-ui:** show synthetic performance evidence ([#7151](https://github.com/JiRaska/open-bank-oss/issues/7151)) ([a732e20](https://github.com/JiRaska/open-bank-oss/commit/a732e20a95b180bf132d43635f9d8f8e164b1833))

## [0.201.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.201.0...admin-ui-v0.201.1) (2026-08-26)


### Bug Fixes

* **admin-ui:** clarify ICT incident register states ([#7107](https://github.com/JiRaska/open-bank-oss/issues/7107)) ([bdbb144](https://github.com/JiRaska/open-bank-oss/commit/bdbb1442f93a0302fb502b006ac0811ec49ccf62))
* **admin-ui:** guard account lifecycle mutations ([#7113](https://github.com/JiRaska/open-bank-oss/issues/7113)) ([a5f1ef3](https://github.com/JiRaska/open-bank-oss/commit/a5f1ef36603afda324ca39fa1720bfe4c6f67b07))

## [0.201.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.200.0...admin-ui-v0.201.0) (2026-08-26)


### Features

* **testing:** unify governed Test Intelligence evidence ([#7062](https://github.com/JiRaska/open-bank-oss/issues/7062)) ([c95b0be](https://github.com/JiRaska/open-bank-oss/commit/c95b0bec85ae0afee625b872c777490006534faa))


### Bug Fixes

* **admin-ui:** give MetricCard an accessible label, stop the ambiguous getByText('12') ([#7110](https://github.com/JiRaska/open-bank-oss/issues/7110)) ([9873fe2](https://github.com/JiRaska/open-bank-oss/commit/9873fe2441451b727d8c04c698792a9c24e5b0a6))

## [0.200.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.199.3...admin-ui-v0.200.0) (2026-08-26)


### Features

* **libs-testing:** project executed trace contracts ([#7032](https://github.com/JiRaska/open-bank-oss/issues/7032)) ([54a076f](https://github.com/JiRaska/open-bank-oss/commit/54a076fd7760adba467f1b53ddacb67baca73085))

## [0.199.3](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.199.2...admin-ui-v0.199.3) (2026-08-26)


### Bug Fixes

* **admin-ui:** localize product catalog details ([#7055](https://github.com/JiRaska/open-bank-oss/issues/7055)) ([935322e](https://github.com/JiRaska/open-bank-oss/commit/935322e9fd6e285c63cad37ead5d93756f936605))
* **admin-ui:** modernize secure sign-in experience ([#7063](https://github.com/JiRaska/open-bank-oss/issues/7063)) ([c36fcbc](https://github.com/JiRaska/open-bank-oss/commit/c36fcbcb51e5c223ec8ecc204216679ba0b3e975))


### Performance

* **admin-ui:** make party search interruptible ([#7082](https://github.com/JiRaska/open-bank-oss/issues/7082)) ([cf38be0](https://github.com/JiRaska/open-bank-oss/commit/cf38be0d692fc03cafd6bb8d4eccb1194626c57c))

## [0.199.2](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.199.1...admin-ui-v0.199.2) (2026-08-26)


### Bug Fixes

* **finrep:** restore regulatory previews at runtime ([#7043](https://github.com/JiRaska/open-bank-oss/issues/7043)) ([d688dc4](https://github.com/JiRaska/open-bank-oss/commit/d688dc4c3596bf41cf17abf7b161c4f9b6904882))

## [0.199.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.199.0...admin-ui-v0.199.1) (2026-08-26)


### Bug Fixes

* **admin-ui:** contain card dialog focus ([#7059](https://github.com/JiRaska/open-bank-oss/issues/7059)) ([e532230](https://github.com/JiRaska/open-bank-oss/commit/e53223061f2cab0f3458f175097a043e6ece5cc9))
* **admin-ui:** guide product lifecycle changes ([#7052](https://github.com/JiRaska/open-bank-oss/issues/7052)) ([600fb49](https://github.com/JiRaska/open-bank-oss/commit/600fb49657ddaeb1a7083679620b25801cf3d875))

## [0.199.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.198.0...admin-ui-v0.199.0) (2026-08-26)


### Features

* **admin-ui:** retain synthetic run history ([#7022](https://github.com/JiRaska/open-bank-oss/issues/7022)) ([ed7fc07](https://github.com/JiRaska/open-bank-oss/commit/ed7fc0701d382997154766eba2a38e03f7e2be03))


### Bug Fixes

* **admin-ui:** expose campaign action state ([#7013](https://github.com/JiRaska/open-bank-oss/issues/7013)) ([69b05d7](https://github.com/JiRaska/open-bank-oss/commit/69b05d732afcd04f805db35f78080b675d0ecfb9)), closes [#4476](https://github.com/JiRaska/open-bank-oss/issues/4476)
* **admin-ui:** expose journey coverage state ([#7005](https://github.com/JiRaska/open-bank-oss/issues/7005)) ([66a1c94](https://github.com/JiRaska/open-bank-oss/commit/66a1c94cbe693b41cdc1190d4043b35926521575)), closes [#7003](https://github.com/JiRaska/open-bank-oss/issues/7003)
* **finrep:** select immutable reporting periods ([#7001](https://github.com/JiRaska/open-bank-oss/issues/7001)) ([9302207](https://github.com/JiRaska/open-bank-oss/commit/9302207dd94677762283f4a6d87c0fdac5ce0bef))

## [0.198.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.197.1...admin-ui-v0.198.0) (2026-08-26)


### Features

* **flaky-test-hunter:** analyze bounded flake history ([#7009](https://github.com/JiRaska/open-bank-oss/issues/7009)) ([efe51b0](https://github.com/JiRaska/open-bank-oss/commit/efe51b07ab0f03ae6dd227d84ad1b8dae42fe542))

## [0.197.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.197.0...admin-ui-v0.197.1) (2026-08-26)


### Bug Fixes

* **admin-ui:** isolate compliance pack detail action ([#6987](https://github.com/JiRaska/open-bank-oss/issues/6987)) ([d36da51](https://github.com/JiRaska/open-bank-oss/commit/d36da518ad7842ddd40de95919aefe46e749c6fd))
* **flaky-test-hunter:** surface failed evidence ([#6998](https://github.com/JiRaska/open-bank-oss/issues/6998)) ([f849536](https://github.com/JiRaska/open-bank-oss/commit/f8495368790c39002b481e5d3d5c156e85d4744e))

## [0.197.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.196.0...admin-ui-v0.197.0) (2026-08-26)


### Features

* **admin-ui:** govern performance test plans ([#6986](https://github.com/JiRaska/open-bank-oss/issues/6986)) ([052c665](https://github.com/JiRaska/open-bank-oss/commit/052c6651bd0ee822b59959ff11ccc0b6cac1cd3e)), closes [#6985](https://github.com/JiRaska/open-bank-oss/issues/6985)

## [0.196.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.195.0...admin-ui-v0.196.0) (2026-08-26)


### Features

* **customer-edge:** add term deposit journey ([#6838](https://github.com/JiRaska/open-bank-oss/issues/6838)) ([c99828e](https://github.com/JiRaska/open-bank-oss/commit/c99828e110223ceebe63befda471bd9232720fad))


### Bug Fixes

* **admin-ui:** project simulation test evidence ([#6976](https://github.com/JiRaska/open-bank-oss/issues/6976)) ([c6b75b3](https://github.com/JiRaska/open-bank-oss/commit/c6b75b36ecbcbff4da0ebe5082b9f3c689ebb8bb))

## [0.195.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.194.3...admin-ui-v0.195.0) (2026-08-26)


### Features

* **admin-ui:** enrich operator cockpit ([#5905](https://github.com/JiRaska/open-bank-oss/issues/5905)) ([9a2207a](https://github.com/JiRaska/open-bank-oss/commit/9a2207aa5e66797f7f33789df2846da049113a9d))

## [0.194.3](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.194.2...admin-ui-v0.194.3) (2026-08-26)


### Bug Fixes

* **testing:** exclude Testcontainers from Kover agent ([#6900](https://github.com/JiRaska/open-bank-oss/issues/6900)) ([0210451](https://github.com/JiRaska/open-bank-oss/commit/02104514fc6a7d1822a77342b0e918b2b67c4853))

## [0.194.2](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.194.1...admin-ui-v0.194.2) (2026-08-25)


### Bug Fixes

* **admin-ui:** bound gate health API requests ([#6890](https://github.com/JiRaska/open-bank-oss/issues/6890)) ([e1451d2](https://github.com/JiRaska/open-bank-oss/commit/e1451d224bcac3c5bb5fe3388f11412e03f4edce))

## [0.194.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.194.0...admin-ui-v0.194.1) (2026-08-25)


### Bug Fixes

* **admin-ui:** stale client test evidence ([#6836](https://github.com/JiRaska/open-bank-oss/issues/6836)) ([7b2956d](https://github.com/JiRaska/open-bank-oss/commit/7b2956d08755bd85279028dd1e03c1348a74d5c2))

## [0.194.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.193.0...admin-ui-v0.194.0) (2026-08-25)


### Features

* **admin-ui:** expose performance test scope ([#6821](https://github.com/JiRaska/open-bank-oss/issues/6821)) ([2606d03](https://github.com/JiRaska/open-bank-oss/commit/2606d032eeac680c56d155e6083340685130ec10))

## [0.193.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.192.2...admin-ui-v0.193.0) (2026-08-25)


### Features

* **admin-ui:** explain contract verification evidence ([#6801](https://github.com/JiRaska/open-bank-oss/issues/6801)) ([7f78e40](https://github.com/JiRaska/open-bank-oss/commit/7f78e40129344f1d8ed070187973f53a6390160d))

## [0.192.2](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.192.1...admin-ui-v0.192.2) (2026-08-25)


### Bug Fixes

* **admin-ui:** age synthetic job failures ([#6795](https://github.com/JiRaska/open-bank-oss/issues/6795)) ([5d36ac7](https://github.com/JiRaska/open-bank-oss/commit/5d36ac7bc34bf7cfb60af78ba0ac0a22722b0f5f))

## [0.192.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.192.0...admin-ui-v0.192.1) (2026-08-25)


### Bug Fixes

* **admin-ui:** make evidence refresh images unique ([#6785](https://github.com/JiRaska/open-bank-oss/issues/6785)) ([802b775](https://github.com/JiRaska/open-bank-oss/commit/802b775d14d607c028ef1de63fdedbe3a594a273))

## [0.192.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.191.0...admin-ui-v0.192.0) (2026-08-25)


### Features

* **testing:** retain unmeasured perf provenance ([#6782](https://github.com/JiRaska/open-bank-oss/issues/6782)) ([c878fed](https://github.com/JiRaska/open-bank-oss/commit/c878fede297660569fa973c9126255b1dc2a68b3))

## [0.191.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.190.1...admin-ui-v0.191.0) (2026-08-25)


### Features

* **admin-ui:** expose k6 evidence details ([#6774](https://github.com/JiRaska/open-bank-oss/issues/6774)) ([5e18b93](https://github.com/JiRaska/open-bank-oss/commit/5e18b936a28a70f06d15879eab1803cbd9121913))

## [0.190.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.190.0...admin-ui-v0.190.1) (2026-08-25)


### Bug Fixes

* **admin-ui:** retain XML fallback evidence ([#6765](https://github.com/JiRaska/open-bank-oss/issues/6765)) ([af88cb3](https://github.com/JiRaska/open-bank-oss/commit/af88cb3a34eb8d3e59a4f477afeb3b8d6625970f))

## [0.190.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.189.4...admin-ui-v0.190.0) (2026-08-24)


### Features

* **admin-ui:** add testing assurance board ([#6756](https://github.com/JiRaska/open-bank-oss/issues/6756)) ([4edd2c2](https://github.com/JiRaska/open-bank-oss/commit/4edd2c24ae1863f186a9b105735dc615b4dd1082))

## [0.189.4](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.189.3...admin-ui-v0.189.4) (2026-08-24)


### Bug Fixes

* **admin-ui:** retain latest client evidence by kind ([#6748](https://github.com/JiRaska/open-bank-oss/issues/6748)) ([a8711dc](https://github.com/JiRaska/open-bank-oss/commit/a8711dcae9980ea0dcfb3c2f2bd8db05967b9528))

## [0.189.3](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.189.2...admin-ui-v0.189.3) (2026-08-24)


### Bug Fixes

* **admin-ui:** clarify regulatory exports ([#6721](https://github.com/JiRaska/open-bank-oss/issues/6721)) ([63a239d](https://github.com/JiRaska/open-bank-oss/commit/63a239d5f121255380fabcac0b529870562ae44b))

## [0.189.2](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.189.1...admin-ui-v0.189.2) (2026-08-24)


### Bug Fixes

* **admin-ui:** clarify regulatory preview close ([#6718](https://github.com/JiRaska/open-bank-oss/issues/6718)) ([1ba5f99](https://github.com/JiRaska/open-bank-oss/commit/1ba5f990e9d91f5ad0c1d49ce9a985598f65c19d))

## [0.189.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.189.0...admin-ui-v0.189.1) (2026-08-24)


### Bug Fixes

* **admin-ui:** clarify auth error retry ([#6703](https://github.com/JiRaska/open-bank-oss/issues/6703)) ([edf075a](https://github.com/JiRaska/open-bank-oss/commit/edf075a71a43fe9b1f63e9450bc2907201ef748e))

## [0.189.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.188.2...admin-ui-v0.189.0) (2026-08-24)


### Features

* **admin-ui:** consolidate test intelligence ([#6614](https://github.com/JiRaska/open-bank-oss/issues/6614)) ([0c61c39](https://github.com/JiRaska/open-bank-oss/commit/0c61c39ab9d9a5d6cf89e3db861cc6718245e85b))

## [0.188.2](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.188.1...admin-ui-v0.188.2) (2026-08-24)


### Bug Fixes

* **admin-ui:** clarify global error recovery ([#6700](https://github.com/JiRaska/open-bank-oss/issues/6700)) ([0746a2c](https://github.com/JiRaska/open-bank-oss/commit/0746a2c28bd3bc14c49cbf98b79c7bd9e73a0675))

## [0.188.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.188.0...admin-ui-v0.188.1) (2026-08-24)


### Bug Fixes

* **admin-ui:** clarify delegations search ([#6685](https://github.com/JiRaska/open-bank-oss/issues/6685)) ([5dd944c](https://github.com/JiRaska/open-bank-oss/commit/5dd944c4a69490f32bd24c8ed36ecaa16094bcc6))
* **admin-ui:** clarify onboarding filter reset ([#6695](https://github.com/JiRaska/open-bank-oss/issues/6695)) ([73dad5c](https://github.com/JiRaska/open-bank-oss/commit/73dad5cec6ed2856576503acc26d70c8fbd2d702))
* **admin-ui:** clarify swift raw disclosure ([#6694](https://github.com/JiRaska/open-bank-oss/issues/6694)) ([d37352f](https://github.com/JiRaska/open-bank-oss/commit/d37352fe016d1768509c835e5360e8efe9d99e34))

## [0.188.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.187.30...admin-ui-v0.188.0) (2026-08-24)


### Features

* **notification:** expose pending four-eyes approvals via approval inbox ([#6547](https://github.com/JiRaska/open-bank-oss/issues/6547)) ([312a73b](https://github.com/JiRaska/open-bank-oss/commit/312a73b0ddffa4eb834b871d75e93fbd022411f1))


### Bug Fixes

* **admin-ui:** clarify audit search state ([#6681](https://github.com/JiRaska/open-bank-oss/issues/6681)) ([e1248bb](https://github.com/JiRaska/open-bank-oss/commit/e1248bba6b5e426b8c1069e4e7f3b458a2adfd50))
* **admin-ui:** clarify onboarding pagination ([#6680](https://github.com/JiRaska/open-bank-oss/issues/6680)) ([7566192](https://github.com/JiRaska/open-bank-oss/commit/756619256c973ae5952f589bd2c1971bdacd3c8a))
* **admin-ui:** clarify transaction filters ([#6675](https://github.com/JiRaska/open-bank-oss/issues/6675)) ([3cfe015](https://github.com/JiRaska/open-bank-oss/commit/3cfe015120ae8ec167e72dc9cfb9f1ba23b6e4c1))

## [0.187.30](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.187.29...admin-ui-v0.187.30) (2026-08-24)


### Bug Fixes

* **admin-ui:** clarify catalog status control ([#6673](https://github.com/JiRaska/open-bank-oss/issues/6673)) ([85f4619](https://github.com/JiRaska/open-bank-oss/commit/85f4619d15b7ab2620d345ed0cfa4774cc8e7386))
* **admin-ui:** expose catalog row state ([#6674](https://github.com/JiRaska/open-bank-oss/issues/6674)) ([bbe3ddb](https://github.com/JiRaska/open-bank-oss/commit/bbe3ddbd0d772cb05fc45bba28f234a8d8bf7ca3))

## [0.187.29](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.187.28...admin-ui-v0.187.29) (2026-08-24)


### Bug Fixes

* **admin-ui:** clarify audience draft state ([#6668](https://github.com/JiRaska/open-bank-oss/issues/6668)) ([0a3e366](https://github.com/JiRaska/open-bank-oss/commit/0a3e366340b5de9dd6c31e129a7044b5254c9362))
* **admin-ui:** clarify payment creation ([#6667](https://github.com/JiRaska/open-bank-oss/issues/6667)) ([9bc7995](https://github.com/JiRaska/open-bank-oss/commit/9bc79957804666af6b53a53fb7471f7dfe713092))

## [0.187.28](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.187.27...admin-ui-v0.187.28) (2026-08-24)


### Bug Fixes

* **admin-ui:** clarify studio review state ([#6662](https://github.com/JiRaska/open-bank-oss/issues/6662)) ([9c3d61c](https://github.com/JiRaska/open-bank-oss/commit/9c3d61cdc32b5855d06cf264c506dc2e0cca9484))

## [0.187.27](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.187.26...admin-ui-v0.187.27) (2026-08-23)


### Bug Fixes

* **admin-ui:** clarify template controls ([#6658](https://github.com/JiRaska/open-bank-oss/issues/6658)) ([4c4fb80](https://github.com/JiRaska/open-bank-oss/commit/4c4fb80fd6966c7fe228ac079dc75b88e29ad27d))

## [0.187.26](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.187.25...admin-ui-v0.187.26) (2026-08-23)


### Bug Fixes

* **admin-ui:** clarify account controls ([#6654](https://github.com/JiRaska/open-bank-oss/issues/6654)) ([d008c2a](https://github.com/JiRaska/open-bank-oss/commit/d008c2a6df51072b97400fe223cd65c7dd7aadc0))

## [0.187.25](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.187.24...admin-ui-v0.187.25) (2026-08-23)


### Bug Fixes

* **admin-ui:** clarify sanctions disclosure ([#6650](https://github.com/JiRaska/open-bank-oss/issues/6650)) ([f4517da](https://github.com/JiRaska/open-bank-oss/commit/f4517da780b35d5e78f7ba4e8b3e211688ae4b0e))

## [0.187.24](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.187.23...admin-ui-v0.187.24) (2026-08-23)


### Bug Fixes

* **admin-ui:** clarify lending overview tabs ([#6645](https://github.com/JiRaska/open-bank-oss/issues/6645)) ([5dc511d](https://github.com/JiRaska/open-bank-oss/commit/5dc511d9f206598bbe616fb6f4c3e13bd847ed50))

## [0.187.23](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.187.22...admin-ui-v0.187.23) (2026-08-23)


### Bug Fixes

* **admin-ui:** announce feedback loading ([#6640](https://github.com/JiRaska/open-bank-oss/issues/6640)) ([ede70d9](https://github.com/JiRaska/open-bank-oss/commit/ede70d9798a4026a80e59d2d40613a2cae70537c))

## [0.187.22](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.187.21...admin-ui-v0.187.22) (2026-08-23)


### Bug Fixes

* **admin-ui:** mark KYC table busy ([#6636](https://github.com/JiRaska/open-bank-oss/issues/6636)) ([d05546a](https://github.com/JiRaska/open-bank-oss/commit/d05546a5d2fb42afb41b53c23303bdf861034d6a))

## [0.187.21](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.187.20...admin-ui-v0.187.21) (2026-08-23)


### Bug Fixes

* **admin-ui:** clarify party detail actions ([#6631](https://github.com/JiRaska/open-bank-oss/issues/6631)) ([7934ac3](https://github.com/JiRaska/open-bank-oss/commit/7934ac38cc5d8279de34cfd6842306134a9baf05))

## [0.187.20](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.187.19...admin-ui-v0.187.20) (2026-08-23)


### Bug Fixes

* **admin-ui:** announce FinOps allocation loading ([#6627](https://github.com/JiRaska/open-bank-oss/issues/6627)) ([f5b4e33](https://github.com/JiRaska/open-bank-oss/commit/f5b4e3350b8268a851dd5da22574c414136e5d58))

## [0.187.19](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.187.18...admin-ui-v0.187.19) (2026-08-23)


### Bug Fixes

* **admin-ui:** clarify dashboard refresh ([#6619](https://github.com/JiRaska/open-bank-oss/issues/6619)) ([f31eab6](https://github.com/JiRaska/open-bank-oss/commit/f31eab63f884834c5e8e6bdc056095e1298ecfad))

## [0.187.18](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.187.17...admin-ui-v0.187.18) (2026-08-23)


### Bug Fixes

* **admin-ui:** clarify FX refresh controls ([#6605](https://github.com/JiRaska/open-bank-oss/issues/6605)) ([d1db409](https://github.com/JiRaska/open-bank-oss/commit/d1db4099be12d20b8bcf9c25499ca599cba8e56f))
* **admin-ui:** surface test intelligence ([#6606](https://github.com/JiRaska/open-bank-oss/issues/6606)) ([1350b5f](https://github.com/JiRaska/open-bank-oss/commit/1350b5f08beedbda829b7d3f5575978061ef8f54))

## [0.187.17](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.187.16...admin-ui-v0.187.17) (2026-08-23)


### Bug Fixes

* **admin-ui:** clarify delegation refresh ([#6600](https://github.com/JiRaska/open-bank-oss/issues/6600)) ([075cad5](https://github.com/JiRaska/open-bank-oss/commit/075cad571214bca5ef89b182161d7ed8ec71ad1e))

## [0.187.16](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.187.15...admin-ui-v0.187.16) (2026-08-23)


### Bug Fixes

* **admin-ui:** mark onboarding table busy ([#6596](https://github.com/JiRaska/open-bank-oss/issues/6596)) ([1ff329e](https://github.com/JiRaska/open-bank-oss/commit/1ff329e986a472b6e3077ee02e314cd1b3d60c91))

## [0.187.15](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.187.14...admin-ui-v0.187.15) (2026-08-23)


### Bug Fixes

* **admin-ui:** announce onboarding analytics loading ([#6592](https://github.com/JiRaska/open-bank-oss/issues/6592)) ([9cdee3d](https://github.com/JiRaska/open-bank-oss/commit/9cdee3dee1d01ad830cdf8d6d1c513a21524f756))

## [0.187.14](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.187.13...admin-ui-v0.187.14) (2026-08-23)


### Bug Fixes

* **admin-ui:** clarify PID quick create ([#6588](https://github.com/JiRaska/open-bank-oss/issues/6588)) ([427ae44](https://github.com/JiRaska/open-bank-oss/commit/427ae44c470f8ad428aa44c49234d126a51c2b6a))

## [0.187.13](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.187.12...admin-ui-v0.187.13) (2026-08-23)


### Bug Fixes

* **admin-ui:** announce SWIFT detail loading ([#6584](https://github.com/JiRaska/open-bank-oss/issues/6584)) ([1499694](https://github.com/JiRaska/open-bank-oss/commit/149969413bd53a26d7ff2c1c1b3b5244b5bd4205))

## [0.187.12](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.187.11...admin-ui-v0.187.12) (2026-08-23)


### Bug Fixes

* **admin-ui:** clarify catalog actions ([#6578](https://github.com/JiRaska/open-bank-oss/issues/6578)) ([484de21](https://github.com/JiRaska/open-bank-oss/commit/484de2125a53ea2c4766bd1c779f1e0c61979dcd))

## [0.187.11](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.187.10...admin-ui-v0.187.11) (2026-08-23)


### Bug Fixes

* **admin-ui:** clarify parties pagination ([#6574](https://github.com/JiRaska/open-bank-oss/issues/6574)) ([e807981](https://github.com/JiRaska/open-bank-oss/commit/e8079810ab698575ab8d0ac51cd69f8e884d0a8b))

## [0.187.10](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.187.9...admin-ui-v0.187.10) (2026-08-22)


### Bug Fixes

* **admin-ui:** hide day-end clock icons ([#6570](https://github.com/JiRaska/open-bank-oss/issues/6570)) ([9a3d6fd](https://github.com/JiRaska/open-bank-oss/commit/9a3d6fdfd34bb5dbc3cad76713d87b615d866cf7))

## [0.187.9](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.187.8...admin-ui-v0.187.9) (2026-08-22)


### Bug Fixes

* **admin-ui:** clarify security loading state ([#6559](https://github.com/JiRaska/open-bank-oss/issues/6559)) ([08137ae](https://github.com/JiRaska/open-bank-oss/commit/08137ae93ef2b2c332e6f2c981a2dd7031707111))

## [0.187.8](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.187.7...admin-ui-v0.187.8) (2026-08-22)


### Bug Fixes

* **admin-ui:** clarify BCP refresh state ([#6553](https://github.com/JiRaska/open-bank-oss/issues/6553)) ([78b66ca](https://github.com/JiRaska/open-bank-oss/commit/78b66ca3c96b8a434fda5c350b68c0f51b13dd33))

## [0.187.7](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.187.6...admin-ui-v0.187.7) (2026-08-22)


### Bug Fixes

* **admin-ui:** announce flaky finding loading ([#6546](https://github.com/JiRaska/open-bank-oss/issues/6546)) ([1260ff8](https://github.com/JiRaska/open-bank-oss/commit/1260ff849873f4f9c84865bb9a05f9b6459169f7))

## [0.187.6](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.187.5...admin-ui-v0.187.6) (2026-08-22)


### Bug Fixes

* **admin-ui:** announce IAOPS agent loading ([#6539](https://github.com/JiRaska/open-bank-oss/issues/6539)) ([69503d3](https://github.com/JiRaska/open-bank-oss/commit/69503d322c7494f40eb98ca6d59eb9c1f6e5c397))

## [0.187.5](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.187.4...admin-ui-v0.187.5) (2026-08-22)


### Bug Fixes

* **admin-ui:** clarify flaky hunter loading ([#6528](https://github.com/JiRaska/open-bank-oss/issues/6528)) ([82fa7d2](https://github.com/JiRaska/open-bank-oss/commit/82fa7d24fd3c1ec1e9364ee342f9ceca1226150d))

## [0.187.4](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.187.3...admin-ui-v0.187.4) (2026-08-22)


### Bug Fixes

* **admin-ui:** announce IAOPS case loading ([#6525](https://github.com/JiRaska/open-bank-oss/issues/6525)) ([547dd98](https://github.com/JiRaska/open-bank-oss/commit/547dd98f9503ee7e3dd2a0da188f691924d991d7))

## [0.187.3](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.187.2...admin-ui-v0.187.3) (2026-08-22)


### Bug Fixes

* **admin-ui:** announce customer app loading ([#6501](https://github.com/JiRaska/open-bank-oss/issues/6501)) ([4813ffe](https://github.com/JiRaska/open-bank-oss/commit/4813ffeb8f10cbb1f7e1409fb6bc7f728a732250))
* **admin-ui:** clarify agent loading state ([#6514](https://github.com/JiRaska/open-bank-oss/issues/6514)) ([5659ecd](https://github.com/JiRaska/open-bank-oss/commit/5659ecd7a986eec5010e4fd7f6399c07bea6380d))
* **admin-ui:** clarify lending refresh state ([#6454](https://github.com/JiRaska/open-bank-oss/issues/6454)) ([9708073](https://github.com/JiRaska/open-bank-oss/commit/9708073f326488a2637dbd017d5f3966d12490d9))
* **admin-ui:** clarify regulatory preview loading ([#6482](https://github.com/JiRaska/open-bank-oss/issues/6482)) ([551e776](https://github.com/JiRaska/open-bank-oss/commit/551e776aec5236f58cf2b9fe0d49e635d90b4384))


### Security

* **fleet:** resolve 46 open code-scanning findings ([#5302](https://github.com/JiRaska/open-bank-oss/issues/5302)) ([e10a90d](https://github.com/JiRaska/open-bank-oss/commit/e10a90d8a1b518663f5dc86199f18fd41fda9a29))

## [0.187.2](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.187.1...admin-ui-v0.187.2) (2026-08-22)


### Bug Fixes

* **admin-ui:** announce account loading ([#6445](https://github.com/JiRaska/open-bank-oss/issues/6445)) ([5b0168d](https://github.com/JiRaska/open-bank-oss/commit/5b0168d00f81380eb149d5ba98db52477f94d27c))

## [0.187.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.187.0...admin-ui-v0.187.1) (2026-08-22)


### Bug Fixes

* **admin-ui:** clarify card detail loading ([#6439](https://github.com/JiRaska/open-bank-oss/issues/6439)) ([307b5a9](https://github.com/JiRaska/open-bank-oss/commit/307b5a9287acf826d47bc69927c27b510302b080))

## [0.187.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.186.13...admin-ui-v0.187.0) (2026-08-22)


### Features

* **admin-ui:** add evidence-backed Agent Control Room ([#6424](https://github.com/JiRaska/open-bank-oss/issues/6424)) ([02317dd](https://github.com/JiRaska/open-bank-oss/commit/02317ddd2080efa3d6293999b39c3e1099fb009b))

## [0.186.13](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.186.12...admin-ui-v0.186.13) (2026-08-22)


### Bug Fixes

* **admin-ui:** clarify payment refresh state ([#6430](https://github.com/JiRaska/open-bank-oss/issues/6430)) ([78e25c7](https://github.com/JiRaska/open-bank-oss/commit/78e25c73e6b876b399766055f65206c4e93b6eef))

## [0.186.12](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.186.11...admin-ui-v0.186.12) (2026-08-22)


### Bug Fixes

* **admin-ui:** clarify transaction search state ([#6422](https://github.com/JiRaska/open-bank-oss/issues/6422)) ([29a9ef0](https://github.com/JiRaska/open-bank-oss/commit/29a9ef02b3b27263c55843dc50a39836e5b5c0a6))

## [0.186.11](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.186.10...admin-ui-v0.186.11) (2026-08-22)


### Bug Fixes

* **admin-ui:** clarify fraud refresh state ([#6408](https://github.com/JiRaska/open-bank-oss/issues/6408)) ([cd11d5e](https://github.com/JiRaska/open-bank-oss/commit/cd11d5e794079221fd6eafcd0c9f7e561537c08d))

## [0.186.10](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.186.9...admin-ui-v0.186.10) (2026-08-22)


### Bug Fixes

* **admin-ui:** announce disputes loading ([#6401](https://github.com/JiRaska/open-bank-oss/issues/6401)) ([bc1877a](https://github.com/JiRaska/open-bank-oss/commit/bc1877a421bd3acff5296ff579b90b5cadddc0a1))

## [0.186.9](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.186.8...admin-ui-v0.186.9) (2026-08-22)


### Bug Fixes

* **admin-ui:** clarify fee refresh state ([#6397](https://github.com/JiRaska/open-bank-oss/issues/6397)) ([6c486ed](https://github.com/JiRaska/open-bank-oss/commit/6c486ed0397cba2793ca127928de1d541935010f))

## [0.186.8](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.186.7...admin-ui-v0.186.8) (2026-08-22)


### Bug Fixes

* **admin-ui:** announce interest loading ([#6393](https://github.com/JiRaska/open-bank-oss/issues/6393)) ([5b326e3](https://github.com/JiRaska/open-bank-oss/commit/5b326e3a16d2d452d72f1f3951885f7329d84e57))

## [0.186.7](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.186.6...admin-ui-v0.186.7) (2026-08-22)


### Bug Fixes

* **admin-ui:** clarify incident refresh state ([#6389](https://github.com/JiRaska/open-bank-oss/issues/6389)) ([c35b70f](https://github.com/JiRaska/open-bank-oss/commit/c35b70f81cfe9ae388b4e3770dc293a4e00a708c))

## [0.186.6](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.186.5...admin-ui-v0.186.6) (2026-08-22)


### Bug Fixes

* **admin-ui:** announce clearing loading ([#6385](https://github.com/JiRaska/open-bank-oss/issues/6385)) ([5cb876a](https://github.com/JiRaska/open-bank-oss/commit/5cb876a89cc47824691c07018c9f85df8bdf9f80))

## [0.186.5](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.186.4...admin-ui-v0.186.5) (2026-08-22)


### Bug Fixes

* **admin-ui:** announce standing orders loading ([#6375](https://github.com/JiRaska/open-bank-oss/issues/6375)) ([90e622f](https://github.com/JiRaska/open-bank-oss/commit/90e622fc20a321dd89c79ee69b9a2bc41c6dc712))

## [0.186.4](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.186.3...admin-ui-v0.186.4) (2026-08-22)


### Bug Fixes

* **admin-ui:** clarify inventory refresh state ([#6372](https://github.com/JiRaska/open-bank-oss/issues/6372)) ([f15574d](https://github.com/JiRaska/open-bank-oss/commit/f15574da6530efde7107e59d033701151a2f57b4))

## [0.186.3](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.186.2...admin-ui-v0.186.3) (2026-08-22)


### Bug Fixes

* **admin-ui:** clarify onboarding refresh state ([#6362](https://github.com/JiRaska/open-bank-oss/issues/6362)) ([21b10d6](https://github.com/JiRaska/open-bank-oss/commit/21b10d67155caea392c92093cff08f3eb346b4ce))

## [0.186.2](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.186.1...admin-ui-v0.186.2) (2026-08-22)


### Bug Fixes

* **admin-ui:** name identity cases refresh ([#6359](https://github.com/JiRaska/open-bank-oss/issues/6359)) ([13756dd](https://github.com/JiRaska/open-bank-oss/commit/13756dd2273f3ea55507971983aa6971523ffaa4))

## [0.186.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.186.0...admin-ui-v0.186.1) (2026-08-22)


### Bug Fixes

* **admin-ui:** clarify template refresh state ([#6352](https://github.com/JiRaska/open-bank-oss/issues/6352)) ([46ed002](https://github.com/JiRaska/open-bank-oss/commit/46ed002d691c50fe723e28f901fb4a51f17f9a8b))

## [0.186.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.185.1...admin-ui-v0.186.0) (2026-08-22)


### Features

* **admin-ui:** resolve KYC parties and charter-back approval identity ([#6009](https://github.com/JiRaska/open-bank-oss/issues/6009)) ([e7155f4](https://github.com/JiRaska/open-bank-oss/commit/e7155f4b94f83458f8595a2fbbde893cd4fd385f))


### Bug Fixes

* **admin-ui:** clarify IAOPS refresh state ([#6340](https://github.com/JiRaska/open-bank-oss/issues/6340)) ([3782857](https://github.com/JiRaska/open-bank-oss/commit/37828576788fbf8a5fd9e7c4de3a4a5a1134ac23))
* **admin-ui:** clarify lending refresh state ([#6342](https://github.com/JiRaska/open-bank-oss/issues/6342)) ([0ca2c29](https://github.com/JiRaska/open-bank-oss/commit/0ca2c290ebee1e9cca4bf9c5d64f920e48ee0e17))

## [0.185.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.185.0...admin-ui-v0.185.1) (2026-08-21)


### Bug Fixes

* **admin-ui:** clarify parties refresh state ([#6329](https://github.com/JiRaska/open-bank-oss/issues/6329)) ([9afd454](https://github.com/JiRaska/open-bank-oss/commit/9afd4540dd059e19e0445f2f0bd52d2193edbb3a))
* **admin-ui:** clarify SWIFT refresh state ([#6317](https://github.com/JiRaska/open-bank-oss/issues/6317)) ([c7f553d](https://github.com/JiRaska/open-bank-oss/commit/c7f553d4915798abc084a883c200451d4743a5e2))

## [0.185.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.184.5...admin-ui-v0.185.0) (2026-08-21)


### Features

* **sepa-instant:** expose pending four-eyes approvals via approval inbox ([#5694](https://github.com/JiRaska/open-bank-oss/issues/5694)) ([89c5631](https://github.com/JiRaska/open-bank-oss/commit/89c5631f9b07a4ea63383979e5ad950e1a337deb))


### Bug Fixes

* **admin-ui:** clarify cards refresh state ([#6280](https://github.com/JiRaska/open-bank-oss/issues/6280)) ([63efc05](https://github.com/JiRaska/open-bank-oss/commit/63efc055cb7cf78b2c2040081abc9213c0fe25e9))
* **admin-ui:** clarify infrastructure refresh ([#6281](https://github.com/JiRaska/open-bank-oss/issues/6281)) ([659d816](https://github.com/JiRaska/open-bank-oss/commit/659d81601a9943259bb1e31408cdc63556150d71))
* **admin-ui:** clarify notifications refresh state ([#6291](https://github.com/JiRaska/open-bank-oss/issues/6291)) ([a5017af](https://github.com/JiRaska/open-bank-oss/commit/a5017af17c535a997c31729eb8980d1b66bd7445))
* **admin-ui:** clarify onboarding analytics refresh ([#6301](https://github.com/JiRaska/open-bank-oss/issues/6301)) ([10d00eb](https://github.com/JiRaska/open-bank-oss/commit/10d00ebe38603b43efa9203a053a86bc3f4e488f))
* **admin-ui:** clarify payments refresh state ([#6285](https://github.com/JiRaska/open-bank-oss/issues/6285)) ([90de3f2](https://github.com/JiRaska/open-bank-oss/commit/90de3f2c3169409295525d9e38638e2c6df6eaac))
* **admin-ui:** clarify PID refresh state ([#6306](https://github.com/JiRaska/open-bank-oss/issues/6306)) ([8869a8b](https://github.com/JiRaska/open-bank-oss/commit/8869a8b53198ff2db115af068693d91e6640b967))
* **admin-ui:** clarify SCT refresh state ([#6288](https://github.com/JiRaska/open-bank-oss/issues/6288)) ([2cb47ac](https://github.com/JiRaska/open-bank-oss/commit/2cb47ac4d50760a12635b9fe4545332704819cf3))
* **admin-ui:** clarify SDD refresh state ([#6302](https://github.com/JiRaska/open-bank-oss/issues/6302)) ([01950ad](https://github.com/JiRaska/open-bank-oss/commit/01950ad24f042f4898b1e3d7090fdca4b8774c23))
* **admin-ui:** clarify security refresh state ([#6295](https://github.com/JiRaska/open-bank-oss/issues/6295)) ([d80849b](https://github.com/JiRaska/open-bank-oss/commit/d80849b40356f15d10b9495972c0fa02444c016d))
* **admin-ui:** clarify system health refresh ([#6282](https://github.com/JiRaska/open-bank-oss/issues/6282)) ([9546b35](https://github.com/JiRaska/open-bank-oss/commit/9546b358b57c3e6dce13f4936798e9dd6f4ba3b5))
* **admin-ui:** resolve the repo-fixable prod-readiness NO-GO causes (contract tests, undeployed component) ([#5896](https://github.com/JiRaska/open-bank-oss/issues/5896)) ([ab19734](https://github.com/JiRaska/open-bank-oss/commit/ab197343f09969b00b78cc1b4bd12fac97535aeb))

## [0.184.5](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.184.4...admin-ui-v0.184.5) (2026-08-21)


### Bug Fixes

* **admin-ui:** expose readiness refresh state ([#6210](https://github.com/JiRaska/open-bank-oss/issues/6210)) ([217889e](https://github.com/JiRaska/open-bank-oss/commit/217889e93ddf66f2e742979f3bdcefff37e11d31))
* **admin-ui:** prevent overlapping KYC searches ([#6254](https://github.com/JiRaska/open-bank-oss/issues/6254)) ([5a670fb](https://github.com/JiRaska/open-bank-oss/commit/5a670fb920afe4c847cf2b1e0c7df935c756d164))
* **admin-ui:** scope agent proposal history ([#6247](https://github.com/JiRaska/open-bank-oss/issues/6247)) ([c4c9b3a](https://github.com/JiRaska/open-bank-oss/commit/c4c9b3a37a0fc375d9152c3f293f544ce6b76b48))

## [0.184.4](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.184.3...admin-ui-v0.184.4) (2026-08-21)


### Bug Fixes

* **admin-ui:** export BFF traces by preloading the OTel SDK ([#6228](https://github.com/JiRaska/open-bank-oss/issues/6228)) ([0f21e7c](https://github.com/JiRaska/open-bank-oss/commit/0f21e7c053ca56c38784ede4c2f1ed5c2cfb3e65))
* **admin-ui:** expose feedback refresh state ([#6190](https://github.com/JiRaska/open-bank-oss/issues/6190)) ([f85d512](https://github.com/JiRaska/open-bank-oss/commit/f85d5125fd5cc1683d0a9543478d6bd13aa2c099))
* **admin-ui:** prevent overlapping party refreshes ([#6229](https://github.com/JiRaska/open-bank-oss/issues/6229)) ([ce55de6](https://github.com/JiRaska/open-bank-oss/commit/ce55de6943678a7609840e0faebf1611631509d5))
* **governance:** reflect KMS audit anchors ([#6186](https://github.com/JiRaska/open-bank-oss/issues/6186)) ([dc749c8](https://github.com/JiRaska/open-bank-oss/commit/dc749c8c3a6ff98e0004b736c788effe4d5b963d))

## [0.184.3](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.184.2...admin-ui-v0.184.3) (2026-08-21)


### Bug Fixes

* **admin-ui:** localize feedback timestamps ([#6172](https://github.com/JiRaska/open-bank-oss/issues/6172)) ([2f58e37](https://github.com/JiRaska/open-bank-oss/commit/2f58e370e529d225b2741e7c03279a262012529a))

## [0.184.2](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.184.1...admin-ui-v0.184.2) (2026-08-21)


### Bug Fixes

* **admin-ui:** externalise the OTel packages or the tracing emits nothing ([#6164](https://github.com/JiRaska/open-bank-oss/issues/6164)) ([abb58a2](https://github.com/JiRaska/open-bank-oss/commit/abb58a27ae4b12ede50308edc05bc4e750819dc8)), closes [#5735](https://github.com/JiRaska/open-bank-oss/issues/5735)
* **admin-ui:** give each balance verdict its own export-block message ([#6167](https://github.com/JiRaska/open-bank-oss/issues/6167)) ([88936e5](https://github.com/JiRaska/open-bank-oss/commit/88936e596d20da8f672d8201f53e1efe1b9dbac5)), closes [#6011](https://github.com/JiRaska/open-bank-oss/issues/6011) [#6163](https://github.com/JiRaska/open-bank-oss/issues/6163)

## [0.184.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.184.0...admin-ui-v0.184.1) (2026-08-21)


### Bug Fixes

* **admin-ui:** localize delegation timestamps ([#6159](https://github.com/JiRaska/open-bank-oss/issues/6159)) ([c3b3f12](https://github.com/JiRaska/open-bank-oss/commit/c3b3f120ed30bca18bcdf12c9e348c80750d4bb4))

## [0.184.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.183.6...admin-ui-v0.184.0) (2026-08-21)


### Features

* **admin-ui:** trace the BFF, the one service in the fleet with no spans ([#6153](https://github.com/JiRaska/open-bank-oss/issues/6153)) ([e4c1c5b](https://github.com/JiRaska/open-bank-oss/commit/e4c1c5b06c47b37928f8f4d5602225b1c740e18d))

## [0.183.6](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.183.5...admin-ui-v0.183.6) (2026-08-21)


### Bug Fixes

* **admin-ui:** mark fx config preview-only ([#6152](https://github.com/JiRaska/open-bank-oss/issues/6152)) ([d7a62b3](https://github.com/JiRaska/open-bank-oss/commit/d7a62b31869536b43a1b8bac530e55baaac1c702))

## [0.183.5](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.183.4...admin-ui-v0.183.5) (2026-08-21)


### Performance

* **admin-ui:** parallelize finops agents ([#6143](https://github.com/JiRaska/open-bank-oss/issues/6143)) ([caa15fa](https://github.com/JiRaska/open-bank-oss/commit/caa15faa3334132f15c89fb0c1bbb82baaebf2bf))

## [0.183.4](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.183.3...admin-ui-v0.183.4) (2026-08-21)


### Bug Fixes

* **admin-ui:** localize dora incident timestamps ([#6139](https://github.com/JiRaska/open-bank-oss/issues/6139)) ([daa660c](https://github.com/JiRaska/open-bank-oss/commit/daa660c4bb0a2d339334265330449880ee76ac53))

## [0.183.3](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.183.2...admin-ui-v0.183.3) (2026-08-21)


### Performance

* **admin-ui:** bound finops cost refresh ([#6135](https://github.com/JiRaska/open-bank-oss/issues/6135)) ([65bca51](https://github.com/JiRaska/open-bank-oss/commit/65bca5182774ff036b2358674d4e588b52ba0de0))

## [0.183.2](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.183.1...admin-ui-v0.183.2) (2026-08-21)


### Bug Fixes

* **admin-ui:** align notification route RBAC ([#6131](https://github.com/JiRaska/open-bank-oss/issues/6131)) ([b11a3e1](https://github.com/JiRaska/open-bank-oss/commit/b11a3e137c60321dcef551f55f2b782992ccc830))

## [0.183.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.183.0...admin-ui-v0.183.1) (2026-08-21)


### Bug Fixes

* **admin-ui:** clarify finops budget state ([#6127](https://github.com/JiRaska/open-bank-oss/issues/6127)) ([7dccef6](https://github.com/JiRaska/open-bank-oss/commit/7dccef65feab5ce25a75674fa0f9e51a3aba770c))

## [0.183.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.182.9...admin-ui-v0.183.0) (2026-08-21)


### Features

* **admin-ui:** resolve accounts by party ([#6123](https://github.com/JiRaska/open-bank-oss/issues/6123)) ([18a3451](https://github.com/JiRaska/open-bank-oss/commit/18a3451b59455b45a0b22ae47a22715f4215c8fd))

## [0.182.9](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.182.8...admin-ui-v0.182.9) (2026-08-21)


### Bug Fixes

* **admin-ui:** gate lending advance action ([#6118](https://github.com/JiRaska/open-bank-oss/issues/6118)) ([cdce9e7](https://github.com/JiRaska/open-bank-oss/commit/cdce9e75f8230da8cf4b1913441da632bac01d3d))

## [0.182.8](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.182.7...admin-ui-v0.182.8) (2026-08-21)


### Bug Fixes

* **admin-ui:** align approval inbox rbac ([#6114](https://github.com/JiRaska/open-bank-oss/issues/6114)) ([0c6e5a7](https://github.com/JiRaska/open-bank-oss/commit/0c6e5a7e235f8a97248a5d0a550479960e4122eb))

## [0.182.7](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.182.6...admin-ui-v0.182.7) (2026-08-20)


### Bug Fixes

* **admin-ui:** align agent workflow rbac ([#6110](https://github.com/JiRaska/open-bank-oss/issues/6110)) ([c090762](https://github.com/JiRaska/open-bank-oss/commit/c090762ded58b386d6a47239a0d548839c0669cb))

## [0.182.6](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.182.5...admin-ui-v0.182.6) (2026-08-20)


### Bug Fixes

* **admin-ui:** align identity case rbac ([#6106](https://github.com/JiRaska/open-bank-oss/issues/6106)) ([eb51a40](https://github.com/JiRaska/open-bank-oss/commit/eb51a40e46753e14d9186259933ce2d1f359f3db))

## [0.182.5](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.182.4...admin-ui-v0.182.5) (2026-08-20)


### Bug Fixes

* **admin-ui:** align campaign workflow rbac ([#6102](https://github.com/JiRaska/open-bank-oss/issues/6102)) ([5dfc00b](https://github.com/JiRaska/open-bank-oss/commit/5dfc00b6c5d09307ed1d806d530170769092f65f))

## [0.182.4](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.182.3...admin-ui-v0.182.4) (2026-08-20)


### Bug Fixes

* **admin-ui:** align audience workflow rbac ([#6097](https://github.com/JiRaska/open-bank-oss/issues/6097)) ([10f617a](https://github.com/JiRaska/open-bank-oss/commit/10f617a1ffae9694accdc1c275ba199a1f219033))

## [0.182.3](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.182.2...admin-ui-v0.182.3) (2026-08-20)


### Bug Fixes

* **admin-ui:** align lending compliance rbac ([#6093](https://github.com/JiRaska/open-bank-oss/issues/6093)) ([3829353](https://github.com/JiRaska/open-bank-oss/commit/38293539624d87ebf38445965fa24905211dde8e))

## [0.182.2](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.182.1...admin-ui-v0.182.2) (2026-08-20)


### Bug Fixes

* **admin-ui:** remove fake AML scan action ([#6079](https://github.com/JiRaska/open-bank-oss/issues/6079)) ([3924b65](https://github.com/JiRaska/open-bank-oss/commit/3924b6555b44f313fdc03227be53b850ed849ad1))

## [0.182.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.182.0...admin-ui-v0.182.1) (2026-08-20)


### Bug Fixes

* **admin-ui:** align account lifecycle permissions ([#6064](https://github.com/JiRaska/open-bank-oss/issues/6064)) ([15dd727](https://github.com/JiRaska/open-bank-oss/commit/15dd7273d9d87b39dd21ef77355c8adf89744304))
* **admin-ui:** align sanctions action permissions ([#6065](https://github.com/JiRaska/open-bank-oss/issues/6065)) ([bd889cc](https://github.com/JiRaska/open-bank-oss/commit/bd889cccb52767e65df38cb4c5458ab801df6e21))
* **admin-ui:** clarify closing controls ([#6060](https://github.com/JiRaska/open-bank-oss/issues/6060)) ([a494a4c](https://github.com/JiRaska/open-bank-oss/commit/a494a4c1d01ade9eb346d56e2488b14eebff0803))
* **admin-ui:** gate devops hitl decisions ([#6074](https://github.com/JiRaska/open-bank-oss/issues/6074)) ([79288f7](https://github.com/JiRaska/open-bank-oss/commit/79288f755dd08a38c5e74f507df56fb6c0f75dce))

## [0.182.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.181.0...admin-ui-v0.182.0) (2026-08-20)


### Features

* **admin-ui:** clarify cloud architecture controls ([#6021](https://github.com/JiRaska/open-bank-oss/issues/6021)) ([8c435e3](https://github.com/JiRaska/open-bank-oss/commit/8c435e3ce324d69f6fc2b7705f233742f031655d))
* **admin-ui:** clarify infrastructure topology controls ([#6025](https://github.com/JiRaska/open-bank-oss/issues/6025)) ([3cbd8bb](https://github.com/JiRaska/open-bank-oss/commit/3cbd8bb2d2206cde993441e16db0aa4fc1ab86b4))
* **admin-ui:** clarify trace explorer controls ([#6028](https://github.com/JiRaska/open-bank-oss/issues/6028)) ([39b4fdd](https://github.com/JiRaska/open-bank-oss/commit/39b4fdd621a16aceefbf9b68e647f9e551a903f8))


### Bug Fixes

* **admin-ui:** clarify sanctions controls ([#6042](https://github.com/JiRaska/open-bank-oss/issues/6042)) ([5baba8f](https://github.com/JiRaska/open-bank-oss/commit/5baba8f8017ecba10a5e79000635cd3c922ebbd7))

## [0.181.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.180.0...admin-ui-v0.181.0) (2026-08-20)


### Features

* **admin-ui:** clarify cluster topology controls ([#6007](https://github.com/JiRaska/open-bank-oss/issues/6007)) ([4919bf5](https://github.com/JiRaska/open-bank-oss/commit/4919bf50f1b748c67d8f14042d4db79190bbb807))
* **admin-ui:** distinguish trace states and block incomplete regulatory exports ([#5988](https://github.com/JiRaska/open-bank-oss/issues/5988)) ([9133ca7](https://github.com/JiRaska/open-bank-oss/commit/9133ca7fb9eea671ad75fdff3fc763ac0455e952)), closes [#5904](https://github.com/JiRaska/open-bank-oss/issues/5904)

## [0.180.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.179.0...admin-ui-v0.180.0) (2026-08-20)


### Features

* **admin-ui:** clarify service map controls ([#6000](https://github.com/JiRaska/open-bank-oss/issues/6000)) ([798ec15](https://github.com/JiRaska/open-bank-oss/commit/798ec153da9ee5bfed7bee9d3d1d17aa3619497d))

## [0.179.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.178.0...admin-ui-v0.179.0) (2026-08-20)


### Features

* **admin-ui:** clarify lineage controls ([#5984](https://github.com/JiRaska/open-bank-oss/issues/5984)) ([91d553d](https://github.com/JiRaska/open-bank-oss/commit/91d553d96a2cb625debf4e5150bcf62fdc8216fd))

## [0.178.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.177.0...admin-ui-v0.178.0) (2026-08-20)


### Features

* **admin-ui:** clarify approval decision controls ([#5976](https://github.com/JiRaska/open-bank-oss/issues/5976)) ([2ab1ac1](https://github.com/JiRaska/open-bank-oss/commit/2ab1ac143dc1712949c5937587a8ffbdde511963))
* **admin-ui:** improve API catalog discovery ([#5964](https://github.com/JiRaska/open-bank-oss/issues/5964)) ([5e42849](https://github.com/JiRaska/open-bank-oss/commit/5e42849023316e4a8aedee4ec7f87f7b52c2213f))

## [0.177.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.176.0...admin-ui-v0.177.0) (2026-08-20)


### Features

* **admin-ui:** clarify BPMN process controls ([#5955](https://github.com/JiRaska/open-bank-oss/issues/5955)) ([d40acf5](https://github.com/JiRaska/open-bank-oss/commit/d40acf5244b02e3e48c4b07506f5f6ea46cb3410))

## [0.176.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.175.0...admin-ui-v0.176.0) (2026-08-20)


### Features

* **admin-ui:** filter service documentation ([#5945](https://github.com/JiRaska/open-bank-oss/issues/5945)) ([7227681](https://github.com/JiRaska/open-bank-oss/commit/722768181381e1b9d451d98a1d3fb9d10e1e44b1))


### Bug Fixes

* **admin-ui:** expose identity case action state ([#5921](https://github.com/JiRaska/open-bank-oss/issues/5921)) ([2544f38](https://github.com/JiRaska/open-bank-oss/commit/2544f3899af0be15114b7d09e4aa38f0d2169f14))
* **admin-ui:** expose service config state ([#5930](https://github.com/JiRaska/open-bank-oss/issues/5930)) ([0d5584e](https://github.com/JiRaska/open-bank-oss/commit/0d5584edcfbe0598c544cc4a96fed5453ca7c70a))
* **admin-ui:** expose system agent tool state ([#5927](https://github.com/JiRaska/open-bank-oss/issues/5927)) ([52e482a](https://github.com/JiRaska/open-bank-oss/commit/52e482a4d85f709cba038b4c9c1f76d2d2276244))
* **admin-ui:** label code quality controls ([#5942](https://github.com/JiRaska/open-bank-oss/issues/5942)) ([db6aa47](https://github.com/JiRaska/open-bank-oss/commit/db6aa47c9a87534ac1001ae20a8a89708a731961))

## [0.175.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.174.1...admin-ui-v0.175.0) (2026-08-20)


### Features

* **copilot:** add model-based content-safety guardrail (Llama Guard) ([#5670](https://github.com/JiRaska/open-bank-oss/issues/5670)) ([e62a476](https://github.com/JiRaska/open-bank-oss/commit/e62a47656c403c9e9fcb608207313ec3e9c61a86))


### Bug Fixes

* **admin-ui:** label consent lookup actions ([#5916](https://github.com/JiRaska/open-bank-oss/issues/5916)) ([49607d0](https://github.com/JiRaska/open-bank-oss/commit/49607d0ffd1ec145a8788e6a36e5d7bc70264593))

## [0.174.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.174.0...admin-ui-v0.174.1) (2026-08-20)


### Bug Fixes

* **admin-ui:** expose AML scan state ([#5909](https://github.com/JiRaska/open-bank-oss/issues/5909)) ([8e1c904](https://github.com/JiRaska/open-bank-oss/commit/8e1c904a83b3a1a5ed2d1bda0e1d69dd2757dfcc))
* **admin-ui:** label security severity filters ([#5910](https://github.com/JiRaska/open-bank-oss/issues/5910)) ([5d35317](https://github.com/JiRaska/open-bank-oss/commit/5d35317efcf5fee2589dbd0bc9fab6f5906e217d))

## [0.174.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.173.2...admin-ui-v0.174.0) (2026-08-20)


### Features

* **case-coordinator:** isolate incident shadow pilot ([#5861](https://github.com/JiRaska/open-bank-oss/issues/5861)) ([c78a10d](https://github.com/JiRaska/open-bank-oss/commit/c78a10d78732c186c390382aed5c7e6e36d0e777))
* **sepa-payment:** expose pending four-eyes approvals via approval inbox ([#5679](https://github.com/JiRaska/open-bank-oss/issues/5679)) ([#5691](https://github.com/JiRaska/open-bank-oss/issues/5691)) ([dc737f5](https://github.com/JiRaska/open-bank-oss/commit/dc737f572a2dc368231d255ec4741137e6cd5531))


### Bug Fixes

* **admin-ui:** expose onboarding stage filter state ([#5876](https://github.com/JiRaska/open-bank-oss/issues/5876)) ([7feecf9](https://github.com/JiRaska/open-bank-oss/commit/7feecf9baa52f317b8e0e620743ebd06448312a4))
* **admin-ui:** label agent dock controls ([#5852](https://github.com/JiRaska/open-bank-oss/issues/5852)) ([fce3954](https://github.com/JiRaska/open-bank-oss/commit/fce39542b5559e5c18ee0f8eccb487e27334246d))
* **admin-ui:** label party detail tabs ([#5871](https://github.com/JiRaska/open-bank-oss/issues/5871)) ([d821d41](https://github.com/JiRaska/open-bank-oss/commit/d821d419a9e32b14f598408b1dd50606ecef51ae))
* **admin-ui:** label payment detail disclosure ([#5865](https://github.com/JiRaska/open-bank-oss/issues/5865)) ([c0210ac](https://github.com/JiRaska/open-bank-oss/commit/c0210ac0aa23c18b8024d9e898e0ff7847844163))
* **admin-ui:** label payment scope tabs ([#5856](https://github.com/JiRaska/open-bank-oss/issues/5856)) ([24265a2](https://github.com/JiRaska/open-bank-oss/commit/24265a21d1f9f24e9ee4dd7965bdca14ccc6e110))
* **admin-ui:** label ProcessView controls ([#5854](https://github.com/JiRaska/open-bank-oss/issues/5854)) ([5e24405](https://github.com/JiRaska/open-bank-oss/commit/5e244059b55027e0143eb14d18b254da1c665a41))
* **admin-ui:** label product detail tabs ([#5863](https://github.com/JiRaska/open-bank-oss/issues/5863)) ([947d29f](https://github.com/JiRaska/open-bank-oss/commit/947d29f1229d6858aaba0b86f1d7059ab819fab5))
* **admin-ui:** name catalog actions ([#5840](https://github.com/JiRaska/open-bank-oss/issues/5840)) ([c1a92e0](https://github.com/JiRaska/open-bank-oss/commit/c1a92e056b608b0533c9bec6d6a4c8f258beccb5))
* **admin-ui:** name document row actions ([#5834](https://github.com/JiRaska/open-bank-oss/issues/5834)) ([52a9541](https://github.com/JiRaska/open-bank-oss/commit/52a9541d05889415ced3b7b7abc7ad10cd6f9d0e))

## [0.173.2](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.173.1...admin-ui-v0.173.2) (2026-08-20)


### Bug Fixes

* **admin-ui:** complete settings tab semantics ([#5821](https://github.com/JiRaska/open-bank-oss/issues/5821)) ([3195d9d](https://github.com/JiRaska/open-bank-oss/commit/3195d9db26c3f2a16366e92cf651bf3d93826d15))

## [0.173.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.173.0...admin-ui-v0.173.1) (2026-08-20)


### Bug Fixes

* **admin-ui:** respect locale in shared displays ([#5807](https://github.com/JiRaska/open-bank-oss/issues/5807)) ([d0ec7a9](https://github.com/JiRaska/open-bank-oss/commit/d0ec7a977b4eabb45ec222ffbc8166c5a759e4d8))

## [0.173.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.172.3...admin-ui-v0.173.0) (2026-08-20)


### Features

* **admin-ui:** distinguish governance controls from autonomy ([#5805](https://github.com/JiRaska/open-bank-oss/issues/5805)) ([9a1a8c1](https://github.com/JiRaska/open-bank-oss/commit/9a1a8c1c8b64aa484fcc20e073cbb08eabe6effc))


### Bug Fixes

* **admin-ui:** expose FX tab state ([#5810](https://github.com/JiRaska/open-bank-oss/issues/5810)) ([4019caa](https://github.com/JiRaska/open-bank-oss/commit/4019caa48353f6fd57d5bc3ba8972bf6f313762f))

## [0.172.3](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.172.2...admin-ui-v0.172.3) (2026-08-20)


### Bug Fixes

* **admin-ui:** expose unwired approval queues ([#5804](https://github.com/JiRaska/open-bank-oss/issues/5804)) ([15cb73a](https://github.com/JiRaska/open-bank-oss/commit/15cb73a15cd9f7989f4c74c914d15bcb914e5b53))

## [0.172.2](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.172.1...admin-ui-v0.172.2) (2026-08-20)


### Bug Fixes

* **admin-ui:** clarify AIOps navigation state ([#5796](https://github.com/JiRaska/open-bank-oss/issues/5796)) ([f952539](https://github.com/JiRaska/open-bank-oss/commit/f9525395fc211da4b18f07714af74104cb6cc664))

## [0.172.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.172.0...admin-ui-v0.172.1) (2026-08-20)


### Bug Fixes

* **admin-ui:** clear stale party screening name ([#5793](https://github.com/JiRaska/open-bank-oss/issues/5793)) ([78655f1](https://github.com/JiRaska/open-bank-oss/commit/78655f1ea53b3524665f4c4c6c91ff7fb11ad5ca))

## [0.172.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.171.0...admin-ui-v0.172.0) (2026-08-19)


### Features

* **ledger:** expose pending four-eyes approvals via approval inbox ([#5679](https://github.com/JiRaska/open-bank-oss/issues/5679)) ([#5687](https://github.com/JiRaska/open-bank-oss/issues/5687)) ([c0d5dee](https://github.com/JiRaska/open-bank-oss/commit/c0d5dee48e379bdc89e26b3ad852edd5084bdab4))
* **swift:** expose pending four-eyes approvals via approval inbox ([#5679](https://github.com/JiRaska/open-bank-oss/issues/5679)) ([#5696](https://github.com/JiRaska/open-bank-oss/issues/5696)) ([9824471](https://github.com/JiRaska/open-bank-oss/commit/98244714c936eae8f713cbe6c3b462dc19e5b573))

## [0.171.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.170.0...admin-ui-v0.171.0) (2026-08-19)


### Features

* **fx:** expose pending four-eyes approvals via approval inbox ([#5695](https://github.com/JiRaska/open-bank-oss/issues/5695)) ([81c159c](https://github.com/JiRaska/open-bank-oss/commit/81c159ce49cb4671e03171a3e2ccec1068cb3929))

## [0.170.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.169.0...admin-ui-v0.170.0) (2026-08-19)


### Features

* **clearing:** expose pending four-eyes approvals via approval inbox ([#5679](https://github.com/JiRaska/open-bank-oss/issues/5679)) ([#5693](https://github.com/JiRaska/open-bank-oss/issues/5693)) ([dc25d40](https://github.com/JiRaska/open-bank-oss/commit/dc25d40b3de7f3f0460800c05e50eb24347a17ad))
* **domestic-payment:** expose pending four-eyes approvals via approval inbox ([#5679](https://github.com/JiRaska/open-bank-oss/issues/5679)) ([#5692](https://github.com/JiRaska/open-bank-oss/issues/5692)) ([73b584e](https://github.com/JiRaska/open-bank-oss/commit/73b584e972ddb73270cb0af9ab1722ac66996eb7))

## [0.169.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.168.0...admin-ui-v0.169.0) (2026-08-19)


### Features

* **transaction:** expose pending four-eyes approvals via approval inbox ([#5684](https://github.com/JiRaska/open-bank-oss/issues/5684)) ([909b017](https://github.com/JiRaska/open-bank-oss/commit/909b0171666646cce2abe4eaaf84175a57ea5e51))


### Bug Fixes

* **admin-ui:** reconcile the two production-readiness collectors ([#5702](https://github.com/JiRaska/open-bank-oss/issues/5702)) ([101a56b](https://github.com/JiRaska/open-bank-oss/commit/101a56b3386e172564485d23958cfb7f8e4051de))

## [0.168.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.167.0...admin-ui-v0.168.0) (2026-08-19)


### Features

* **admin-ui:** federate the sanctions four-eyes queue into the approval inbox ([#5680](https://github.com/JiRaska/open-bank-oss/issues/5680)) ([4d3e213](https://github.com/JiRaska/open-bank-oss/commit/4d3e2132ba9a3ff552e331ba42158063a9170540))

## [0.167.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.166.6...admin-ui-v0.167.0) (2026-08-18)


### Features

* **admin-ui:** resolve party when opening account ([#5609](https://github.com/JiRaska/open-bank-oss/issues/5609)) ([741e66c](https://github.com/JiRaska/open-bank-oss/commit/741e66ce94b3731b8bb2f9966ebbed92c244cf75))


### Bug Fixes

* **admin-ui:** align AIOps enforcement copy ([#5607](https://github.com/JiRaska/open-bank-oss/issues/5607)) ([5f17064](https://github.com/JiRaska/open-bank-oss/commit/5f17064d2bb84f29a46be55c6c452b0b93a19558))

## [0.166.6](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.166.5...admin-ui-v0.166.6) (2026-08-18)


### Bug Fixes

* **admin-ui:** align party links with backend roles ([#5608](https://github.com/JiRaska/open-bank-oss/issues/5608)) ([0a8abe2](https://github.com/JiRaska/open-bank-oss/commit/0a8abe2d695fb41de5d355ab1b92b5b191ae4ef4))

## [0.166.5](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.166.4...admin-ui-v0.166.5) (2026-08-18)


### Bug Fixes

* **admin-ui:** localize shared component timestamps ([#5593](https://github.com/JiRaska/open-bank-oss/issues/5593)) ([c173f13](https://github.com/JiRaska/open-bank-oss/commit/c173f139c1df92c10c35a6d95f24ef049352bdb1))
* **admin-ui:** name shared operator inputs ([#5594](https://github.com/JiRaska/open-bank-oss/issues/5594)) ([09d9265](https://github.com/JiRaska/open-bank-oss/commit/09d926572ecfdb59ca14b124624aba77de4cec0a))


### Performance

* **admin-ui:** parallelize dashboard health reads ([#5595](https://github.com/JiRaska/open-bank-oss/issues/5595)) ([1b653e9](https://github.com/JiRaska/open-bank-oss/commit/1b653e9fa26b39af862b3a1c37721667341ac83c))

## [0.166.4](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.166.3...admin-ui-v0.166.4) (2026-08-18)


### Bug Fixes

* **admin-ui:** announce active navigation route ([#5589](https://github.com/JiRaska/open-bank-oss/issues/5589)) ([24cf6c2](https://github.com/JiRaska/open-bank-oss/commit/24cf6c2ea89019a4fed4ec73540c6125e77f6f92))

## [0.166.3](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.166.2...admin-ui-v0.166.3) (2026-08-18)


### Bug Fixes

* **admin-ui:** complete shell menu accessibility ([#5584](https://github.com/JiRaska/open-bank-oss/issues/5584)) ([04ee304](https://github.com/JiRaska/open-bank-oss/commit/04ee304e4ffbb32089933f44806a72918ab93038))

## [0.166.2](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.166.1...admin-ui-v0.166.2) (2026-08-18)


### Bug Fixes

* **admin-ui:** hide operator decorative icons ([#5578](https://github.com/JiRaska/open-bank-oss/issues/5578)) ([f04f987](https://github.com/JiRaska/open-bank-oss/commit/f04f9872af07f0059161e0f526c3408cbbf262cb))

## [0.166.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.166.0...admin-ui-v0.166.1) (2026-08-18)


### Bug Fixes

* **admin-ui:** label product studio icons ([#5570](https://github.com/JiRaska/open-bank-oss/issues/5570)) ([362ca89](https://github.com/JiRaska/open-bank-oss/commit/362ca89403c5471391a5ae7dd314e5ada95a7446))

## [0.166.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.165.10...admin-ui-v0.166.0) (2026-08-18)


### Features

* **admin-ui:** add governance document PDF export ([#5566](https://github.com/JiRaska/open-bank-oss/issues/5566)) ([d728b6d](https://github.com/JiRaska/open-bank-oss/commit/d728b6d73908b7e700750a17c9b9fca3cc9af2ae))

## [0.165.10](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.165.9...admin-ui-v0.165.10) (2026-08-18)


### Performance

* **admin-ui:** stabilize cloud diagram renders ([#5562](https://github.com/JiRaska/open-bank-oss/issues/5562)) ([30de830](https://github.com/JiRaska/open-bank-oss/commit/30de83029d6bc0f25b1c153edcfcb2ff98ff2dbe))

## [0.165.9](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.165.8...admin-ui-v0.165.9) (2026-08-18)


### Bug Fixes

* **admin-ui:** clarify expandable card state ([#5558](https://github.com/JiRaska/open-bank-oss/issues/5558)) ([53474fb](https://github.com/JiRaska/open-bank-oss/commit/53474fbed7ac7948471cb959220b90845d8e4c24))

## [0.165.8](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.165.7...admin-ui-v0.165.8) (2026-08-18)


### Bug Fixes

* **admin-ui:** keyboard-enable inline navigation ([#5554](https://github.com/JiRaska/open-bank-oss/issues/5554)) ([a4ed5c1](https://github.com/JiRaska/open-bank-oss/commit/a4ed5c1c7d91a13c260af49d9016670c008d031b))

## [0.165.7](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.165.6...admin-ui-v0.165.7) (2026-08-18)


### Bug Fixes

* **admin-ui:** keyboard-enable architecture maps ([#5547](https://github.com/JiRaska/open-bank-oss/issues/5547)) ([7ae346d](https://github.com/JiRaska/open-bank-oss/commit/7ae346d8d1766ed157f55322b9b9ef56a9c76878))

## [0.165.6](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.165.5...admin-ui-v0.165.6) (2026-08-18)


### Bug Fixes

* **admin-ui:** keyboard-enable table rows ([#5544](https://github.com/JiRaska/open-bank-oss/issues/5544)) ([49e2726](https://github.com/JiRaska/open-bank-oss/commit/49e272660f77592fc4bcb12dfb75f674b314b348))

## [0.165.5](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.165.4...admin-ui-v0.165.5) (2026-08-18)


### Bug Fixes

* **admin-ui:** trap command palette focus ([#5540](https://github.com/JiRaska/open-bank-oss/issues/5540)) ([d50ad3b](https://github.com/JiRaska/open-bank-oss/commit/d50ad3b2e5d2ce6f553123cf3ea5dbaac4cf28d1))

## [0.165.4](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.165.3...admin-ui-v0.165.4) (2026-08-18)


### Bug Fixes

* **admin-ui:** localize allocation amounts ([#5536](https://github.com/JiRaska/open-bank-oss/issues/5536)) ([2a12a1e](https://github.com/JiRaska/open-bank-oss/commit/2a12a1ef340a89109efc3da559c62038e3341a60))

## [0.165.3](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.165.2...admin-ui-v0.165.3) (2026-08-18)


### Bug Fixes

* **admin-ui:** remove dead pid detail action ([#5530](https://github.com/JiRaska/open-bank-oss/issues/5530)) ([8a001a8](https://github.com/JiRaska/open-bank-oss/commit/8a001a8046c0463ab0589317e2c3c6888d214054))

## [0.165.2](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.165.1...admin-ui-v0.165.2) (2026-08-18)


### Bug Fixes

* **admin-ui:** localize banking record dates ([#5523](https://github.com/JiRaska/open-bank-oss/issues/5523)) ([81993da](https://github.com/JiRaska/open-bank-oss/commit/81993da51fac0d2245f5c63e8aa4c2fbdd898fd0))

## [0.165.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.165.0...admin-ui-v0.165.1) (2026-08-18)


### Bug Fixes

* **admin-ui:** localize operational refresh timestamps ([#5519](https://github.com/JiRaska/open-bank-oss/issues/5519)) ([0643766](https://github.com/JiRaska/open-bank-oss/commit/064376629e7a77f72a614558a5894385026b75f6))

## [0.165.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.164.0...admin-ui-v0.165.0) (2026-08-18)


### Features

* **admin-ui:** trigger bounded flaky test check ([#5497](https://github.com/JiRaska/open-bank-oss/issues/5497)) ([89f1a9f](https://github.com/JiRaska/open-bank-oss/commit/89f1a9fc3394d4d3a266880f107e6d89015bfbaf))


### Bug Fixes

* **admin-ui:** honor active locale in ops docs ([#5514](https://github.com/JiRaska/open-bank-oss/issues/5514)) ([6425547](https://github.com/JiRaska/open-bank-oss/commit/642554709bc42f5192fc07b0c1e73fcc0efc4642))

## [0.164.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.163.0...admin-ui-v0.164.0) (2026-08-18)


### Features

* **admin-ui:** extend static docs PDF export ([#5510](https://github.com/JiRaska/open-bank-oss/issues/5510)) ([b8576b5](https://github.com/JiRaska/open-bank-oss/commit/b8576b50d3cf9daa370098945541f10b18aa7135))

## [0.163.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.162.0...admin-ui-v0.163.0) (2026-08-18)


### Features

* **admin-ui:** add flaky-test-hunter findings page ([#5504](https://github.com/JiRaska/open-bank-oss/issues/5504)) ([1d45bfb](https://github.com/JiRaska/open-bank-oss/commit/1d45bfb1fc4fd909c09d06db3c27dc3945d7adff)), closes [#5499](https://github.com/JiRaska/open-bank-oss/issues/5499)
* **admin-ui:** extend PDF export to governance docs ([#5502](https://github.com/JiRaska/open-bank-oss/issues/5502)) ([8fadc19](https://github.com/JiRaska/open-bank-oss/commit/8fadc19ddea315146b1f4efaaad544dbf3acc43e))

## [0.162.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.161.1...admin-ui-v0.162.0) (2026-08-18)


### Features

* **admin-ui:** add mobile navigation drawer ([#5493](https://github.com/JiRaska/open-bank-oss/issues/5493)) ([764b4ce](https://github.com/JiRaska/open-bank-oss/commit/764b4ce15f7ddbe4a102c3d57352294fdecbedfe))

## [0.161.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.161.0...admin-ui-v0.161.1) (2026-08-18)


### Bug Fixes

* **admin-ui:** name compact operational filters ([#5488](https://github.com/JiRaska/open-bank-oss/issues/5488)) ([e6c99c3](https://github.com/JiRaska/open-bank-oss/commit/e6c99c37953dd94f2430a7552331e738a4eb19e4))

## [0.161.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.160.0...admin-ui-v0.161.0) (2026-08-18)


### Features

* **admin-ui:** modernize delegation and feedback headers ([#5478](https://github.com/JiRaska/open-bank-oss/issues/5478)) ([966989e](https://github.com/JiRaska/open-bank-oss/commit/966989e426b33974ac0c41996e8078f397abc3e6))

## [0.160.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.159.0...admin-ui-v0.160.0) (2026-08-18)


### Features

* **admin-ui:** modernize legacy detail headers ([#5473](https://github.com/JiRaska/open-bank-oss/issues/5473)) ([1c9210d](https://github.com/JiRaska/open-bank-oss/commit/1c9210deeff970ae29d5186b4d733e464f7f1473))

## [0.159.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.158.14...admin-ui-v0.159.0) (2026-08-18)


### Features

* **admin-ui:** modernize legacy ops headers ([#5465](https://github.com/JiRaska/open-bank-oss/issues/5465)) ([ca23bea](https://github.com/JiRaska/open-bank-oss/commit/ca23bea2d8966670981a44e93effabe31695b84a))

## [0.158.14](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.158.13...admin-ui-v0.158.14) (2026-08-18)


### Bug Fixes

* **admin-ui:** localize operator timestamps ([#5452](https://github.com/JiRaska/open-bank-oss/issues/5452)) ([38a01c8](https://github.com/JiRaska/open-bank-oss/commit/38a01c855945d4577afda0b255ca6ee49ea40249))

## [0.158.13](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.158.12...admin-ui-v0.158.13) (2026-08-18)


### Bug Fixes

* **admin-ui:** localize lending values ([#5449](https://github.com/JiRaska/open-bank-oss/issues/5449)) ([fd43c7d](https://github.com/JiRaska/open-bank-oss/commit/fd43c7dbd3ecf320768b31ded5f64fcb290553d6))

## [0.158.12](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.158.11...admin-ui-v0.158.12) (2026-08-18)


### Bug Fixes

* **admin-ui:** localize operator dates ([e4e1054](https://github.com/JiRaska/open-bank-oss/commit/e4e105452e348039e7f3e446bdc7f8fb0a43f13f))

## [0.158.11](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.158.10...admin-ui-v0.158.11) (2026-08-18)


### Bug Fixes

* **admin-ui:** localize fx values ([#5440](https://github.com/JiRaska/open-bank-oss/issues/5440)) ([0a9c052](https://github.com/JiRaska/open-bank-oss/commit/0a9c052e812cd7f5974619f03dd2de37ca590501))

## [0.158.10](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.158.9...admin-ui-v0.158.10) (2026-08-18)


### Bug Fixes

* **admin-ui:** localize product catalog values ([c841eef](https://github.com/JiRaska/open-bank-oss/commit/c841eef9c02291dd67ae9e1edd61d15e5d0368bd))

## [0.158.9](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.158.8...admin-ui-v0.158.9) (2026-08-18)


### Bug Fixes

* **admin-ui:** localize ledger amounts ([88f6776](https://github.com/JiRaska/open-bank-oss/commit/88f67768ad3dc4ada60e7884c0cf2cb889d0bafa))

## [0.158.8](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.158.7...admin-ui-v0.158.8) (2026-08-18)


### Bug Fixes

* **admin-ui:** localize account detail values ([f756b1f](https://github.com/JiRaska/open-bank-oss/commit/f756b1fe19aeaf3029b894f29b7a97cc53c88b03))
* **admin-ui:** replace account action prompt ([e36c1dc](https://github.com/JiRaska/open-bank-oss/commit/e36c1dcc66088de472e8a86c5d19bfb2a305bc09))

## [0.158.7](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.158.6...admin-ui-v0.158.7) (2026-08-18)


### Bug Fixes

* **admin-ui:** remove fake IAOPS analysis trigger ([473286a](https://github.com/JiRaska/open-bank-oss/commit/473286aff4b8441beedaf745bb33b647d900f28a))

## [0.158.6](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.158.5...admin-ui-v0.158.6) (2026-08-17)


### Bug Fixes

* **admin-ui:** name oversight inputs ([49cef9b](https://github.com/JiRaska/open-bank-oss/commit/49cef9b1876347da836444959d2dc02d6a654192))

## [0.158.5](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.158.4...admin-ui-v0.158.5) (2026-08-17)


### Bug Fixes

* **admin-ui:** name operator form controls ([#5410](https://github.com/JiRaska/open-bank-oss/issues/5410)) ([f2ce0b7](https://github.com/JiRaska/open-bank-oss/commit/f2ce0b7ba9bce05b88f61a018bafda2989f697bb))

## [0.158.4](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.158.3...admin-ui-v0.158.4) (2026-08-17)


### Bug Fixes

* **admin-ui:** name operator search controls ([9463a41](https://github.com/JiRaska/open-bank-oss/commit/9463a4122348ae8e6a6aa93247232ed10246436e))

## [0.158.3](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.158.2...admin-ui-v0.158.3) (2026-08-17)


### Bug Fixes

* **admin-ui:** label payment form controls ([c3bbca1](https://github.com/JiRaska/open-bank-oss/commit/c3bbca10690b3acef9a273928022c2d688a4c484))
* **admin-ui:** label search controls ([140273a](https://github.com/JiRaska/open-bank-oss/commit/140273a6ed45a6941de8283b645fe75bb6723c9d))

## [0.158.2](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.158.1...admin-ui-v0.158.2) (2026-08-17)


### Bug Fixes

* **admin-ui:** label product studio controls ([a18b3e1](https://github.com/JiRaska/open-bank-oss/commit/a18b3e1b766c32cab92d4ddbb364c9b371313b0d))

## [0.158.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.158.0...admin-ui-v0.158.1) (2026-08-17)


### Bug Fixes

* **admin-ui:** label product catalog fields ([922a3b7](https://github.com/JiRaska/open-bank-oss/commit/922a3b7ccc3aaddd5dd2634edd7843118ed11de8))

## [0.158.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.157.11...admin-ui-v0.158.0) (2026-08-17)


### Features

* **admin-ui:** migrate lending compliance pack header to shared PageHeader ([#5324](https://github.com/JiRaska/open-bank-oss/issues/5324)) ([d0ad763](https://github.com/JiRaska/open-bank-oss/commit/d0ad76377342bd287b2dcfb97b39be42b77a8435))

## [0.157.11](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.157.10...admin-ui-v0.157.11) (2026-08-17)


### Bug Fixes

* **admin-ui:** label segment draft fields ([c857bd8](https://github.com/JiRaska/open-bank-oss/commit/c857bd8e10389e9d2b907fa5cbea1165a6de7836))

## [0.157.10](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.157.9...admin-ui-v0.157.10) (2026-08-17)


### Bug Fixes

* **admin-ui:** label sanctions review controls ([8b275e9](https://github.com/JiRaska/open-bank-oss/commit/8b275e994b38d20f96b69d6a41489e0ec2357050))

## [0.157.9](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.157.8...admin-ui-v0.157.9) (2026-08-17)


### Bug Fixes

* **admin-ui:** label PID quick-create fields ([3dd90e7](https://github.com/JiRaska/open-bank-oss/commit/3dd90e7d0b855138405de4e3c30d99cd43221bf1))

## [0.157.8](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.157.7...admin-ui-v0.157.8) (2026-08-17)


### Bug Fixes

* **admin-ui:** unify party detail headers ([c86ebc6](https://github.com/JiRaska/open-bank-oss/commit/c86ebc6e8b85802bde07e5e8c40765d73a22e996))

## [0.157.7](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.157.6...admin-ui-v0.157.7) (2026-08-17)


### Bug Fixes

* **admin-ui:** unify documentation page headers ([6dd010c](https://github.com/JiRaska/open-bank-oss/commit/6dd010c4d2c379d6593311011db177938d50d4cd))

## [0.157.6](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.157.5...admin-ui-v0.157.6) (2026-08-17)


### Bug Fixes

* **admin-ui:** modernize compliance pack header ([57d9b3f](https://github.com/JiRaska/open-bank-oss/commit/57d9b3f760705b230831cd252ed89c354e68d5aa))

## [0.157.5](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.157.4...admin-ui-v0.157.5) (2026-08-17)


### Bug Fixes

* **admin-ui:** modernize system operation headers ([2ffef36](https://github.com/JiRaska/open-bank-oss/commit/2ffef3636453792988d6b4639d320b7179ea188e))

## [0.157.4](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.157.3...admin-ui-v0.157.4) (2026-08-17)


### Bug Fixes

* **admin-ui:** modernize PID and regulatory headers ([60f9c9f](https://github.com/JiRaska/open-bank-oss/commit/60f9c9f2d8568d2fd2e9b576550866629ffc444b))

## [0.157.3](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.157.2...admin-ui-v0.157.3) (2026-08-17)


### Bug Fixes

* **admin-ui:** align card operations with RBAC ([8954f13](https://github.com/JiRaska/open-bank-oss/commit/8954f13556799598ccc942e414a653854a78efa1))

## [0.157.2](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.157.1...admin-ui-v0.157.2) (2026-08-17)


### Bug Fixes

* **admin-ui:** guard payment initiation ([39dc551](https://github.com/JiRaska/open-bank-oss/commit/39dc551d891ef7ea9260cce708eecf117c17ec3d))

## [0.157.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.157.0...admin-ui-v0.157.1) (2026-08-17)


### Bug Fixes

* **admin-ui:** guard party creation workflow ([3b3a101](https://github.com/JiRaska/open-bank-oss/commit/3b3a101f6cdbc156d988aba7a465024137393c6c))
* **admin-ui:** improve account list usability ([5738692](https://github.com/JiRaska/open-bank-oss/commit/5738692942938f7e95ed59b1c5e7d2bd9fb842ce))
* **admin-ui:** label account opening form ([457c206](https://github.com/JiRaska/open-bank-oss/commit/457c20658195a8114eb3d09144b736d7381091de))

## [0.157.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.156.1...admin-ui-v0.157.0) (2026-08-17)


### Features

* **admin-ui:** make swarm maturity evidence-based ([#5262](https://github.com/JiRaska/open-bank-oss/issues/5262)) ([5b05bc2](https://github.com/JiRaska/open-bank-oss/commit/5b05bc2902da97f6280c0798fa167ce472ba524f))

## [0.156.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.156.0...admin-ui-v0.156.1) (2026-08-17)


### Bug Fixes

* **admin-ui:** improve operations table accessibility ([#5269](https://github.com/JiRaska/open-bank-oss/issues/5269)) ([16ae7b7](https://github.com/JiRaska/open-bank-oss/commit/16ae7b7c5fa6e29d4bc26bd820283dd62790b501))
* **admin-ui:** localize fraud review queue ([#5259](https://github.com/JiRaska/open-bank-oss/issues/5259)) ([041a157](https://github.com/JiRaska/open-bank-oss/commit/041a15724a42491b3a3d0e9b4b7f4b7518ce7bd1))
* **admin-ui:** unify operations page headers ([#5265](https://github.com/JiRaska/open-bank-oss/issues/5265)) ([165c32f](https://github.com/JiRaska/open-bank-oss/commit/165c32f9ff457286ca9eb7ebb0677a8f5b25ded9))

## [0.156.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.155.6...admin-ui-v0.156.0) (2026-08-17)


### Features

* **admin-ui:** explain swarm case stages ([#5254](https://github.com/JiRaska/open-bank-oss/issues/5254)) ([dc42cf8](https://github.com/JiRaska/open-bank-oss/commit/dc42cf8f3ecb62634e4c34f98398a2387a016215))


### Bug Fixes

* **security-scanner:** delete the openbank.security.scan.event outbox, which never had a writer ([#4940](https://github.com/JiRaska/open-bank-oss/issues/4940)) ([9d1d095](https://github.com/JiRaska/open-bank-oss/commit/9d1d0954c418722adc1beb712956209d98eb6a0c))

## [0.155.6](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.155.5...admin-ui-v0.155.6) (2026-08-17)


### Bug Fixes

* **admin-ui:** clarify swarm proposal events ([#5227](https://github.com/JiRaska/open-bank-oss/issues/5227)) ([97d3524](https://github.com/JiRaska/open-bank-oss/commit/97d35241b15140eb23c4331046dbabd817d65674))

## [0.155.5](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.155.4...admin-ui-v0.155.5) (2026-08-17)


### Bug Fixes

* **admin-ui:** make ledger controls accessible ([#5208](https://github.com/JiRaska/open-bank-oss/issues/5208)) ([e758e58](https://github.com/JiRaska/open-bank-oss/commit/e758e582074aabf98f6b5abf8428f3d20b8f4fc6))

## [0.155.4](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.155.3...admin-ui-v0.155.4) (2026-08-17)


### Bug Fixes

* **admin-ui:** add shell skip navigation ([#5187](https://github.com/JiRaska/open-bank-oss/issues/5187)) ([d31dc47](https://github.com/JiRaska/open-bank-oss/commit/d31dc477cd2824c9895c9c51ec6fdf0905949da4))

## [0.155.3](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.155.2...admin-ui-v0.155.3) (2026-08-17)


### Bug Fixes

* **admin-ui:** label unwired payment actions ([#5182](https://github.com/JiRaska/open-bank-oss/issues/5182)) ([29a9e9a](https://github.com/JiRaska/open-bank-oss/commit/29a9e9a7776a373175e189e7677dd93dd0e236d7))

## [0.155.2](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.155.1...admin-ui-v0.155.2) (2026-08-17)


### Bug Fixes

* **admin-ui:** remove misleading settings controls ([#5178](https://github.com/JiRaska/open-bank-oss/issues/5178)) ([b7228ba](https://github.com/JiRaska/open-bank-oss/commit/b7228ba15a5732f56a6f094b98bca4d9c8fb4309))

## [0.155.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.155.0...admin-ui-v0.155.1) (2026-08-17)


### Bug Fixes

* **admin-ui:** load next ledger journal page ([#5171](https://github.com/JiRaska/open-bank-oss/issues/5171)) ([fd1db4e](https://github.com/JiRaska/open-bank-oss/commit/fd1db4ed07b4b355bed1d4496eee6a784d089c7a))

## [0.155.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.154.0...admin-ui-v0.155.0) (2026-08-17)


### Features

* **admin-ui:** unify card detail workspace ([#5166](https://github.com/JiRaska/open-bank-oss/issues/5166)) ([a0027a4](https://github.com/JiRaska/open-bank-oss/commit/a0027a40933a29f2061ad36038a5555a581d6f64))

## [0.154.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.153.0...admin-ui-v0.154.0) (2026-08-16)


### Features

* **admin-ui:** unify payment detail workspace ([#5163](https://github.com/JiRaska/open-bank-oss/issues/5163)) ([e7a8bcb](https://github.com/JiRaska/open-bank-oss/commit/e7a8bcb740f16d1c4f78eb40c9665b74da063d42))

## [0.153.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.152.0...admin-ui-v0.153.0) (2026-08-16)


### Features

* **admin-ui:** unify account operations workspace ([#5150](https://github.com/JiRaska/open-bank-oss/issues/5150)) ([abee20d](https://github.com/JiRaska/open-bank-oss/commit/abee20dfcfeb7d954adb8d1ab67872c611d0a1d8))
* **admin-ui:** unify product catalog workspace ([#5157](https://github.com/JiRaska/open-bank-oss/issues/5157)) ([2a6b14e](https://github.com/JiRaska/open-bank-oss/commit/2a6b14e2e4e679ba7f59ab4754423d128a72b15d))

## [0.152.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.151.0...admin-ui-v0.152.0) (2026-08-16)


### Features

* **admin-ui:** unify party operations workspace ([#5146](https://github.com/JiRaska/open-bank-oss/issues/5146)) ([d5a79d8](https://github.com/JiRaska/open-bank-oss/commit/d5a79d890da451e0bb96d7fbc3c961f0d5e5fb75))

## [0.151.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.150.0...admin-ui-v0.151.0) (2026-08-16)


### Features

* **admin-ui:** show registered devices on Customer 360 ([#5117](https://github.com/JiRaska/open-bank-oss/issues/5117)) ([9be5afc](https://github.com/JiRaska/open-bank-oss/commit/9be5afc5ce41b66aa49338b39f103dfabf8190d2))

## [0.150.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.149.0...admin-ui-v0.150.0) (2026-08-16)


### Features

* **admin-ui:** add weekly approval-rate trend to agent outcomes ([#4462](https://github.com/JiRaska/open-bank-oss/issues/4462)) ([#5102](https://github.com/JiRaska/open-bank-oss/issues/5102)) ([997d390](https://github.com/JiRaska/open-bank-oss/commit/997d390696cab456cfd124b0ee0e170d319c9418))

## [0.149.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.148.0...admin-ui-v0.149.0) (2026-08-16)


### Features

* **admin-ui:** unify financial workspaces ([#5082](https://github.com/JiRaska/open-bank-oss/issues/5082)) ([8ae1f21](https://github.com/JiRaska/open-bank-oss/commit/8ae1f21761ec8d409b385985a6dcdc767bc55c84))
* **admin-ui:** unify workflow workspaces ([#5084](https://github.com/JiRaska/open-bank-oss/issues/5084)) ([3707dbe](https://github.com/JiRaska/open-bank-oss/commit/3707dbe2e6fc09b7b5bf23dd0f5f9573f8122070))

## [0.148.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.147.0...admin-ui-v0.148.0) (2026-08-16)


### Features

* **admin-ui:** summarise swarm decisions ([#5076](https://github.com/JiRaska/open-bank-oss/issues/5076)) ([0b55b57](https://github.com/JiRaska/open-bank-oss/commit/0b55b5714b43a0cf77b7c3712141614210741b88))
* **admin-ui:** unify control workspaces ([#5064](https://github.com/JiRaska/open-bank-oss/issues/5064)) ([eb4faa5](https://github.com/JiRaska/open-bank-oss/commit/eb4faa59d0c5f040161a50f227ba94475f9167e8))

## [0.147.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.146.0...admin-ui-v0.147.0) (2026-08-16)


### Features

* **catalog:** explain safe offer matches ([#5057](https://github.com/JiRaska/open-bank-oss/issues/5057)) ([bff6e61](https://github.com/JiRaska/open-bank-oss/commit/bff6e614bd886a7b91fc62e1b3d7e715ce55208b))

## [0.146.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.145.0...admin-ui-v0.146.0) (2026-08-16)


### Features

* **admin-ui:** unify customer operations workspaces ([#5056](https://github.com/JiRaska/open-bank-oss/issues/5056)) ([e6cb356](https://github.com/JiRaska/open-bank-oss/commit/e6cb35601966f841a32660e883ff0201441894a0))

## [0.145.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.144.0...admin-ui-v0.145.0) (2026-08-16)


### Features

* **admin-ui:** unify operational workspaces ([#5045](https://github.com/JiRaska/open-bank-oss/issues/5045)) ([042e263](https://github.com/JiRaska/open-bank-oss/commit/042e263508ca967f3587a3c690ca31a7a9a59ff3))


### Bug Fixes

* **admin-ui:** make campaign preview CTA non-interactive ([#5027](https://github.com/JiRaska/open-bank-oss/issues/5027)) ([f89e568](https://github.com/JiRaska/open-bank-oss/commit/f89e568f4d762366a2e9d6bc41648b4b7460ffec))

## [0.144.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.143.1...admin-ui-v0.144.0) (2026-08-16)


### Features

* **admin-ui:** connect swarm journey ([#5037](https://github.com/JiRaska/open-bank-oss/issues/5037)) ([02a8f35](https://github.com/JiRaska/open-bank-oss/commit/02a8f354fadf819adec1c470d17ad279ec6d7d3b))
* **admin-ui:** propose compatible bundle components ([#5029](https://github.com/JiRaska/open-bank-oss/issues/5029)) ([14fbb43](https://github.com/JiRaska/open-bank-oss/commit/14fbb438e9a6d8b25eae8308121fa69240f90d4c))


### Bug Fixes

* **admin-ui:** widen demo account to system:view (issue [#5020](https://github.com/JiRaska/open-bank-oss/issues/5020)) ([#5032](https://github.com/JiRaska/open-bank-oss/issues/5032)) ([f4d34df](https://github.com/JiRaska/open-bank-oss/commit/f4d34df1095c7da24d6e44ce94da3c3462528667))

## [0.143.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.143.0...admin-ui-v0.143.1) (2026-08-16)


### Bug Fixes

* **iam:** strip demo@openbank.local's real admin roles, widen its safe view ([#5022](https://github.com/JiRaska/open-bank-oss/issues/5022)) ([bbc53dc](https://github.com/JiRaska/open-bank-oss/commit/bbc53dcb2bd10e1dc082119938d9e205c7150765)), closes [#5020](https://github.com/JiRaska/open-bank-oss/issues/5020)

## [0.143.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.142.0...admin-ui-v0.143.0) (2026-08-16)


### Features

* **admin-ui:** preview market-matched offers ([#5004](https://github.com/JiRaska/open-bank-oss/issues/5004)) ([97610e6](https://github.com/JiRaska/open-bank-oss/commit/97610e630d250b4b9b4b40abb6d5b765fc8ef710))


### Bug Fixes

* **admin-ui:** make campaign canvas keyboard-operable ([#4991](https://github.com/JiRaska/open-bank-oss/issues/4991)) ([a86f4ab](https://github.com/JiRaska/open-bank-oss/commit/a86f4ab0ff1e86e921e7e84f26a762e22d2484f5))

## [0.142.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.141.0...admin-ui-v0.142.0) (2026-08-16)


### Features

* **admin-ui:** unify identity operations workspaces ([#4988](https://github.com/JiRaska/open-bank-oss/issues/4988)) ([7d857cd](https://github.com/JiRaska/open-bank-oss/commit/7d857cd8e0c8d7888b27208c7317a9a224353ae1))

## [0.141.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.140.0...admin-ui-v0.141.0) (2026-08-16)


### Features

* **product-catalog:** govern bundles and private offers ([#4969](https://github.com/JiRaska/open-bank-oss/issues/4969)) ([f2d2f45](https://github.com/JiRaska/open-bank-oss/commit/f2d2f45117b89c2c28861fa9b7ff6d7751c9e64e))

## [0.140.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.139.0...admin-ui-v0.140.0) (2026-08-16)


### Features

* **admin-ui:** unify payment operations workspaces ([#4968](https://github.com/JiRaska/open-bank-oss/issues/4968)) ([ddb047d](https://github.com/JiRaska/open-bank-oss/commit/ddb047d7bc908877275b16d9538760ed4f9724c3))

## [0.139.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.138.1...admin-ui-v0.139.0) (2026-08-16)


### Features

* **admin-ui:** unify compliance workspaces ([#4958](https://github.com/JiRaska/open-bank-oss/issues/4958)) ([db38812](https://github.com/JiRaska/open-bank-oss/commit/db38812c645359108f37e82f8ac49c376733c119))

## [0.138.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.138.0...admin-ui-v0.138.1) (2026-08-16)


### Bug Fixes

* **admin-ui:** clarify private AI review ([#4956](https://github.com/JiRaska/open-bank-oss/issues/4956)) ([8aa5fd6](https://github.com/JiRaska/open-bank-oss/commit/8aa5fd6fb95629fe055871e41eb83eed9ac37f4b))
* **admin-ui:** derive Kafka topic table from AsyncAPI doc instead of hand-kept array ([#4948](https://github.com/JiRaska/open-bank-oss/issues/4948)) ([4254d24](https://github.com/JiRaska/open-bank-oss/commit/4254d24cec9690bc1141fa68a14b7df346ab026c))

## [0.138.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.137.0...admin-ui-v0.138.0) (2026-08-15)


### Features

* **admin-ui:** consolidate operator workspace shell ([#4936](https://github.com/JiRaska/open-bank-oss/issues/4936)) ([974a7f3](https://github.com/JiRaska/open-bank-oss/commit/974a7f368ce3a1327c7bd4651532b21af73b3d2b))

## [0.137.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.136.0...admin-ui-v0.137.0) (2026-08-15)


### Features

* **admin-ui:** guide catalog authoring ([#4928](https://github.com/JiRaska/open-bank-oss/issues/4928)) ([553cdfa](https://github.com/JiRaska/open-bank-oss/commit/553cdfaea5f731afb7b8ef26c06a36c8f0862438)), closes [#4501](https://github.com/JiRaska/open-bank-oss/issues/4501)

## [0.136.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.135.2...admin-ui-v0.136.0) (2026-08-15)


### Features

* **admin-ui:** derive a qrless-pay status signal, and make the deriver testable ([#4922](https://github.com/JiRaska/open-bank-oss/issues/4922)) ([3edfb66](https://github.com/JiRaska/open-bank-oss/commit/3edfb66d401d1ceb08a84d07c6bcc6067a801a74))

## [0.135.2](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.135.1...admin-ui-v0.135.2) (2026-08-15)


### Bug Fixes

* **admin-ui:** show unavailable AI review ([#4910](https://github.com/JiRaska/open-bank-oss/issues/4910)) ([ae579a8](https://github.com/JiRaska/open-bank-oss/commit/ae579a8ad4d092caabe7a6a43ce3974a0ab84396))

## [0.135.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.135.0...admin-ui-v0.135.1) (2026-08-15)


### Bug Fixes

* **campaign:** complete governed audience handoff ([#4894](https://github.com/JiRaska/open-bank-oss/issues/4894)) ([1c5dcc6](https://github.com/JiRaska/open-bank-oss/commit/1c5dcc6c53002ebc2ea0c6f31928b21b6860d99c))

## [0.135.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.134.0...admin-ui-v0.135.0) (2026-08-15)


### Features

* **campaign:** add governed audience composer ([#4888](https://github.com/JiRaska/open-bank-oss/issues/4888)) ([7b3b056](https://github.com/JiRaska/open-bank-oss/commit/7b3b05692b2f1c21d9184f03d53255197a5f4939))

## [0.134.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.133.0...admin-ui-v0.134.0) (2026-08-15)


### Features

* **campaign:** add explicit decision graph journeys ([#4781](https://github.com/JiRaska/open-bank-oss/issues/4781)) ([3cc3fe0](https://github.com/JiRaska/open-bank-oss/commit/3cc3fe087e4dccd29ec7f54a36b5e8318fbaa01f))

## [0.133.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.132.0...admin-ui-v0.133.0) (2026-08-14)


### Features

* **admin-ui:** unify operator surfaces ([#4842](https://github.com/JiRaska/open-bank-oss/issues/4842)) ([519f1e4](https://github.com/JiRaska/open-bank-oss/commit/519f1e406201fdbe7d5df999faa8da91423bfdcb))

## [0.132.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.131.0...admin-ui-v0.132.0) (2026-08-14)


### Features

* **admin-ui:** unify operator workspace ([#4821](https://github.com/JiRaska/open-bank-oss/issues/4821)) ([c2415dd](https://github.com/JiRaska/open-bank-oss/commit/c2415ddea8f4bd4d82ceb57c86fb8a04b6386548))

## [0.131.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.130.0...admin-ui-v0.131.0) (2026-08-14)


### Features

* **admin-ui:** show confirmed campaign outcomes ([#4789](https://github.com/JiRaska/open-bank-oss/issues/4789)) ([93ecf96](https://github.com/JiRaska/open-bank-oss/commit/93ecf96c51f8529a9466ccf0d0da2bb908a23c81))

## [0.130.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.129.0...admin-ui-v0.130.0) (2026-08-14)


### Features

* **admin-ui:** add campaign delivery health ([#4788](https://github.com/JiRaska/open-bank-oss/issues/4788)) ([5c14837](https://github.com/JiRaska/open-bank-oss/commit/5c14837f1c90e8b097775ebcc1a55be5f5f0e2a7))
* **campaign:** add planning radar ([#4787](https://github.com/JiRaska/open-bank-oss/issues/4787)) ([8e88e85](https://github.com/JiRaska/open-bank-oss/commit/8e88e851200173644f4c93dd1891ad18964c1fa4))

## [0.129.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.128.0...admin-ui-v0.129.0) (2026-08-14)


### Features

* **product-catalog:** ship standalone platform and intelligence studio ([#4501](https://github.com/JiRaska/open-bank-oss/issues/4501)) ([cdd4af2](https://github.com/JiRaska/open-bank-oss/commit/cdd4af291b1f88500cdbcfdd3cf55dc316f94029))

## [0.128.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.127.0...admin-ui-v0.128.0) (2026-08-14)


### Features

* **admin-ui:** add campaign touchpoint rail ([#4782](https://github.com/JiRaska/open-bank-oss/issues/4782)) ([0905941](https://github.com/JiRaska/open-bank-oss/commit/09059417a608440ee25c425c83141162445f1261))

## [0.127.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.126.1...admin-ui-v0.127.0) (2026-08-14)


### Features

* **campaign:** add app story campaign surface ([#4771](https://github.com/JiRaska/open-bank-oss/issues/4771)) ([2f9aa3e](https://github.com/JiRaska/open-bank-oss/commit/2f9aa3e6943eed6f95df1ae4bc1dac5be4c12c64))

## [0.126.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.126.0...admin-ui-v0.126.1) (2026-08-14)


### Bug Fixes

* **admin-ui:** stage readiness policy in image build ([#4763](https://github.com/JiRaska/open-bank-oss/issues/4763)) ([d961079](https://github.com/JiRaska/open-bank-oss/commit/d96107933baf09ac324eb19720e6565cc7d2571c))

## [0.126.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.125.0...admin-ui-v0.126.0) (2026-08-14)


### Features

* **campaign:** enable reusable campaign drafts ([#4756](https://github.com/JiRaska/open-bank-oss/issues/4756)) ([d59e6c5](https://github.com/JiRaska/open-bank-oss/commit/d59e6c5aaf134fc08fd0acac1af915bc43cb46c2))

## [0.125.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.124.0...admin-ui-v0.125.0) (2026-08-14)


### Features

* **admin-ui:** render agent outcome metrics with their denominator ([#4749](https://github.com/JiRaska/open-bank-oss/issues/4749)) ([a27ac89](https://github.com/JiRaska/open-bank-oss/commit/a27ac8966ac99ca08a5beaa6800875a2aec057dc)), closes [#4462](https://github.com/JiRaska/open-bank-oss/issues/4462)


### Bug Fixes

* **admin-ui:** derive readiness money-path set from rules.yaml ([#4746](https://github.com/JiRaska/open-bank-oss/issues/4746)) ([db83514](https://github.com/JiRaska/open-bank-oss/commit/db835142f882cfb8442231689ad6673da5301535)), closes [#2365](https://github.com/JiRaska/open-bank-oss/issues/2365)

## [0.124.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.123.0...admin-ui-v0.124.0) (2026-08-13)


### Features

* **admin-ui:** guide campaign attention decisions ([89d6fd1](https://github.com/JiRaska/open-bank-oss/commit/89d6fd144691d34fa61ba631346f0b0c413e6dcc)), closes [#4476](https://github.com/JiRaska/open-bank-oss/issues/4476)

## [0.123.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.122.0...admin-ui-v0.123.0) (2026-08-13)


### Features

* **campaign:** explain live launch guardrails ([#4735](https://github.com/JiRaska/open-bank-oss/issues/4735)) ([0e70531](https://github.com/JiRaska/open-bank-oss/commit/0e7053135e57150016034eb6392f3fd7144d1b7b))

## [0.122.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.121.0...admin-ui-v0.122.0) (2026-08-13)


### Features

* **admin-ui:** show campaign attention funnel ([#4731](https://github.com/JiRaska/open-bank-oss/issues/4731)) ([b3e5c83](https://github.com/JiRaska/open-bank-oss/commit/b3e5c839a005521c7b28c4fdbf54d01a8a622c8f))

## [0.121.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.120.0...admin-ui-v0.121.0) (2026-08-13)


### Features

* **admin-ui:** clarify campaign customer surfaces ([#4714](https://github.com/JiRaska/open-bank-oss/issues/4714)) ([921810a](https://github.com/JiRaska/open-bank-oss/commit/921810adefde790e06477a9aab794ec1a08b64c2))
* **campaign:** add explicit decision sources ([#4690](https://github.com/JiRaska/open-bank-oss/issues/4690)) ([3296001](https://github.com/JiRaska/open-bank-oss/commit/3296001b81fda644c6ba8d0b4d7b8703b2f5bc22))

## [0.120.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.119.0...admin-ui-v0.120.0) (2026-08-13)


### Features

* **admin-ui:** refresh operator workspace ([#4648](https://github.com/JiRaska/open-bank-oss/issues/4648)) ([bec7f9b](https://github.com/JiRaska/open-bank-oss/commit/bec7f9b2a5725377dab8536f251c614d9f8a7647))

## [0.119.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.118.0...admin-ui-v0.119.0) (2026-08-13)


### Features

* **campaign:** add delivery decision paths ([#4686](https://github.com/JiRaska/open-bank-oss/issues/4686)) ([73b2a0a](https://github.com/JiRaska/open-bank-oss/commit/73b2a0a82857b4676b3b613d9f88b73b94416c11))

## [0.118.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.117.0...admin-ui-v0.118.0) (2026-08-13)


### Features

* **campaign:** let makers revise drafts ([#4667](https://github.com/JiRaska/open-bank-oss/issues/4667)) ([60b86bb](https://github.com/JiRaska/open-bank-oss/commit/60b86bb48e7c480bd05b79a5c8a2c544f9e2b1f4))

## [0.117.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.116.0...admin-ui-v0.117.0) (2026-08-13)


### Features

* **admin-ui:** add governed audience library ([#4653](https://github.com/JiRaska/open-bank-oss/issues/4653)) ([f2dc472](https://github.com/JiRaska/open-bank-oss/commit/f2dc472990b45978e4f0486099ac4589404cb08e)), closes [#4652](https://github.com/JiRaska/open-bank-oss/issues/4652)

## [0.116.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.115.0...admin-ui-v0.116.0) (2026-08-13)


### Features

* **admin-ui:** add app-first journey recipes ([#4643](https://github.com/JiRaska/open-bank-oss/issues/4643)) ([fa06243](https://github.com/JiRaska/open-bank-oss/commit/fa06243b5673dd0b06e3efe175a481bc66c495c9))

## [0.115.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.114.1...admin-ui-v0.115.0) (2026-08-13)


### Features

* **campaign:** add journey path experiments ([#4588](https://github.com/JiRaska/open-bank-oss/issues/4588)) ([3077571](https://github.com/JiRaska/open-bank-oss/commit/307757110c42470d51d9fdfbdf869fb133fcf447))

## [0.114.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.114.0...admin-ui-v0.114.1) (2026-08-13)


### Bug Fixes

* **admin-ui:** label regulatory preview honestly ([#4610](https://github.com/JiRaska/open-bank-oss/issues/4610)) ([7b9c592](https://github.com/JiRaska/open-bank-oss/commit/7b9c592aed59b6081f607e1257c7418897b11766))

## [0.114.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.113.0...admin-ui-v0.114.0) (2026-08-13)


### Features

* **admin-ui:** strengthen operator dashboard ([#4598](https://github.com/JiRaska/open-bank-oss/issues/4598)) ([914ab71](https://github.com/JiRaska/open-bank-oss/commit/914ab71e1d9542f74ebe2e06c0c27f6ff3de07c1))
* **campaign:** add in-app campaign surfaces ([#4586](https://github.com/JiRaska/open-bank-oss/issues/4586)) ([8f81863](https://github.com/JiRaska/open-bank-oss/commit/8f81863a2e890efa5f9de77ff59201bb36e2a46a))


### Bug Fixes

* **admin-ui:** load regulatory templates ([#4602](https://github.com/JiRaska/open-bank-oss/issues/4602)) ([9629531](https://github.com/JiRaska/open-bank-oss/commit/96295319c727c43407ac87628b596e27d26153bb))

## [0.113.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.112.0...admin-ui-v0.113.0) (2026-08-13)


### Features

* **campaign:** add in-app banner channel ([#4577](https://github.com/JiRaska/open-bank-oss/issues/4577)) ([d95c85c](https://github.com/JiRaska/open-bank-oss/commit/d95c85cf3fbe0428e4cc5e44bcca27d05bc574ab))

## [0.112.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.111.3...admin-ui-v0.112.0) (2026-08-13)


### Features

* add trusted campaign engagement analytics ([#4555](https://github.com/JiRaska/open-bank-oss/issues/4555)) ([22ab0ba](https://github.com/JiRaska/open-bank-oss/commit/22ab0ba6930bff0d70594ab2ee72cf5407bee0b8))
* **admin-ui:** elevate campaign composer ([#4540](https://github.com/JiRaska/open-bank-oss/issues/4540)) ([28bddcc](https://github.com/JiRaska/open-bank-oss/commit/28bddcc13c1e52c9dc8354babdd88f0295ebb7f2))
* **governance:** add gate lifecycle metadata gate, split selftest_seconds ([#4521](https://github.com/JiRaska/open-bank-oss/issues/4521)) ([d9951da](https://github.com/JiRaska/open-bank-oss/commit/d9951dab5e68c43c9328eeb702369c0f08e7672f))

## [0.111.3](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.111.2...admin-ui-v0.111.3) (2026-08-13)


### Bug Fixes

* **analytics-sink:** materialise the ADR-0210 D2 party key as a ClickHouse view ([#4520](https://github.com/JiRaska/open-bank-oss/issues/4520)) ([3aa3598](https://github.com/JiRaska/open-bank-oss/commit/3aa359899951d96fe6c5914cce44dcecd6436a11))

## [0.111.2](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.111.1...admin-ui-v0.111.2) (2026-08-13)


### Bug Fixes

* **admin-ui:** call agent team swarm ([#4517](https://github.com/JiRaska/open-bank-oss/issues/4517)) ([ebfc7bb](https://github.com/JiRaska/open-bank-oss/commit/ebfc7bbd0d477f59cbeb986cffe22e6e3fb310fe))

## [0.111.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.111.0...admin-ui-v0.111.1) (2026-08-13)


### Bug Fixes

* **admin-ui:** call the agent collaboration a swarm, not a mesh ([#4506](https://github.com/JiRaska/open-bank-oss/issues/4506)) ([d2ad9e0](https://github.com/JiRaska/open-bank-oss/commit/d2ad9e0ba54abf688dcb3eeae815c2122f688885))

## [0.111.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.110.0...admin-ui-v0.111.0) (2026-08-13)


### Features

* **admin-ui:** explain AI mesh ([#4496](https://github.com/JiRaska/open-bank-oss/issues/4496)) ([ba3b451](https://github.com/JiRaska/open-bank-oss/commit/ba3b45176eb791a26f20479516de10501292f9ec))
* **campaign:** add marketer control room ([#4495](https://github.com/JiRaska/open-bank-oss/issues/4495)) ([5dc4141](https://github.com/JiRaska/open-bank-oss/commit/5dc414143c05815d43da3c50a3547db692e65356)), closes [#4476](https://github.com/JiRaska/open-bank-oss/issues/4476)

## [0.110.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.109.0...admin-ui-v0.110.0) (2026-08-13)


### Features

* **campaign:** add measured holdout experiments ([#4471](https://github.com/JiRaska/open-bank-oss/issues/4471)) ([8756228](https://github.com/JiRaska/open-bank-oss/commit/8756228553b5daa828762cace3a84457d3a4b816))

## [0.109.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.108.0...admin-ui-v0.109.0) (2026-08-13)


### Features

* **admin-ui:** visualize agent diagnostics ([#4489](https://github.com/JiRaska/open-bank-oss/issues/4489)) ([df9a38c](https://github.com/JiRaska/open-bank-oss/commit/df9a38c0faf044d1718590fa75567bffaa339228))

## [0.108.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.107.0...admin-ui-v0.108.0) (2026-08-13)


### Features

* **admin-ui:** humanize AIOps agent roster ([66ca219](https://github.com/JiRaska/open-bank-oss/commit/66ca219ba9e16dd511977f26be73798c1762721e)), closes [#4482](https://github.com/JiRaska/open-bank-oss/issues/4482)

## [0.107.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.106.0...admin-ui-v0.107.0) (2026-08-09)


### Features

* **case-coordinator:** deploy the swarm case-coordinator runtime via GitOps ([#4187](https://github.com/JiRaska/open-bank-oss/issues/4187)) ([#4236](https://github.com/JiRaska/open-bank-oss/issues/4236)) ([46a8066](https://github.com/JiRaska/open-bank-oss/commit/46a8066ae0c0d91fdf37799db5e2b61b9b585532))

## [0.106.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.105.0...admin-ui-v0.106.0) (2026-08-09)


### Features

* **engagement:** expose a party's active adverse states as a read API ([#4302](https://github.com/JiRaska/open-bank-oss/issues/4302)) ([8617fa9](https://github.com/JiRaska/open-bank-oss/commit/8617fa9e5502c80accb1b5154acbedbef01a1e0a)), closes [#4265](https://github.com/JiRaska/open-bank-oss/issues/4265)
* **governance:** guard prod-readiness attestation format and freshness ([#2365](https://github.com/JiRaska/open-bank-oss/issues/2365)) ([#3929](https://github.com/JiRaska/open-bank-oss/issues/3929)) ([5a1ae1c](https://github.com/JiRaska/open-bank-oss/commit/5a1ae1cff97167d8cd78e0ad2e8525e13ea268a8))

## [0.105.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.104.0...admin-ui-v0.105.0) (2026-08-08)


### Features

* **admin-ui:** swarm case list + thread view over the Temporal case history ([#4186](https://github.com/JiRaska/open-bank-oss/issues/4186)) ([#4235](https://github.com/JiRaska/open-bank-oss/issues/4235)) ([c774330](https://github.com/JiRaska/open-bank-oss/commit/c7743304b9cbcbfaa97b545008b66a3dee3150a5))

## [0.104.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.103.2...admin-ui-v0.104.0) (2026-08-08)


### Features

* **authz-policy-auditor:** wire ADR-0148 prompt registry and LLM gateway (ADR-0167) ([#3775](https://github.com/JiRaska/open-bank-oss/issues/3775)) ([06aedd6](https://github.com/JiRaska/open-bank-oss/commit/06aedd6dd2176934298b997808d6ad23566d88ae))


### Security

* **admin-ui:** pin nanoid to 3.3.17 for CVE-2026-67213 ([#4153](https://github.com/JiRaska/open-bank-oss/issues/4153)) ([f50fb95](https://github.com/JiRaska/open-bank-oss/commit/f50fb95a23b481a2e552e3852bd403104f00ff92)), closes [#4023](https://github.com/JiRaska/open-bank-oss/issues/4023)

## [0.103.2](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.103.1...admin-ui-v0.103.2) (2026-08-08)


### Bug Fixes

* **admin-ui:** stop the ⌘K palette reading a stale result list on keydown ([#4142](https://github.com/JiRaska/open-bank-oss/issues/4142)) ([3f2a3c4](https://github.com/JiRaska/open-bank-oss/commit/3f2a3c444824a409b7b787edc7a0b91d5000e433)), closes [#3886](https://github.com/JiRaska/open-bank-oss/issues/3886)

## [0.103.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.103.0...admin-ui-v0.103.1) (2026-08-08)


### Bug Fixes

* **engagement:** add the missing governance.yaml — main is red without it ([#4114](https://github.com/JiRaska/open-bank-oss/issues/4114)) ([a4a94c4](https://github.com/JiRaska/open-bank-oss/commit/a4a94c429eae56fee86e4d5be1abde9c3ccf0245))

## [0.103.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.102.0...admin-ui-v0.103.0) (2026-08-07)


### Features

* **agent:** capture the charter-declared model id on every MCP tool-call audit event ([#3693](https://github.com/JiRaska/open-bank-oss/issues/3693)) ([9292c7d](https://github.com/JiRaska/open-bank-oss/commit/9292c7db493925530ce22b0a2638186de3d9eb3e)), closes [#3667](https://github.com/JiRaska/open-bank-oss/issues/3667)

## [0.102.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.101.0...admin-ui-v0.102.0) (2026-08-07)


### Features

* **case-coordinator-agent:** create module and register in rules.yaml (ADR-0244) ([#3772](https://github.com/JiRaska/open-bank-oss/issues/3772)) ([fbde2b6](https://github.com/JiRaska/open-bank-oss/commit/fbde2b65efed06296d96c8bb6e5cb7a2801a54a3))

## [0.101.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.100.0...admin-ui-v0.101.0) (2026-08-07)


### Features

* **campaign:** record conversions from product events (ADR-0245) ([#3977](https://github.com/JiRaska/open-bank-oss/issues/3977)) ([0a14c46](https://github.com/JiRaska/open-bank-oss/commit/0a14c46c3793c6f8ada3a42717f44f0b1cb02885))

## [0.100.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.99.0...admin-ui-v0.100.0) (2026-08-07)


### Features

* **admin-ui:** author campaign stop and step conditions on the canvas ([#3936](https://github.com/JiRaska/open-bank-oss/issues/3936)) ([7b4aa76](https://github.com/JiRaska/open-bank-oss/commit/7b4aa760b817b6f00b32cb07cac97aa931a950a8))

## [0.99.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.98.0...admin-ui-v0.99.0) (2026-08-06)


### Features

* **campaign,notification:** tell a delivered message from an accepted handoff (ADR-0239) ([#3838](https://github.com/JiRaska/open-bank-oss/issues/3838)) ([789d662](https://github.com/JiRaska/open-bank-oss/commit/789d6626fde13ab48cd72806a07b7c4e6c19ed0e))

## [0.98.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.97.0...admin-ui-v0.98.0) (2026-08-06)


### Features

* **docs-truth-agent:** wire prompt registry and LLM gateway ([#3787](https://github.com/JiRaska/open-bank-oss/issues/3787)) ([1d00fdd](https://github.com/JiRaska/open-bank-oss/commit/1d00fddf7c67c76f2c020bae669a61c15503b947)), closes [#3786](https://github.com/JiRaska/open-bank-oss/issues/3786)

## [0.97.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.96.0...admin-ui-v0.97.0) (2026-08-06)


### Features

* **campaign:** deliver campaign steps on push as well as email ([#3584](https://github.com/JiRaska/open-bank-oss/issues/3584)) ([d5fdaf3](https://github.com/JiRaska/open-bank-oss/commit/d5fdaf3f321e433c6a602892bd99398cf517f12a))

## [0.96.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.95.0...admin-ui-v0.96.0) (2026-08-06)


### Features

* **governance-auditor:** wire prompt registry and LLM gateway seam ([#3783](https://github.com/JiRaska/open-bank-oss/issues/3783)) ([226f9bf](https://github.com/JiRaska/open-bank-oss/commit/226f9bf131b48fe4ccac85481f4c93455a1bb640))

## [0.95.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.94.0...admin-ui-v0.95.0) (2026-08-06)


### Features

* **campaign:** stop journeys at the campaign's own send cap (ADR-0200 D1, [#3585](https://github.com/JiRaska/open-bank-oss/issues/3585) slice 1) ([#3635](https://github.com/JiRaska/open-bank-oss/issues/3635)) ([9c513e8](https://github.com/JiRaska/open-bank-oss/commit/9c513e83dfc19300a9afe543026ec891063783d3))

## [0.94.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.93.0...admin-ui-v0.94.0) (2026-08-06)


### Features

* **delegation:** snapshot counterparty display names onto a grant ([#3797](https://github.com/JiRaska/open-bank-oss/issues/3797)) ([5bc41f6](https://github.com/JiRaska/open-bank-oss/commit/5bc41f6f4735384fc65388d9a5854a3ce88f4b1d))
* **flaky-test-hunter:** register prompt registry and wire LlmDiagnosisAdapter to shared gateway ([#3810](https://github.com/JiRaska/open-bank-oss/issues/3810)) ([8b94785](https://github.com/JiRaska/open-bank-oss/commit/8b9478502942572d819d78f4ef32c8b8a2d16224))

## [0.93.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.92.1...admin-ui-v0.93.0) (2026-08-06)


### Features

* **release-steward:** wire prompt registry and LLM gateway ([#3785](https://github.com/JiRaska/open-bank-oss/issues/3785)) ([17679d7](https://github.com/JiRaska/open-bank-oss/commit/17679d7b6328208c6845e41a13ab6e034a4ce680)), closes [#3784](https://github.com/JiRaska/open-bank-oss/issues/3784)

## [0.92.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.92.0...admin-ui-v0.92.1) (2026-08-05)


### Security

* **admin-ui:** GDPR privacy notice, a11y fixes, security.txt + DNS SPF drift fix ([#3788](https://github.com/JiRaska/open-bank-oss/issues/3788)) ([78a4f49](https://github.com/JiRaska/open-bank-oss/commit/78a4f49ca727451457e3c1483c626c0c60002e43))

## [0.92.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.91.5...admin-ui-v0.92.0) (2026-08-05)


### Features

* **finops-agent:** wire ADR-0148 prompt registry and LLM gateway (ADR-0112 P4) ([407c1b3](https://github.com/JiRaska/open-bank-oss/commit/407c1b3cd175b32c443077edbcfcbf4e28cc0248))

## [0.91.5](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.91.4...admin-ui-v0.91.5) (2026-08-05)


### Bug Fixes

* **admin-ui:** Date.now() purity fixes + pin OriginationPipeline test clock ([#3717](https://github.com/JiRaska/open-bank-oss/issues/3717)) ([c0d881e](https://github.com/JiRaska/open-bank-oss/commit/c0d881eddb5d90e7318f9ee5a5924d009985d879))

## [0.91.4](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.91.3...admin-ui-v0.91.4) (2026-08-04)


### Bug Fixes

* **admin-ui:** make cluster-topology image fallback honest about unknowns ([#3720](https://github.com/JiRaska/open-bank-oss/issues/3720)) ([1e607cd](https://github.com/JiRaska/open-bank-oss/commit/1e607cd2f31ded70e63749f35427bd473c10a2b1)), closes [#3630](https://github.com/JiRaska/open-bank-oss/issues/3630)

## [0.91.3](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.91.2...admin-ui-v0.91.3) (2026-08-03)


### Bug Fixes

* **admin-ui:** stop single-use refresh tokens logging active operators out ([#3600](https://github.com/JiRaska/open-bank-oss/issues/3600)) ([73617ab](https://github.com/JiRaska/open-bank-oss/commit/73617ab250c958a9873d60f402e38df0e529d317))

## [0.91.2](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.91.1...admin-ui-v0.91.2) (2026-08-03)


### Bug Fixes

* **admin-ui:** build with webpack so GlitchTip gets source maps at all ([#3611](https://github.com/JiRaska/open-bank-oss/issues/3611)) ([7cf9ba1](https://github.com/JiRaska/open-bank-oss/commit/7cf9ba1912bf47c2291144c6a6b1cf572e2583c4))

## [0.91.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.91.0...admin-ui-v0.91.1) (2026-08-03)


### Bug Fixes

* **admin-ui:** revert the jsdom 30 bump — it disabled the whole test suite ([#3576](https://github.com/JiRaska/open-bank-oss/issues/3576)) ([e407bbf](https://github.com/JiRaska/open-bank-oss/commit/e407bbfee5f3d6ef0ae158fe5f6c337a5b8e8528))

## [0.91.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.90.2...admin-ui-v0.91.0) (2026-08-03)


### Features

* **governance:** extend governance-auditor money-path read-only scope ([#3319](https://github.com/JiRaska/open-bank-oss/issues/3319)) ([5510c0f](https://github.com/JiRaska/open-bank-oss/commit/5510c0f83a701fafc12faf6d4182ca097dd8878a))

## [0.90.2](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.90.1...admin-ui-v0.90.2) (2026-08-03)


### Bug Fixes

* **admin-ui:** refresh the customer-app dossier version — it is blocking every PR ([#3561](https://github.com/JiRaska/open-bank-oss/issues/3561)) ([653d1be](https://github.com/JiRaska/open-bank-oss/commit/653d1bed0ea6d20f493898252e30336beb798bbd))

## [0.90.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.90.0...admin-ui-v0.90.1) (2026-08-03)


### Bug Fixes

* **governance:** gate the comments — prose naming a file or repo that does not exist ([#3515](https://github.com/JiRaska/open-bank-oss/issues/3515)) ([0e93874](https://github.com/JiRaska/open-bank-oss/commit/0e93874ea31eb43900bead5f6a4353b056a9977f))

## [0.90.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.89.1...admin-ui-v0.90.0) (2026-08-03)


### Features

* **sanctions:** serve the checker's pending-approvals queue ([#3506](https://github.com/JiRaska/open-bank-oss/issues/3506)) ([a1b9010](https://github.com/JiRaska/open-bank-oss/commit/a1b9010628461acb36d2c11135bfe1c96a83cbd7))

## [0.89.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.89.0...admin-ui-v0.89.1) (2026-08-02)


### Bug Fixes

* **admin-ui:** convert the enrolment table to the house style too ([#3497](https://github.com/JiRaska/open-bank-oss/issues/3497)) ([3ec520a](https://github.com/JiRaska/open-bank-oss/commit/3ec520a518abd520df095207919412b98d7a7bed))

## [0.89.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.88.1...admin-ui-v0.89.0) (2026-08-02)


### Features

* **admin-ui:** read-only backoffice delegation console ([#3510](https://github.com/JiRaska/open-bank-oss/issues/3510)) ([8aed038](https://github.com/JiRaska/open-bank-oss/commit/8aed038886140f511841464d6dc713cc8ed0abc9)), closes [#2990](https://github.com/JiRaska/open-bank-oss/issues/2990)

## [0.88.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.88.0...admin-ui-v0.88.1) (2026-08-02)


### Bug Fixes

* **admin-ui:** render the campaign tables in the console's own style ([#3480](https://github.com/JiRaska/open-bank-oss/issues/3480)) ([32a2cb1](https://github.com/JiRaska/open-bank-oss/commit/32a2cb186da898e4079c33822513f859e9115ec2))

## [0.88.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.87.3...admin-ui-v0.88.0) (2026-08-02)


### Features

* **admin-ui:** let an operator dispose of a sanctions hit ([#3465](https://github.com/JiRaska/open-bank-oss/issues/3465)) ([3c00e90](https://github.com/JiRaska/open-bank-oss/commit/3c00e90cbd83ddfba2d0d6625f6ff83a01d03fc5)), closes [#3334](https://github.com/JiRaska/open-bank-oss/issues/3334)

## [0.87.3](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.87.2...admin-ui-v0.87.3) (2026-08-02)


### Bug Fixes

* **infra:** restore the three non-Quarkus Dockerfiles and make their exemption falsifiable ([#3439](https://github.com/JiRaska/open-bank-oss/issues/3439)) ([d75c714](https://github.com/JiRaska/open-bank-oss/commit/d75c7146271b7f1fd3e7cf0a7fe223c3c0936be5))

## [0.87.2](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.87.1...admin-ui-v0.87.2) (2026-08-02)


### Bug Fixes

* **infra:** make the per-service Dockerfiles honest, and keep them that way ([#3392](https://github.com/JiRaska/open-bank-oss/issues/3392)) ([21f2ff4](https://github.com/JiRaska/open-bank-oss/commit/21f2ff497fffb782162a5f8333ac6fff97d6c171)), closes [#3016](https://github.com/JiRaska/open-bank-oss/issues/3016)

## [0.87.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.87.0...admin-ui-v0.87.1) (2026-08-02)


### Bug Fixes

* **admin-ui:** make the campaign builder legible to a marketer ([#3373](https://github.com/JiRaska/open-bank-oss/issues/3373)) ([24d01b6](https://github.com/JiRaska/open-bank-oss/commit/24d01b613be2e4d644a0ac515a43408df9d491b5))

## [0.87.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.86.0...admin-ui-v0.87.0) (2026-08-02)


### Features

* **admin-ui:** read the aggregate endpoints, and stop apologising for a cap ([#3372](https://github.com/JiRaska/open-bank-oss/issues/3372)) ([7faebec](https://github.com/JiRaska/open-bank-oss/commit/7faebec84eb4a5a5a65f7ec2556824ec2e5696b0))

## [0.86.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.85.0...admin-ui-v0.86.0) (2026-08-02)


### Features

* **admin-ui:** build campaigns on a canvas instead of filling in a form ([#3323](https://github.com/JiRaska/open-bank-oss/issues/3323)) ([bd63976](https://github.com/JiRaska/open-bank-oss/commit/bd6397629292e03e2c0c52595bb384a807ce2384))

## [0.85.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.84.0...admin-ui-v0.85.0) (2026-08-02)


### Features

* **admin-ui:** show party names on the campaign screen, not truncated UUIDs ([#3310](https://github.com/JiRaska/open-bank-oss/issues/3310)) ([46b35b9](https://github.com/JiRaska/open-bank-oss/commit/46b35b9fe7b2f95fbd350555c97d837ee37ff774))

## [0.84.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.83.0...admin-ui-v0.84.0) (2026-08-02)


### Features

* **admin-ui:** lead the campaign people section with counts, not a list of UUIDs ([#3304](https://github.com/JiRaska/open-bank-oss/issues/3304)) ([2f2f21a](https://github.com/JiRaska/open-bank-oss/commit/2f2f21ad2ea7fb0d744f7e78eb9f269cb0a1e915))

## [0.83.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.82.1...admin-ui-v0.83.0) (2026-08-02)


### Features

* **admin-ui:** give the campaign list a lifecycle board instead of an inventory table ([#3287](https://github.com/JiRaska/open-bank-oss/issues/3287)) ([d98c6a3](https://github.com/JiRaska/open-bank-oss/commit/d98c6a34176dca188cfcc3520bb0fa96d902386c))
* **admin-ui:** make the lending console a credit desk, not a table dump ([#3279](https://github.com/JiRaska/open-bank-oss/issues/3279)) ([118021d](https://github.com/JiRaska/open-bank-oss/commit/118021d8c2089a38cccf4f5c66b4eb976de15bf0))

## [0.82.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.82.0...admin-ui-v0.82.1) (2026-08-02)


### Bug Fixes

* **admin-ui:** stage the origination Kotlin so the image build can derive its graph ([#3286](https://github.com/JiRaska/open-bank-oss/issues/3286)) ([a585898](https://github.com/JiRaska/open-bank-oss/commit/a5858989fdeab10f447e41ad5dfba26934802f36))

## [0.82.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.81.0...admin-ui-v0.82.0) (2026-08-02)


### Features

* **admin-ui:** draw the campaign journey as a flow, not a bar ([#3262](https://github.com/JiRaska/open-bank-oss/issues/3262)) ([9bbec95](https://github.com/JiRaska/open-bank-oss/commit/9bbec95dca6cff2f0c1c0abd95c0363facc3253b))

## [0.81.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.80.2...admin-ui-v0.81.0) (2026-08-02)


### Features

* **admin-ui:** show a loan application's real path through the ADR-0211 lifecycle ([#3236](https://github.com/JiRaska/open-bank-oss/issues/3236)) ([451012a](https://github.com/JiRaska/open-bank-oss/commit/451012a65899851ecec56264b6258ba9b1c4e8c7))

## [0.80.2](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.80.1...admin-ui-v0.80.2) (2026-08-02)


### Bug Fixes

* **admin-ui:** stop tagging every GlitchTip event with a release nobody ships ([#3243](https://github.com/JiRaska/open-bank-oss/issues/3243)) ([8d321a8](https://github.com/JiRaska/open-bank-oss/commit/8d321a801c5cefa93f3f3a44bf2e77ab5aaf455a))

## [0.80.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.80.0...admin-ui-v0.80.1) (2026-08-02)


### Bug Fixes

* **admin-ui:** the campaign detail bundle handed journey the summary result ([#3213](https://github.com/JiRaska/open-bank-oss/issues/3213)) ([37a132a](https://github.com/JiRaska/open-bank-oss/commit/37a132a6fd568e292d9401f71b742f6515ef6d4b))

## [0.80.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.79.0...admin-ui-v0.80.0) (2026-08-01)


### Features

* **admin-ui:** a four-eyes console for credit compliance pack activation ([#3190](https://github.com/JiRaska/open-bank-oss/issues/3190)) ([8642767](https://github.com/JiRaska/open-bank-oss/commit/86427672456506b28894536d47a0b6db20cbcd90))

## [0.79.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.78.2...admin-ui-v0.79.0) (2026-08-01)


### Features

* **campaign:** show the journey as a funnel, not a table of enums ([#3191](https://github.com/JiRaska/open-bank-oss/issues/3191)) ([6bc3dda](https://github.com/JiRaska/open-bank-oss/commit/6bc3dda5b1ec1ab094335dfcf23e6c6337552aa4))

## [0.78.2](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.78.1...admin-ui-v0.78.2) (2026-08-01)


### Bug Fixes

* **ci:** make the customer-app dossier check actually enforce, and refresh it ([#3179](https://github.com/JiRaska/open-bank-oss/issues/3179)) ([6bb6bdf](https://github.com/JiRaska/open-bank-oss/commit/6bb6bdfc9253302c51502c96c74a7766a0b94500))

## [0.78.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.78.0...admin-ui-v0.78.1) (2026-08-01)


### Security

* **admin-ui:** hold the public demo account to least privilege in each tool, and deny it Alertmanager ([#3156](https://github.com/JiRaska/open-bank-oss/issues/3156)) ([408caf9](https://github.com/JiRaska/open-bank-oss/commit/408caf9351be7d183257d92a908cc1ba92b09c78)), closes [#3071](https://github.com/JiRaska/open-bank-oss/issues/3071)

## [0.78.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.77.0...admin-ui-v0.78.0) (2026-08-01)


### Features

* **admin-ui:** put Alertmanager and Pyrra behind the identity-aware edge gate ([#3150](https://github.com/JiRaska/open-bank-oss/issues/3150)) ([6cc27d6](https://github.com/JiRaska/open-bank-oss/commit/6cc27d62b3ee20ec8a8f2beb123011e97afb5420)), closes [#3071](https://github.com/JiRaska/open-bank-oss/issues/3071)

## [0.77.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.76.0...admin-ui-v0.77.0) (2026-08-01)


### Features

* **admin-ui:** serve Grafana behind an identity-aware edge gate, not a port-forward ([#3072](https://github.com/JiRaska/open-bank-oss/issues/3072)) ([85feb82](https://github.com/JiRaska/open-bank-oss/commit/85feb826d99d3590e73baa79bdfb05d3c3a704e5)), closes [#3071](https://github.com/JiRaska/open-bank-oss/issues/3071)

## [0.76.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.75.0...admin-ui-v0.76.0) (2026-08-01)


### Features

* **campaign:** campaign authoring in the console, with the four-eyes gate intact ([#3110](https://github.com/JiRaska/open-bank-oss/issues/3110)) ([4e071db](https://github.com/JiRaska/open-bank-oss/commit/4e071db22b18bb05dd40221ac90f3425fcfc5b38))

## [0.75.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.74.0...admin-ui-v0.75.0) (2026-08-01)


### Features

* **campaign:** page and filter the send log instead of reading it whole ([#3111](https://github.com/JiRaska/open-bank-oss/issues/3111)) ([da87baa](https://github.com/JiRaska/open-bank-oss/commit/da87baad0c7d43eafe282a1777f11093a2ddc74a))

## [0.74.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.73.0...admin-ui-v0.74.0) (2026-08-01)


### Features

* **campaign:** make the segment catalogue code-defined and visible to marketers ([#3055](https://github.com/JiRaska/open-bank-oss/issues/3055)) ([baa7b6c](https://github.com/JiRaska/open-bank-oss/commit/baa7b6c8729a47eefbf359a0c64cb94d95742dd5))

## [0.73.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.72.2...admin-ui-v0.73.0) (2026-08-01)


### Features

* **admin-ui:** make the campaign console readable by the people who will use it ([#3037](https://github.com/JiRaska/open-bank-oss/issues/3037)) ([b68590e](https://github.com/JiRaska/open-bank-oss/commit/b68590ea4314486bebeb29d6a6a0f14306e23677))

## [0.72.2](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.72.1...admin-ui-v0.72.2) (2026-08-01)


### Bug Fixes

* **admin-ui:** server routes cannot fetch a relative URL — this is why the console said "not responding" ([#3022](https://github.com/JiRaska/open-bank-oss/issues/3022)) ([5d176f6](https://github.com/JiRaska/open-bank-oss/commit/5d176f68c46281e2e2e0c26a2becfe4b86fc29e1))

## [0.72.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.72.0...admin-ui-v0.72.1) (2026-08-01)


### Bug Fixes

* **admin-ui:** register campaign-service in the BFF map, and guard the direction nobody checked ([#2997](https://github.com/JiRaska/open-bank-oss/issues/2997)) ([964a8d8](https://github.com/JiRaska/open-bank-oss/commit/964a8d874bbf33abdca34177dc6a135923f09165))

## [0.72.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.71.0...admin-ui-v0.72.0) (2026-07-31)


### Features

* **admin-ui:** read-only campaign console — what ran, who was enrolled, what was suppressed ([#2974](https://github.com/JiRaska/open-bank-oss/issues/2974)) ([02636cc](https://github.com/JiRaska/open-bank-oss/commit/02636cc547a87dc0c192cf4b43817b94e52243d4))

## [0.71.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.70.0...admin-ui-v0.71.0) (2026-07-31)


### Features

* **admin-ui:** full OBO session flow in the relay — create, exchange, bind (ADR-0224 D2) ([#2850](https://github.com/JiRaska/open-bank-oss/issues/2850)) ([7915cdf](https://github.com/JiRaska/open-bank-oss/commit/7915cdf736d9e6c70830a6e0d83faa88d4e5bb25))

## [0.70.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.69.0...admin-ui-v0.70.0) (2026-07-31)


### Features

* **feedback:** alert on bug reports and add the screen-feedback board (ADR-0192) ([#2657](https://github.com/JiRaska/open-bank-oss/issues/2657)) ([619195c](https://github.com/JiRaska/open-bank-oss/commit/619195c3b58aca8626e33ed26e053dbd6ecc4c97))

## [0.69.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.68.0...admin-ui-v0.69.0) (2026-07-31)


### Features

* **admin-ui:** federated approval inbox — domain maker-checker queues on /approvals (ADR-0227 D2) ([#2792](https://github.com/JiRaska/open-bank-oss/issues/2792)) ([4d748f5](https://github.com/JiRaska/open-bank-oss/commit/4d748f5c3afbb0cbb6848c80e1f34424aa770c44))
* **admin-ui:** no mock data — real session profile in settings, drop hardcoded technical-accounts page (ADR-0231 D2) ([#2788](https://github.com/JiRaska/open-bank-oss/issues/2788)) ([350325f](https://github.com/JiRaska/open-bank-oss/commit/350325fba300e080617fb345bf2e8e295094a79e))
* **admin-ui:** SDD console — fleet-wide mandate queue with status filter (ADR-0230 D3) ([#2807](https://github.com/JiRaska/open-bank-oss/issues/2807)) ([6b3690b](https://github.com/JiRaska/open-bank-oss/commit/6b3690bd03a549aeb1062a31b8fcf1adcb648987))

## [0.68.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.67.0...admin-ui-v0.68.0) (2026-07-31)


### Features

* **admin-ui:** persona workspace pinned in the sidebar (ADR-0229 D4, first cut) ([#2790](https://github.com/JiRaska/open-bank-oss/issues/2790)) ([7fd4546](https://github.com/JiRaska/open-bank-oss/commit/7fd45469d3b382bd56876e82d87f490e3a3f6446))

## [0.67.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.66.0...admin-ui-v0.67.0) (2026-07-31)


### Features

* **admin-ui:** fraud analyst console — the REVIEW queue finally visible (ADR-0230 D2) ([#2804](https://github.com/JiRaska/open-bank-oss/issues/2804)) ([15a8943](https://github.com/JiRaska/open-bank-oss/commit/15a894331a3b584030a919dca742e4a83519419a))

## [0.66.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.65.0...admin-ui-v0.66.0) (2026-07-31)


### Features

* **admin-ui:** EntityChip navigation standard — party on account detail, related accounts on party detail (ADR-0231 D3) ([#2789](https://github.com/JiRaska/open-bank-oss/issues/2789)) ([d8e1201](https://github.com/JiRaska/open-bank-oss/commit/d8e1201d15c0daff15c243f1e68e634428433e15))

## [0.65.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.64.0...admin-ui-v0.65.0) (2026-07-31)


### Features

* **admin-ui:** lending console — origination queue + active-loan portfolio (ADR-0230 D1) ([#2794](https://github.com/JiRaska/open-bank-oss/issues/2794)) ([091b847](https://github.com/JiRaska/open-bank-oss/commit/091b847c047bdf62e56cd617aa18d2d238085576))

## [0.64.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.63.1...admin-ui-v0.64.0) (2026-07-31)


### Features

* **admin-ui:** entity-resolution facade /api/entities/resolve (ADR-0228 D2) ([#2782](https://github.com/JiRaska/open-bank-oss/issues/2782)) ([c6de1ba](https://github.com/JiRaska/open-bank-oss/commit/c6de1bac2ea3c19cacbb37ad4413c756840fc43c))

## [0.63.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.63.0...admin-ui-v0.63.1) (2026-07-31)


### Bug Fixes

* **admin-ui:** admit KYC four-eyes and SUPERVISOR roles to the UI permission matrix ([#2769](https://github.com/JiRaska/open-bank-oss/issues/2769)) ([51dfe14](https://github.com/JiRaska/open-bank-oss/commit/51dfe14572dc7e3a580230fb366835d681c9aee1))

## [0.63.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.62.3...admin-ui-v0.63.0) (2026-07-29)


### Features

* **finops:** run the ADR-0057 tier classifier daily and surface it in the admin-ui ([#2701](https://github.com/JiRaska/open-bank-oss/issues/2701)) ([de43838](https://github.com/JiRaska/open-bank-oss/commit/de438382f4b4d720608530a83a70dba252b8c289))

## [0.62.3](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.62.2...admin-ui-v0.62.3) (2026-07-27)


### Bug Fixes

* **admin-ui:** stop claiming compliance on database columns nothing reads ([#2667](https://github.com/JiRaska/open-bank-oss/issues/2667)) ([81be804](https://github.com/JiRaska/open-bank-oss/commit/81be8044751d5407f4965a0250e94988009ff2ad)), closes [#2370](https://github.com/JiRaska/open-bank-oss/issues/2370)

## [0.62.2](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.62.1...admin-ui-v0.62.2) (2026-07-26)


### Bug Fixes

* **admin-ui:** stamp committed derived artifacts from the input commit, not the wall clock ([#2626](https://github.com/JiRaska/open-bank-oss/issues/2626)) ([06bf5e1](https://github.com/JiRaska/open-bank-oss/commit/06bf5e112d5b30aa1ab6c72a05fce8d455508f8b)), closes [#2621](https://github.com/JiRaska/open-bank-oss/issues/2621)

## [0.62.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.62.0...admin-ui-v0.62.1) (2026-07-26)


### Bug Fixes

* **admin-ui:** commit a lookup result only if it is still the current one ([#2612](https://github.com/JiRaska/open-bank-oss/issues/2612)) ([92ea7cf](https://github.com/JiRaska/open-bank-oss/commit/92ea7cf07de42bb30df45f966ca3bd47f479c2a5)), closes [#2598](https://github.com/JiRaska/open-bank-oss/issues/2598)

## [0.62.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.61.1...admin-ui-v0.62.0) (2026-07-26)


### Features

* **admin-ui:** search Customer 360 and Consents by name, not by party UUID ([#2604](https://github.com/JiRaska/open-bank-oss/issues/2604)) ([eab0ff5](https://github.com/JiRaska/open-bank-oss/commit/eab0ff5430fb9c965878fe96295a6fe8f071767b)), closes [#2598](https://github.com/JiRaska/open-bank-oss/issues/2598)

## [0.61.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.61.0...admin-ui-v0.61.1) (2026-07-26)


### Bug Fixes

* **admin-ui:** Customer 360 matched no accounts — wrong casing, wrong table ([#2593](https://github.com/JiRaska/open-bank-oss/issues/2593)) ([bad9836](https://github.com/JiRaska/open-bank-oss/commit/bad983670dcb0749969eb6a4c97beaa89a9d3d56))

## [0.61.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.60.0...admin-ui-v0.61.0) (2026-07-26)


### Features

* **admin-ui:** Customer 360 over the analytics silver layer (ADR-0210) ([#2580](https://github.com/JiRaska/open-bank-oss/issues/2580)) ([5766808](https://github.com/JiRaska/open-bank-oss/commit/5766808282b061bd00853500ec83741aee761463))

## [0.60.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.59.0...admin-ui-v0.60.0) (2026-07-26)


### Features

* **admin-ui:** add the consents page (ADR-0208 D1 second consumer) ([#2568](https://github.com/JiRaska/open-bank-oss/issues/2568)) ([c164c1a](https://github.com/JiRaska/open-bank-oss/commit/c164c1a710b57f8b06b3024c1afc02902b7c6ff2))

## [0.59.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.58.2...admin-ui-v0.59.0) (2026-07-26)


### Features

* **admin-ui:** add the components/ui primitive layer and one status vocabulary (ADR-0208 D1/D2) ([#2556](https://github.com/JiRaska/open-bank-oss/issues/2556)) ([f98baca](https://github.com/JiRaska/open-bank-oss/commit/f98baca9910f2e14a183a024e54398c89b2306e9))

## [0.58.2](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.58.1...admin-ui-v0.58.2) (2026-07-26)


### Bug Fixes

* **admin-ui:** correct two stale GDPR rows on the compliance page ([#2552](https://github.com/JiRaska/open-bank-oss/issues/2552)) ([a6e5eb4](https://github.com/JiRaska/open-bank-oss/commit/a6e5eb4315dba16fce2970c17515c888f8c175ed)), closes [#2370](https://github.com/JiRaska/open-bank-oss/issues/2370)

## [0.58.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.58.0...admin-ui-v0.58.1) (2026-07-25)


### Bug Fixes

* **admin-ui:** stop displaying the card network name on read-only rows ([#2337](https://github.com/JiRaska/open-bank-oss/issues/2337)) ([ba74a4c](https://github.com/JiRaska/open-bank-oss/commit/ba74a4cf89f287c55f0d51985632643e096643b3))

## [0.58.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.57.0...admin-ui-v0.58.0) (2026-07-25)


### Features

* **admin-ui:** full operator card management — detail view, limits/controls, issue flow ([#2252](https://github.com/JiRaska/open-bank-oss/issues/2252)) ([ddadce2](https://github.com/JiRaska/open-bank-oss/commit/ddadce22b9db38e4a79ed8437d13c2f126ea49c9))

## [0.57.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.56.0...admin-ui-v0.57.0) (2026-07-25)


### Features

* **admin-ui:** drive the card lifecycle from the portal, and show what the states are ([#2244](https://github.com/JiRaska/open-bank-oss/issues/2244)) ([d86b987](https://github.com/JiRaska/open-bank-oss/commit/d86b9870baa339e7bc89c52fc1092504e0eefc5f))

## [0.56.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.55.4...admin-ui-v0.56.0) (2026-07-25)


### Features

* **balance:** surface the future-value-dated pipeline on the reconciliation report (ADR-0178 Phase 3) ([#2175](https://github.com/JiRaska/open-bank-oss/issues/2175)) ([0a6610e](https://github.com/JiRaska/open-bank-oss/commit/0a6610e99ff5753b1dc1a5e7629d28ba608a0154))

## [0.55.4](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.55.3...admin-ui-v0.55.4) (2026-07-25)


### Bug Fixes

* **admin-ui:** drop stale glob override, lifting brace-expansion to 5.0.8 ([#2154](https://github.com/JiRaska/open-bank-oss/issues/2154)) ([d3af301](https://github.com/JiRaska/open-bank-oss/commit/d3af301b2ba4137e6ec2adddd1d938cec8407498))

## [0.55.3](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.55.2...admin-ui-v0.55.3) (2026-07-24)


### Bug Fixes

* **admin-ui:** onboarding funnel board — ClickHouse alias collision on sign_outcomes ([#2115](https://github.com/JiRaska/open-bank-oss/issues/2115)) ([37ab156](https://github.com/JiRaska/open-bank-oss/commit/37ab156672eddf7f0ad8d34b0c903b30fd2d62c7))

## [0.55.2](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.55.1...admin-ui-v0.55.2) (2026-07-24)


### Bug Fixes

* **admin-ui:** resync package-lock with react-is@17.0.2 ([#2040](https://github.com/JiRaska/open-bank-oss/issues/2040)) ([e93d30f](https://github.com/JiRaska/open-bank-oss/commit/e93d30f73dda0babe3608fd86f25165df50ae385)), closes [#2037](https://github.com/JiRaska/open-bank-oss/issues/2037)

## [0.55.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.55.0...admin-ui-v0.55.1) (2026-07-23)


### Bug Fixes

* **admin-ui:** add react-is for recharts on the onboarding analytics board ([#2008](https://github.com/JiRaska/open-bank-oss/issues/2008)) ([d505c77](https://github.com/JiRaska/open-bank-oss/commit/d505c77fb64077084c4f231782a1a4172670f62b))

## [0.55.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.54.4...admin-ui-v0.55.0) (2026-07-23)


### Features

* **onboarding:** business funnel analytics — edge events + ClickHouse + admin board + alerts ([#1974](https://github.com/JiRaska/open-bank-oss/issues/1974)) ([7a14a79](https://github.com/JiRaska/open-bank-oss/commit/7a14a799967566fae36ac9c8eeecbb885b6d0668))

## [0.54.4](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.54.3...admin-ui-v0.54.4) (2026-07-23)


### Bug Fixes

* **admin-ui:** force sharp 0.35.0 via npm override (GHSA-f88m-g3jw-g9cj) ([#1906](https://github.com/JiRaska/open-bank-oss/issues/1906)) ([0f85d3c](https://github.com/JiRaska/open-bank-oss/commit/0f85d3c53fa1d78810b4319ab2a157c050a45f70))

## [0.54.3](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.54.2...admin-ui-v0.54.3) (2026-07-23)


### Bug Fixes

* **admin-ui:** bump next to 16.2.11, closing 9 Dependabot alerts ([#1903](https://github.com/JiRaska/open-bank-oss/issues/1903)) ([97097db](https://github.com/JiRaska/open-bank-oss/commit/97097db306df6709bc0d8b08289e31e5f3c6ba11))

## [0.54.2](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.54.1...admin-ui-v0.54.2) (2026-07-22)


### Bug Fixes

* **admin-ui:** bump brace-expansion and fast-uri off known CVEs/GHSAs ([#1887](https://github.com/JiRaska/open-bank-oss/issues/1887)) ([1aa4e7d](https://github.com/JiRaska/open-bank-oss/commit/1aa4e7d6d819d697e2b23831528d2a94fadb8866))

## [0.54.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.54.0...admin-ui-v0.54.1) (2026-07-20)


### Bug Fixes

* **admin-ui:** derive security-graph.json from real gitops manifests ([#1725](https://github.com/JiRaska/open-bank-oss/issues/1725)) ([5940ff3](https://github.com/JiRaska/open-bank-oss/commit/5940ff39e591da78538ff64b8008eb70be86f530)), closes [#1710](https://github.com/JiRaska/open-bank-oss/issues/1710)

## [0.54.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.53.0...admin-ui-v0.54.0) (2026-07-19)


### Features

* **admin-ui:** add a Temporal workflow flow page ([#1700](https://github.com/JiRaska/open-bank-oss/issues/1700)) ([0ef9de8](https://github.com/JiRaska/open-bank-oss/commit/0ef9de88b11654b050ea1138427fabed451533bf))

## [0.53.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.52.1...admin-ui-v0.53.0) (2026-07-19)


### Features

* **admin-ui:** add a data-lineage flow page ([#1693](https://github.com/JiRaska/open-bank-oss/issues/1693)) ([9106257](https://github.com/JiRaska/open-bank-oss/commit/9106257f67b29d1bccbf227afccdc9acc0c7ce46))

## [0.52.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.52.0...admin-ui-v0.52.1) (2026-07-19)


### Bug Fixes

* **admin-ui:** make compliance-controls live-signal join symmetric ([#1667](https://github.com/JiRaska/open-bank-oss/issues/1667)) ([a91bf26](https://github.com/JiRaska/open-bank-oss/commit/a91bf2626436b79400985794ab2db6f441f0f293)), closes [#1666](https://github.com/JiRaska/open-bank-oss/issues/1666)

## [0.52.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.51.0...admin-ui-v0.52.0) (2026-07-18)


### Features

* **admin-ui:** add an infrastructure topology page ([#1658](https://github.com/JiRaska/open-bank-oss/issues/1658)) ([361c909](https://github.com/JiRaska/open-bank-oss/commit/361c90952f24ae963b7dc5a59aa0f5495bffb7a3))

## [0.51.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.50.1...admin-ui-v0.51.0) (2026-07-18)


### Features

* **admin-ui:** animate the service map into a data-flow topology ([#1620](https://github.com/JiRaska/open-bank-oss/issues/1620)) ([182cdea](https://github.com/JiRaska/open-bank-oss/commit/182cdea4efb052085eae54c9d77014869a0b7346))

## [0.50.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.50.0...admin-ui-v0.50.1) (2026-07-17)


### Bug Fixes

* **admin-ui:** reconcile operator-messaging UI with shipped notification-service contract ([#1535](https://github.com/JiRaska/open-bank-oss/issues/1535)) ([584bad9](https://github.com/JiRaska/open-bank-oss/commit/584bad9e2c6dda6b002d9d7ef089a35fe2d13aad)), closes [#1521](https://github.com/JiRaska/open-bank-oss/issues/1521)

## [0.50.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.49.0...admin-ui-v0.50.0) (2026-07-16)


### Features

* **admin-ui:** show a party's message history on the party detail page ([#1330](https://github.com/JiRaska/open-bank-oss/issues/1330)) ([8e057c8](https://github.com/JiRaska/open-bank-oss/commit/8e057c855c160da2be9e8272dd6fc7b3d1a84b34)), closes [#1326](https://github.com/JiRaska/open-bank-oss/issues/1326)

## [0.49.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.48.0...admin-ui-v0.49.0) (2026-07-16)


### Features

* **vop:** add Verification of Payee backend; give control-plane agents episodic memory ([#1195](https://github.com/JiRaska/open-bank-oss/issues/1195)) ([91460fc](https://github.com/JiRaska/open-bank-oss/commit/91460fcc62bb72f4a99953e51e90374597dda9c3))


### Bug Fixes

* **admin-ui:** collect .tsx tests, measure coverage, render-smoke all 81 pages ([#1176](https://github.com/JiRaska/open-bank-oss/issues/1176)) ([86eabc2](https://github.com/JiRaska/open-bank-oss/commit/86eabc2f1e5445bda6388f86c560045bf9885d86))
* **admin-ui:** correct service registry drift and guard it in CI ([#1168](https://github.com/JiRaska/open-bank-oss/issues/1168)) ([c3d6650](https://github.com/JiRaska/open-bank-oss/commit/c3d66504532e62b1ab5ba399cec25c6359b75fa2))
* **admin-ui:** render mermaid labels as SVG text so they survive sanitizing ([#1164](https://github.com/JiRaska/open-bank-oss/issues/1164)) ([269e1fb](https://github.com/JiRaska/open-bank-oss/commit/269e1fb56e05fb1cb678694242e9699090f50066))
* **vop:** match legal forms per token so a different payee is never confirmed ([#1207](https://github.com/JiRaska/open-bank-oss/issues/1207)) ([d808a5c](https://github.com/JiRaska/open-bank-oss/commit/d808a5c64da3ef805a7bb6fc4a8c90544d8fb753)), closes [#1204](https://github.com/JiRaska/open-bank-oss/issues/1204) [#1195](https://github.com/JiRaska/open-bank-oss/issues/1195)

## [0.48.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.47.0...admin-ui-v0.48.0) (2026-07-14)


### Features

* **document-service:** two-tier e-signature + onboarding wiring ([#1102](https://github.com/JiRaska/open-bank-oss/issues/1102)) ([bf4c757](https://github.com/JiRaska/open-bank-oss/commit/bf4c75761c6a5d0fc74f08e1c8e3aa0a0c494411))

## [0.47.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.46.1...admin-ui-v0.47.0) (2026-07-14)


### Features

* **document-service,admin-ui:** letterhead + editor UX (new-window preview, syntax highlighting) ([#1083](https://github.com/JiRaska/open-bank-oss/issues/1083)) ([2da7ba6](https://github.com/JiRaska/open-bank-oss/commit/2da7ba6e8adb1bed9cc88d7f2b9c24c49ac39d91))

## [0.46.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.46.0...admin-ui-v0.46.1) (2026-07-14)


### Bug Fixes

* **admin-ui:** register the documents namespace for K8s service discovery ([#1068](https://github.com/JiRaska/open-bank-oss/issues/1068)) ([fcf6a1e](https://github.com/JiRaska/open-bank-oss/commit/fcf6a1e93522072e5595d51b2c43d44ed7241707))

## [0.46.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.45.0...admin-ui-v0.46.0) (2026-07-14)


### Features

* **document-service:** seed VOP/framework/account templates (cs/en) + dynamic preview ([#1052](https://github.com/JiRaska/open-bank-oss/issues/1052)) ([0df4b9a](https://github.com/JiRaska/open-bank-oss/commit/0df4b9ab8142b2c59f10826099df56dc262ed142))

## [0.45.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.44.0...admin-ui-v0.45.0) (2026-07-14)


### Features

* **document-service:** document management, templating and e-signature platform ([#1037](https://github.com/JiRaska/open-bank-oss/issues/1037)) ([237c397](https://github.com/JiRaska/open-bank-oss/commit/237c397cfb408f0cc1f0581fffa41557ffe08082))

## [0.44.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.43.1...admin-ui-v0.44.0) (2026-07-12)


### Features

* **gitops:** ADR-0030 D5 phase 1 — money-path GitOps-sync drift scanner ([#890](https://github.com/JiRaska/open-bank-oss/issues/890)) ([2e3aa4e](https://github.com/JiRaska/open-bank-oss/commit/2e3aa4e6a479cbc3e02d4b9f2a52cdc507272bc8)), closes [#265](https://github.com/JiRaska/open-bank-oss/issues/265)


### Bug Fixes

* **admin-ui:** day-end flags a never-run / stale EoD tie-out instead of "no data" ([#864](https://github.com/JiRaska/open-bank-oss/issues/864)) ([8f1a756](https://github.com/JiRaska/open-bank-oss/commit/8f1a7562adb0ae71c6e80275c7220eaf67211a69)), closes [#855](https://github.com/JiRaska/open-bank-oss/issues/855)
* **admin-ui:** remove unused Link import in iaops page ([#870](https://github.com/JiRaska/open-bank-oss/issues/870)) ([2a44a96](https://github.com/JiRaska/open-bank-oss/commit/2a44a96ef7830c51854ef5550ced1448fac9eb48)), closes [#865](https://github.com/JiRaska/open-bank-oss/issues/865)
* **admin-ui:** show fx-service scale-to-zero state on the FX page ([#851](https://github.com/JiRaska/open-bank-oss/issues/851)) ([d428007](https://github.com/JiRaska/open-bank-oss/commit/d428007896a88b6e0c9365da8caf5028748d51bc)), closes [#759](https://github.com/JiRaska/open-bank-oss/issues/759)

## [0.43.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.43.0...admin-ui-v0.43.1) (2026-07-11)


### Bug Fixes

* **admin-ui:** re-authenticate on refresh failure instead of dead 401 panels ([#838](https://github.com/JiRaska/open-bank-oss/issues/838)) ([7b985e8](https://github.com/JiRaska/open-bank-oss/commit/7b985e8cd9bd1c11474d777e20337defdf2a1cef)), closes [#759](https://github.com/JiRaska/open-bank-oss/issues/759)
* **admin-ui:** surface standing-orders scale-to-zero state gracefully ([#830](https://github.com/JiRaska/open-bank-oss/issues/830)) ([91a000e](https://github.com/JiRaska/open-bank-oss/commit/91a000e5fed6c16e4e87fc512f34b279c3a133bb)), closes [#759](https://github.com/JiRaska/open-bank-oss/issues/759)

## [0.43.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.42.0...admin-ui-v0.43.0) (2026-07-11)


### Features

* **admin-ui:** calm scale-to-zero states + last-7-days spend view ([#812](https://github.com/JiRaska/open-bank-oss/issues/812)) ([18d7ff3](https://github.com/JiRaska/open-bank-oss/commit/18d7ff39a0bd4cd9ed9d44c2f431d447a0d2a478)), closes [#759](https://github.com/JiRaska/open-bank-oss/issues/759)

## [0.42.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.41.0...admin-ui-v0.42.0) (2026-07-11)


### Features

* **admin-ui:** daily spend trend + fix security-scanner false positives on unreachable services ([#763](https://github.com/JiRaska/open-bank-oss/issues/763)) ([8a78091](https://github.com/JiRaska/open-bank-oss/commit/8a78091c4511b12c9a0c2ba1a79104cc87720a29))
* **admin-ui:** honest scale-to-zero states, clickable payment/SWIFT detail, Closings check log ([#760](https://github.com/JiRaska/open-bank-oss/issues/760)) ([34b0c6f](https://github.com/JiRaska/open-bank-oss/commit/34b0c6f6119ab404c32240eb81d0d744e1fbb8cb))


### Bug Fixes

* **admin-ui:** reflect Temporal + platform control plane in infra/BCP/architecture views ([#764](https://github.com/JiRaska/open-bank-oss/issues/764)) ([39b75ac](https://github.com/JiRaska/open-bank-oss/commit/39b75ac55464ee9d779a1f6822e832be8c09ea5d))

## [0.41.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.40.2...admin-ui-v0.41.0) (2026-07-09)


### Features

* **admin-ui:** bundle agent charters and add per-agent drill-down page ([#599](https://github.com/JiRaska/open-bank-oss/issues/599)) ([ef6875e](https://github.com/JiRaska/open-bank-oss/commit/ef6875ed7fe5a80173b9b678319249ec50a2d029))

## [0.40.2](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.40.1...admin-ui-v0.40.2) (2026-07-07)


### Bug Fixes

* **account:** ktlintFormat AccountServiceLifecycleTest — Fleet lint red on main ([#480](https://github.com/JiRaska/open-bank-oss/issues/480)) ([37d303e](https://github.com/JiRaska/open-bank-oss/commit/37d303ef3e804f4cc30b79d8f0632ccfc2d942e7)), closes [#479](https://github.com/JiRaska/open-bank-oss/issues/479)

## [0.40.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.40.0...admin-ui-v0.40.1) (2026-07-07)


### Bug Fixes

* **admin-ui:** stop Czech/English strings leaking across the language toggle ([#316](https://github.com/JiRaska/open-bank-oss/issues/316)) ([334c266](https://github.com/JiRaska/open-bank-oss/commit/334c2666a06da33a79d7ed4125716e522156155d))

## [0.40.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.39.2...admin-ui-v0.40.0) (2026-07-05)


### Features

* **admin-ui:** derive customer-app dossier status per-capability (ADR-0074) ([#247](https://github.com/JiRaska/open-bank-oss/issues/247)) ([384d7ba](https://github.com/JiRaska/open-bank-oss/commit/384d7ba89c2a0dde44456cd33d5a124dfa8a6a25))

## [0.39.2](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.39.1...admin-ui-v0.39.2) (2026-07-03)


### Security

* **docker-svc:** pin all Dockerfile base images to digest (Scorecard Pinned-Dependencies) ([#103](https://github.com/JiRaska/open-bank-oss/issues/103)) ([27c2dab](https://github.com/JiRaska/open-bank-oss/commit/27c2dabe6b9f9440532edf29a73c6e48e677206b))

## [0.39.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.39.0...admin-ui-v0.39.1) (2026-07-02)


### Bug Fixes

* **admin-ui:** pin postcss to 8.5.16 via npm overrides (CVE-2026-41305) ([#45](https://github.com/JiRaska/open-bank-oss/issues/45)) ([ae96248](https://github.com/JiRaska/open-bank-oss/commit/ae96248f07c087b1e81cb091aeb3129de249dc04))
* **admin-ui:** resolve all 32 open CodeQL findings ([#81](https://github.com/JiRaska/open-bank-oss/issues/81)) ([171790e](https://github.com/JiRaska/open-bank-oss/commit/171790e2ebb8bf7610adda864b410ac6630bf8a4))

## [0.39.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.38.1...admin-ui-v0.39.0) (2026-06-30)


### Features

* **admin-ui:** add Edge Error Rate tile (nginx 5xx) alongside service error rate ([#2716](https://github.com/JiRaska/open-bank-oss/issues/2716)) ([3316f9e](https://github.com/JiRaska/open-bank-oss/commit/3316f9ea5704d87b80d36673249816f01a4662fa)), closes [#2677](https://github.com/JiRaska/open-bank-oss/issues/2677)

## [0.38.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.38.0...admin-ui-v0.38.1) (2026-06-29)


### Bug Fixes

* **admin-ui:** error-rate tile reads true 5xx ratio over 1h, not noisy 5m ([#2658](https://github.com/JiRaska/open-bank-oss/issues/2658)) ([702eeca](https://github.com/JiRaska/open-bank-oss/commit/702eecaf52ad80ff5afafaf0d45b0697e628fde2))

## [0.38.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.37.0...admin-ui-v0.38.0) (2026-06-29)


### Features

* **admin-ui:** mark ADR-0031 D3 built — SVID CN cross-check live and enforced ([#2543](https://github.com/JiRaska/open-bank-oss/issues/2543)) ([6ab1534](https://github.com/JiRaska/open-bank-oss/commit/6ab153439b972db3b4e066156c8f5a09a1d6949a))
* **admin-ui:** read live SBOM from /q/openbank/sbom, fall back to baked bundle ([#2367](https://github.com/JiRaska/open-bank-oss/issues/2367)) ([f7c2b58](https://github.com/JiRaska/open-bank-oss/commit/f7c2b5843bf4bff25426981aa1833c29be023530))
* **admin-ui:** surface AI-agent findings via shared AgentInsightsPanel below metrics ([#2503](https://github.com/JiRaska/open-bank-oss/issues/2503)) ([da00df0](https://github.com/JiRaska/open-bank-oss/commit/da00df081e63c7bafc31981bf26927d6c23f6de6))
* **admin-ui:** surface live audit-trail integrity on IAOps (ADR-0031 D5) ([#2398](https://github.com/JiRaska/open-bank-oss/issues/2398)) ([72f97d7](https://github.com/JiRaska/open-bank-oss/commit/72f97d745fe249f7fa4d13dc28b5c098ab2816fa))
* **devops:** add AI DevOps agent for SSDLC/DORA monitoring (ADR-0119) ([#2295](https://github.com/JiRaska/open-bank-oss/issues/2295)) ([e811e4f](https://github.com/JiRaska/open-bank-oss/commit/e811e4fd9510517f2e6fd099a2b0b7556f85b2aa))
* **devops:** HITL approve/reject for findings (ADR-0119) ([#2308](https://github.com/JiRaska/open-bank-oss/issues/2308)) ([b42a4c3](https://github.com/JiRaska/open-bank-oss/commit/b42a4c3f4d75b0ff2199fc5fa9336f6fc45c21b8))


### Bug Fixes

* **admin-ui:** build deps+build stages on native arch to avoid QEMU SIGILL on x86 ([#2344](https://github.com/JiRaska/open-bank-oss/issues/2344)) ([b6fb6d5](https://github.com/JiRaska/open-bank-oss/commit/b6fb6d5a86a040f0dcc5f489d0b4c8d778c6ec50))
* **admin-ui:** build deps+build stages on native arch to avoid QEMU SIGILL on x86 ([#2358](https://github.com/JiRaska/open-bank-oss/issues/2358)) ([fab840a](https://github.com/JiRaska/open-bank-oss/commit/fab840aafcbc7b63782c8709f9d1bb34e3f4b0cd))
* **admin-ui:** point Temporal metrics queries at real server metric names ([a747521](https://github.com/JiRaska/open-bank-oss/commit/a7475211094c061082f62db31e5bf7017a7b0ed8))
* **admin-ui:** reflect ADR-0031 phase-2 reality + correct stale CD note in CLAUDE.md ([#2498](https://github.com/JiRaska/open-bank-oss/issues/2498)) ([5908881](https://github.com/JiRaska/open-bank-oss/commit/590888124d4af7fdf3828fde06f0ea2474a4a689))
* **admin-ui:** restore AuditIntegrityTile dropped in iaops during [#2503](https://github.com/JiRaska/open-bank-oss/issues/2503) ([#2508](https://github.com/JiRaska/open-bank-oss/issues/2508)) ([d0ee740](https://github.com/JiRaska/open-bank-oss/commit/d0ee74069a323be001b8dcbf781a09bf1600ddcf))
* **customer-edge:** add per-party rate-limit config key (ADR-0132) ([#2501](https://github.com/JiRaska/open-bank-oss/issues/2501)) ([213f528](https://github.com/JiRaska/open-bank-oss/commit/213f52818238585840a7dd18ad98066aebd135bb))
* **infra:** route docker.io CI pulls through ECR pull-through cache — zero NAT ([#2221](https://github.com/JiRaska/open-bank-oss/issues/2221)) ([52caaf2](https://github.com/JiRaska/open-bank-oss/commit/52caaf21097311e077e6ac011d388a7256769d89))
* **notification:** ROLE_CUSTOMER on DELETE, lastUsedAt sweep, IDOR scope ([#2485](https://github.com/JiRaska/open-bank-oss/issues/2485) follow-up) ([#2490](https://github.com/JiRaska/open-bank-oss/issues/2490)) ([4277222](https://github.com/JiRaska/open-bank-oss/commit/4277222937a768f0c3890ed7f57757d726ffa8a5))
* **release:** restore transaction-service entry in release-please manifest ([#2351](https://github.com/JiRaska/open-bank-oss/issues/2351)) ([7694897](https://github.com/JiRaska/open-bank-oss/commit/7694897b8f282fdd529175d24e0cb56139655839)), closes [#2342](https://github.com/JiRaska/open-bank-oss/issues/2342)


### Security

* **agent:** mint per-run pki-agent SVID in the BFF + base64 cert transport (ADR-0031 D3b) ([#2439](https://github.com/JiRaska/open-bank-oss/issues/2439)) ([1dce3db](https://github.com/JiRaska/open-bank-oss/commit/1dce3dbffc8b73accb902c7bef31865f0cc16402))

## [0.37.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.36.0...admin-ui-v0.37.0) (2026-06-29)


### Features

* **admin-ui:** mark ADR-0031 D3 built — SVID CN cross-check live and enforced ([#2543](https://github.com/JiRaska/open-bank-oss/issues/2543)) ([6539208](https://github.com/JiRaska/open-bank-oss/commit/6539208b50855c258de2b710f66a0c57c32a5cf3))

## [0.36.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.35.1...admin-ui-v0.36.0) (2026-06-29)


### Features

* **admin-ui:** surface AI-agent findings via shared AgentInsightsPanel below metrics ([#2503](https://github.com/JiRaska/open-bank-oss/issues/2503)) ([7c4679f](https://github.com/JiRaska/open-bank-oss/commit/7c4679f32c37f5cdb023344de95c203ab65f57ed))


### Bug Fixes

* **admin-ui:** reflect ADR-0031 phase-2 reality + correct stale CD note in CLAUDE.md ([#2498](https://github.com/JiRaska/open-bank-oss/issues/2498)) ([fc192c5](https://github.com/JiRaska/open-bank-oss/commit/fc192c5166bcfd269e0dfb5e1feacb48db12cf80))
* **admin-ui:** restore AuditIntegrityTile dropped in iaops during [#2503](https://github.com/JiRaska/open-bank-oss/issues/2503) ([#2508](https://github.com/JiRaska/open-bank-oss/issues/2508)) ([adba25b](https://github.com/JiRaska/open-bank-oss/commit/adba25b67a7625250214595d55bd417b2da852d2))

## [0.36.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.35.1...admin-ui-v0.36.0) (2026-06-29)


### Features

* **admin-ui:** surface AI-agent findings via shared AgentInsightsPanel below metrics ([#2503](https://github.com/JiRaska/open-bank-oss/issues/2503)) ([7c4679f](https://github.com/JiRaska/open-bank-oss/commit/7c4679f32c37f5cdb023344de95c203ab65f57ed))


### Bug Fixes

* **admin-ui:** reflect ADR-0031 phase-2 reality + correct stale CD note in CLAUDE.md ([#2498](https://github.com/JiRaska/open-bank-oss/issues/2498)) ([fc192c5](https://github.com/JiRaska/open-bank-oss/commit/fc192c5166bcfd269e0dfb5e1feacb48db12cf80))
* **admin-ui:** restore AuditIntegrityTile dropped in iaops during [#2503](https://github.com/JiRaska/open-bank-oss/issues/2503) ([#2508](https://github.com/JiRaska/open-bank-oss/issues/2508)) ([adba25b](https://github.com/JiRaska/open-bank-oss/commit/adba25b67a7625250214595d55bd417b2da852d2))

## [0.35.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.35.0...admin-ui-v0.35.1) (2026-06-29)


### Security

* **agent:** mint per-run pki-agent SVID in the BFF + base64 cert transport (ADR-0031 D3b) ([#2439](https://github.com/JiRaska/open-bank-oss/issues/2439)) ([e8d5c92](https://github.com/JiRaska/open-bank-oss/commit/e8d5c927d6f19d84c8c5eef5dc0df9a20718a011))

## [0.35.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.34.2...admin-ui-v0.35.0) (2026-06-28)


### Features

* **admin-ui:** read live SBOM from /q/openbank/sbom, fall back to baked bundle ([#2367](https://github.com/JiRaska/open-bank-oss/issues/2367)) ([20e46fa](https://github.com/JiRaska/open-bank-oss/commit/20e46faf0bc282dd0d74c50da20696ebb38f101b))
* **admin-ui:** surface live audit-trail integrity on IAOps (ADR-0031 D5) ([#2398](https://github.com/JiRaska/open-bank-oss/issues/2398)) ([a0c7bda](https://github.com/JiRaska/open-bank-oss/commit/a0c7bdaeeed125b45ac2194e4c14943622d80a60))

## [0.34.2](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.34.1...admin-ui-v0.34.2) (2026-06-28)


### Bug Fixes

* **admin-ui:** build deps+build stages on native arch to avoid QEMU SIGILL on x86 ([#2344](https://github.com/JiRaska/open-bank-oss/issues/2344)) ([88d1d8a](https://github.com/JiRaska/open-bank-oss/commit/88d1d8ac2f743630e1caa9be80f0a399e6e79ff2))
* **admin-ui:** build deps+build stages on native arch to avoid QEMU SIGILL on x86 ([#2358](https://github.com/JiRaska/open-bank-oss/issues/2358)) ([9e47bcc](https://github.com/JiRaska/open-bank-oss/commit/9e47bcc7e4a1a1a6c40bd2daafbd1a2b041df018))

## [0.34.1](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.34.0...admin-ui-v0.34.1) (2026-06-28)


### Bug Fixes

* **admin-ui:** point Temporal metrics queries at real server metric names ([1b99c66](https://github.com/JiRaska/open-bank-oss/commit/1b99c665bc9f3fb55395634380e701ab88cb76cd))

## [0.34.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.33.0...admin-ui-v0.34.0) (2026-06-27)


### Features

* **devops:** add AI DevOps agent for SSDLC/DORA monitoring (ADR-0119) ([#2295](https://github.com/JiRaska/open-bank-oss/issues/2295)) ([c0ede0a](https://github.com/JiRaska/open-bank-oss/commit/c0ede0a075be0be7381637476d0944c0a7ac9792))
* **devops:** HITL approve/reject for findings (ADR-0119) ([#2308](https://github.com/JiRaska/open-bank-oss/issues/2308)) ([0e21c8c](https://github.com/JiRaska/open-bank-oss/commit/0e21c8c3e5d8a855fec9a25204d5b16e3559804f))

## [0.33.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.32.0...admin-ui-v0.33.0) (2026-06-27)


### Features

* **admin-ui:** FinOps AI costs card + IAOps anomaly timeline (ADR-0112) ([#2183](https://github.com/JiRaska/open-bank-oss/issues/2183)) ([225cc57](https://github.com/JiRaska/open-bank-oss/commit/225cc574b6eabc543f00aedc7871b0981ac0dbfa))


### Bug Fixes

* **admin-ui:** move MCP server registry out of ToolCard loop ([#2176](https://github.com/JiRaska/open-bank-oss/issues/2176)) ([97f7d29](https://github.com/JiRaska/open-bank-oss/commit/97f7d2916a0424b43e0fb688280598c7aa9164ce))
* **admin-ui:** normalise finops-agent tier-object tools in /iaops API ([#2203](https://github.com/JiRaska/open-bank-oss/issues/2203)) ([a629f4b](https://github.com/JiRaska/open-bank-oss/commit/a629f4b2d2bbfb2c6cdd7daf5251f264ef514d03))

## [0.32.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.31.0...admin-ui-v0.32.0) (2026-06-25)


### Features

* **admin-ui:** prod-readiness collector + CI wiring (ADR-0029) ([#2017](https://github.com/JiRaska/open-bank-oss/issues/2017)) ([0e7af8f](https://github.com/JiRaska/open-bank-oss/commit/0e7af8f22ab7ecf3b7cce3aa741d03ddf490b0f4)), closes [#299](https://github.com/JiRaska/open-bank-oss/issues/299)
* **admin-ui:** wire CatalogDriftBanner to BCP, Health, and Services pages (ADR-0071) ([#2005](https://github.com/JiRaska/open-bank-oss/issues/2005)) ([ba3bee5](https://github.com/JiRaska/open-bank-oss/commit/ba3bee51ba1fdadf5c385c5e3010a2e090e48a2f))

## [0.31.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.30.0...admin-ui-v0.31.0) (2026-06-25)


### Features

* **admin-ui:** add HolmesGPT RCA investigation panel to IAOps page (ADR-0031 D9) ([#1926](https://github.com/JiRaska/open-bank-oss/issues/1926)) ([8da4b53](https://github.com/JiRaska/open-bank-oss/commit/8da4b53171b05d4497c060f4a941f6adc17ac42b))
* **admin-ui:** add Temporal durable execution monitoring page (ADR-0101) ([#1448](https://github.com/JiRaska/open-bank-oss/issues/1448)) ([d1cc901](https://github.com/JiRaska/open-bank-oss/commit/d1cc90119d7b70a44795a653daa191ebcf49c6a8))
* **admin-ui:** four-eyes identity verification cockpit ([#1518](https://github.com/JiRaska/open-bank-oss/issues/1518)) ([365d088](https://github.com/JiRaska/open-bank-oss/commit/365d08843c229134599c25c3b6a2237a08b3a5fb))
* **admin-ui:** K8s-API service discovery for System Health screen (ADR-0051 Phase 1) ([#1955](https://github.com/JiRaska/open-bank-oss/issues/1955)) ([cc6a696](https://github.com/JiRaska/open-bank-oss/commit/cc6a696b760d226b4d8b3b4a57d973bf5d645a08))
* **admin-ui:** render PROBABILISTIC_CANDIDATE trigger in the identity cockpit ([#1537](https://github.com/JiRaska/open-bank-oss/issues/1537)) ([9336fb2](https://github.com/JiRaska/open-bank-oss/commit/9336fb21d88cad3aa540cecc8282a4a7119e1e4e))
* **agent,admin-ui:** tag MCP tools with their service so the coverage grid is complete ([#744](https://github.com/JiRaska/open-bank-oss/issues/744)) ([#1860](https://github.com/JiRaska/open-bank-oss/issues/1860)) ([50ac1d3](https://github.com/JiRaska/open-bank-oss/commit/50ac1d33bbf9e5ab4b21ea0f1c7c7fdc458b3721))


### Bug Fixes

* **admin-ui:** align package.json to version.txt 0.30.0 (release_invariant) ([#1444](https://github.com/JiRaska/open-bank-oss/issues/1444)) ([38829e6](https://github.com/JiRaska/open-bank-oss/commit/38829e681b1e4649a42c75785fc502cf578202f7))
* **admin-ui:** discover Argo Rollouts + add missing namespaces to fleet view ([#1504](https://github.com/JiRaska/open-bank-oss/issues/1504)) ([380dcff](https://github.com/JiRaska/open-bank-oss/commit/380dcffbefe485fe9e8b0269c29636738df3f91f))
* **admin-ui:** fix JVM heap metrics query — use container label not application ([#1430](https://github.com/JiRaska/open-bank-oss/issues/1430)) ([66e8f5d](https://github.com/JiRaska/open-bank-oss/commit/66e8f5d36e9e7941e9f6bc6583714a4216128d1f))
* **admin-ui:** refresh Temporal phases + wire Pact Broker verdicts into quality report ([#1700](https://github.com/JiRaska/open-bank-oss/issues/1700)) ([8aa1823](https://github.com/JiRaska/open-bank-oss/commit/8aa18235647deb13259c01108054272904d6a0e7))
* **admin-ui:** render OWASP Top 10 coverage grid + fix dead ternary in security route ([fdcb108](https://github.com/JiRaska/open-bank-oss/commit/fdcb108f4c93b7af595683fb3e154da8320aaed6))
* **admin-ui:** use npm ci in Dockerfile to avoid ENOTEMPTY cache corruption ([#1461](https://github.com/JiRaska/open-bank-oss/issues/1461)) ([3d994f6](https://github.com/JiRaska/open-bank-oss/commit/3d994f6ae140693d66fb4f77727db62f2c1f6da6))
* **observability:** stop false-positive alert noise and bound HolmesGPT token budget ([#1734](https://github.com/JiRaska/open-bank-oss/issues/1734)) ([489f118](https://github.com/JiRaska/open-bank-oss/commit/489f11888702e23caac291b6aecde68a18684d60))

## [0.30.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.29.0...admin-ui-v0.30.0) (2026-06-19)


### Features

* **infra:** VPA recommender + FinOps right-sizing panel (ADR-0099 ph.3) ([#1386](https://github.com/JiRaska/open-bank-oss/issues/1386)) ([fd10bcc](https://github.com/JiRaska/open-bank-oss/commit/fd10bcc504f33b2a68e2950fb298cdd47a1e37f6))

## [0.29.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.28.0...admin-ui-v0.29.0) (2026-06-19)


### Features

* **admin-ui:** add Identity & Deduplication docs page with visual flow ([#1322](https://github.com/JiRaska/open-bank-oss/issues/1322)) ([bed2682](https://github.com/JiRaska/open-bank-oss/commit/bed2682f4de3a8cc823c48eef30a6ce6a8bd091f))
* **admin-ui:** implement MTTR baseline from Prometheus ALERTS metric ([#1384](https://github.com/JiRaska/open-bank-oss/issues/1384)) ([b8d117e](https://github.com/JiRaska/open-bank-oss/commit/b8d117e753ba06447c2109a8f6f788c9ed80d751))
* **admin-ui:** QRlessPay docs page — sequence, security layers, QR comparison ([#1239](https://github.com/JiRaska/open-bank-oss/issues/1239)) ([edc479c](https://github.com/JiRaska/open-bank-oss/commit/edc479c11946be3579a43f53d73979fda8729f79))


### Bug Fixes

* **admin-ui:** align version.txt to package.json 0.29.0 (release_invariant) ([#1189](https://github.com/JiRaska/open-bank-oss/issues/1189)) ([2138a24](https://github.com/JiRaska/open-bank-oss/commit/2138a24809c22505a3ca5383011246a4fc82a0a4))
* **admin-ui:** drop browser noise from GlitchTip (extensions, empty rejections) ([#1183](https://github.com/JiRaska/open-bank-oss/issues/1183)) ([2578b69](https://github.com/JiRaska/open-bank-oss/commit/2578b6954ce4b8ba16aa34abcbd01d75a68eea52))
* **admin-ui:** freshness round 2 — service counts, BPMN slugs, copilot dataDomain ([#1376](https://github.com/JiRaska/open-bank-oss/issues/1376)) ([5e9160c](https://github.com/JiRaska/open-bank-oss/commit/5e9160c3219194cfa8ba85ed5a98b2317a849b20))
* **admin-ui:** governance data freshness — ADR-0082 renumber, MONEY_PATH fraud-service, STATIC_CANDIDATES ([f69ba3b](https://github.com/JiRaska/open-bank-oss/commit/f69ba3baaac7ab91b25a0c6a4f7945574f0f53b5))
* **admin-ui:** QRlessPay sequence diagram — correct arrow directions + visible lifelines ([#1269](https://github.com/JiRaska/open-bank-oss/issues/1269)) ([28d99e0](https://github.com/JiRaska/open-bank-oss/commit/28d99e0ce6ba41af8a8e031a7ea33a69fcd67246))

## [0.28.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.27.0...admin-ui-v0.28.0) (2026-06-15)


### Features

* **admin-ui:** add HolmesGPT + customer-copilot charters to AI governance (IAOps) ([#1060](https://github.com/JiRaska/open-bank-oss/issues/1060)) ([660cafb](https://github.com/JiRaska/open-bank-oss/commit/660cafb9793635fe6b7477aac653257ae71e00f9)), closes [#1010](https://github.com/JiRaska/open-bank-oss/issues/1010)
* **admin-ui:** add Lending, SEPA Direct Debit, SCA Push & Accounting-Closings BPMN processes ([#941](https://github.com/JiRaska/open-bank-oss/issues/941)) ([8130700](https://github.com/JiRaska/open-bank-oss/commit/8130700f4830500880f7c6512142c0d9451f873f))
* **admin-ui:** bake changelog into image + link version badge to release notes ([#1006](https://github.com/JiRaska/open-bank-oss/issues/1006)) ([94e22ec](https://github.com/JiRaska/open-bank-oss/commit/94e22ec2fda3707a6f018d78adf901fd643db85e))
* **admin-ui:** closings view — EoM close runs + manual catch-up (ADR-0069 D3) ([#866](https://github.com/JiRaska/open-bank-oss/issues/866)) ([0667360](https://github.com/JiRaska/open-bank-oss/commit/06673601adfba16604c6724c727cf0a44b533a40))
* **admin-ui:** document synthetics + AI RCA on the observability stack page ([#1056](https://github.com/JiRaska/open-bank-oss/issues/1056)) ([07150c6](https://github.com/JiRaska/open-bank-oss/commit/07150c6a211f874a72214d02b16ec411c61178da)), closes [#1010](https://github.com/JiRaska/open-bank-oss/issues/1010)
* **admin-ui:** GlitchTip crash/error monitoring (ADR-0075) ([#978](https://github.com/JiRaska/open-bank-oss/issues/978)) ([9c025c1](https://github.com/JiRaska/open-bank-oss/commit/9c025c19c1263493533993c25d6562575b5fc37b))
* **admin-ui:** make all long-form docs pages bilingual (CS/EN) ([#1011](https://github.com/JiRaska/open-bank-oss/issues/1011)) ([f07811c](https://github.com/JiRaska/open-bank-oss/commit/f07811ce363f91cdcc6fcd668baca7dba7a8ef2c)), closes [#1010](https://github.com/JiRaska/open-bank-oss/issues/1010)
* **admin-ui:** migrate BPMN docs to YAML loader + first-class async event flows ([#933](https://github.com/JiRaska/open-bank-oss/issues/933)) ([eca1a32](https://github.com/JiRaska/open-bank-oss/commit/eca1a32e2a1ee92d283130276bdef866f462a90c))
* **admin-ui:** refresh observability stack explainer (ADR-0088/0089) ([#924](https://github.com/JiRaska/open-bank-oss/issues/924)) ([6ca0684](https://github.com/JiRaska/open-bank-oss/commit/6ca068406b835eb8ccf0e444196f7bd3efcbd77b))
* **admin-ui:** refresh remaining drift docs pages (BCP/service-map/cloud-arch/compliance) ([#1026](https://github.com/JiRaska/open-bank-oss/issues/1026)) ([64ea65f](https://github.com/JiRaska/open-bank-oss/commit/64ea65fae7d696a811cd2b14bcb699fa3917013a)), closes [#1010](https://github.com/JiRaska/open-bank-oss/issues/1010)
* **admin-ui:** render all code-derived services in the API catalog ([#1015](https://github.com/JiRaska/open-bank-oss/issues/1015)) ([b35480b](https://github.com/JiRaska/open-bank-oss/commit/b35480b45db38ff6793c28c128995b08c1711e1f)), closes [#1010](https://github.com/JiRaska/open-bank-oss/issues/1010)
* **admin-ui:** surface the expanded observability stack on Infrastructure ([#1020](https://github.com/JiRaska/open-bank-oss/issues/1020)) ([0d2003e](https://github.com/JiRaska/open-bank-oss/commit/0d2003e80d58f27b6ec2c56c9ac295069832fe6b)), closes [#1010](https://github.com/JiRaska/open-bank-oss/issues/1010)
* **agent:** kill switch — config baseline + runtime break-glass (ADR-0031 D7) ([#987](https://github.com/JiRaska/open-bank-oss/issues/987)) ([39dbeea](https://github.com/JiRaska/open-bank-oss/commit/39dbeead5288c209ea532adcf186db3e7fbe582e))
* **agent:** OIDC-authenticate the agent surface (ADR-0031 D3) ([#997](https://github.com/JiRaska/open-bank-oss/issues/997)) ([0fc6b52](https://github.com/JiRaska/open-bank-oss/commit/0fc6b52179c194e152bdfe73f7e74235024966f0))


### Bug Fixes

* **admin-ui:** infra board — OpenBao + correct Valkey version ([#890](https://github.com/JiRaska/open-bank-oss/issues/890)) ([333c363](https://github.com/JiRaska/open-bank-oss/commit/333c36377b12d66dd28f7d44e00475cdb3306371))
* **admin-ui:** Loki infra card — real health probe + clean version ([#867](https://github.com/JiRaska/open-bank-oss/issues/867)) ([06c3469](https://github.com/JiRaska/open-bank-oss/commit/06c3469625bc3fac9b418e80436386011d9be2fb))
* **agent:** reconcile declared enforcement to block (ADR-0031 D8, [#743](https://github.com/JiRaska/open-bank-oss/issues/743)) ([#1003](https://github.com/JiRaska/open-bank-oss/issues/1003)) ([05ac3d8](https://github.com/JiRaska/open-bank-oss/commit/05ac3d8fff9b405fe508ff761cca5c400d95233a))
* **anacredit:** assign unique HTTP port 8137 (resolve collision with onboarding) ([#1041](https://github.com/JiRaska/open-bank-oss/issues/1041)) ([fb88443](https://github.com/JiRaska/open-bank-oss/commit/fb88443b5f1c84e56ca4650265d2787e18de9287))
* **dispute:** assign unique HTTP port 8135 (resolve collision with lending) ([#1045](https://github.com/JiRaska/open-bank-oss/issues/1045)) ([b219e93](https://github.com/JiRaska/open-bank-oss/commit/b219e93ac044ee2d7c4b8e352bbba17265c624dc))
* **statement:** assign unique HTTP port 8136 (resolve collision with customer-edge) ([#1046](https://github.com/JiRaska/open-bank-oss/issues/1046)) ([d9aa9c6](https://github.com/JiRaska/open-bank-oss/commit/d9aa9c6538ab767118de226fddb6cfc2d0eafb53))

## [0.27.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.26.0...admin-ui-v0.27.0) (2026-06-12)


### Features

* **admin-ui,infra:** D4 proposal flag in UI + D9 block mode in sandbox ([#324](https://github.com/JiRaska/open-bank-oss/issues/324)) ([03e2254](https://github.com/JiRaska/open-bank-oss/commit/03e2254511c75156cff1af8642937da3d99c6f87))
* **admin-ui,onboarding:** Sprint 3 — legalName in account form, onboarding REST security (ADR-0068) ([#477](https://github.com/JiRaska/open-bank-oss/issues/477)) ([251f2e6](https://github.com/JiRaska/open-bank-oss/commit/251f2e6796b32063bfcde0542fab281b71ec0faa))
* **admin-ui:** add Day-end close cockpit visualizing the EoD ledger tie-out ([#464](https://github.com/JiRaska/open-bank-oss/issues/464)) ([f633063](https://github.com/JiRaska/open-bank-oss/commit/f633063a2ea75e119ac8a2394af5fed8e40d513a))
* **admin-ui:** add FinOps cost allocation showback (service/domain/business-flow) ([#348](https://github.com/JiRaska/open-bank-oss/issues/348)) ([7e0ce40](https://github.com/JiRaska/open-bank-oss/commit/7e0ce4006ee29c8acb00a4e773620d65ea9b8533))
* **admin-ui:** add onboarding cockpit page (ADR-0068 Gap 4) ([#455](https://github.com/JiRaska/open-bank-oss/issues/455)) ([9a5797b](https://github.com/JiRaska/open-bank-oss/commit/9a5797b9f343680434cec80e3f9ceae5b37407cc))
* **admin-ui:** Cluster & container dossier (/docs/cluster) — ADR-0081 ([#772](https://github.com/JiRaska/open-bank-oss/issues/772)) ([9846235](https://github.com/JiRaska/open-bank-oss/commit/984623524590b4bf4428fc754b46513214c24469))
* **admin-ui:** code-derived catalog + service-graph generators (ADR-0029 D1+D3) ([#285](https://github.com/JiRaska/open-bank-oss/issues/285)) ([c5f8050](https://github.com/JiRaska/open-bank-oss/commit/c5f805006f3dda015d6cb99e1fee5bb1fc1afa16))
* **admin-ui:** cost route prefers live ConfigMap, falls back to baked ([#269](https://github.com/JiRaska/open-bank-oss/issues/269)) ([cdab7fa](https://github.com/JiRaska/open-bank-oss/commit/cdab7fa7fcc3f421fa3ee2dceaf7aad59a934584))
* **admin-ui:** customer-app dossier + CI content-check & cross-repo transport (ADR-0072) ([#583](https://github.com/JiRaska/open-bank-oss/issues/583)) ([c639c3c](https://github.com/JiRaska/open-bank-oss/commit/c639c3c7247340a85a19b27f6ada31b80653ecc0))
* **admin-ui:** derive governance manifest from governance.yaml (ADR-0071 phase 2) ([#498](https://github.com/JiRaska/open-bank-oss/issues/498)) ([46c85e9](https://github.com/JiRaska/open-bank-oss/commit/46c85e98fe1e887eb82e2110efb5286fe0220d12))
* **admin-ui:** DORA Deployment Frequency from a git-derived snapshot (ADR-0061) ([#328](https://github.com/JiRaska/open-bank-oss/issues/328)) ([490cf68](https://github.com/JiRaska/open-bank-oss/commit/490cf6891a806989074ffe855d8f924fbdd59b60))
* **admin-ui:** governance & zero-trust visualization surfaces ([#392](https://github.com/JiRaska/open-bank-oss/issues/392)) ([5c4f40d](https://github.com/JiRaska/open-bank-oss/commit/5c4f40de95c44d87d5e0eac831efbd5fbcc6d9d7))
* **admin-ui:** IAOps — AI governance section (ADR-0031) ([#283](https://github.com/JiRaska/open-bank-oss/issues/283)) ([ae753a9](https://github.com/JiRaska/open-bank-oss/commit/ae753a9587540d493d73cd75f31817045ebad642))
* **admin-ui:** quality dashboard — Pact contract tests, pitest mutation, composite score (ADR-0063) ([#360](https://github.com/JiRaska/open-bank-oss/issues/360)) ([00b25bc](https://github.com/JiRaska/open-bank-oss/commit/00b25bcc934fea8728bb4b404166cd21c273495b))
* **admin-ui:** read-only feature-flag registry at /docs/flags (ADR-0067) ([#461](https://github.com/JiRaska/open-bank-oss/issues/461)) ([3a8db98](https://github.com/JiRaska/open-bank-oss/commit/3a8db989b719fa1ebcf3a0886d407f15f9f93f5e))
* **admin-ui:** real AWS cloud cost panel in FinOps (Cost Explorer snapshot) ([#262](https://github.com/JiRaska/open-bank-oss/issues/262)) ([8d715db](https://github.com/JiRaska/open-bank-oss/commit/8d715dbe259c15e39f351f1941c3acac01f4fd87))
* **admin-ui:** retire manifest.ts data + CI governance gate (ADR-0071 phase 4) ([#527](https://github.com/JiRaska/open-bank-oss/issues/527)) ([7a4db5a](https://github.com/JiRaska/open-bank-oss/commit/7a4db5a6420ac9074d96c85fcb1b8a1980f54342))
* **admin-ui:** Service Map LEGO bricks — side view ([#608](https://github.com/JiRaska/open-bank-oss/issues/608)) ([42ced8e](https://github.com/JiRaska/open-bank-oss/commit/42ced8e86941f8995f130f127234257e0a97d3bd))
* **admin-ui:** Service Map redesign — LEGO bricks, clean layout, readable edges ([#606](https://github.com/JiRaska/open-bank-oss/issues/606)) ([876adb9](https://github.com/JiRaska/open-bank-oss/commit/876adb9589cf23e9fa06dc7b360bbe8d8591be92))
* **admin-ui:** switch governance pages to derived data + fix drift (ADR-0071 phase 3) ([#526](https://github.com/JiRaska/open-bank-oss/issues/526)) ([7d032ed](https://github.com/JiRaska/open-bank-oss/commit/7d032edff2cf638e279dfffb8b9db66117bb95c1))
* **admin-ui:** Trace Explorer & Compliance Control Tower ([#393](https://github.com/JiRaska/open-bank-oss/issues/393)) ([6cad862](https://github.com/JiRaska/open-bank-oss/commit/6cad8622018ae2babee3c1d3d191780601822c34))
* **admin-ui:** visualise serverless tiers + scale-to-zero plan on services ([#308](https://github.com/JiRaska/open-bank-oss/issues/308)) ([7de927e](https://github.com/JiRaska/open-bank-oss/commit/7de927e1a416db8102ce91ace2f91b732fe6d5e7))
* **admin-ui:** wire /parties/search BFF — ADR-0055 Phase 4 ([#411](https://github.com/JiRaska/open-bank-oss/issues/411)) ([6f53864](https://github.com/JiRaska/open-bank-oss/commit/6f5386440b1f630539961ad110ac920951f1e3a1))
* **agent:** HITL proposal queue — draft_ticket tool + admin-ui approvals (ADR-0031 D4) ([#657](https://github.com/JiRaska/open-bank-oss/issues/657)) ([ba90e1b](https://github.com/JiRaska/open-bank-oss/commit/ba90e1bde400f3641630743f4779db1c17f5659e))
* **domestic-payment:** wire DomainMetrics counters (ADR-0077 Phase 2 sweep) ([#684](https://github.com/JiRaska/open-bank-oss/issues/684)) ([7bc6633](https://github.com/JiRaska/open-bank-oss/commit/7bc663347fd81e5fe0f49076e7eb64055b4baa5e))
* **infra:** deploy Kafka UI to messaging namespace + fix dynamic topic list ([#389](https://github.com/JiRaska/open-bank-oss/issues/389)) ([1db0b5e](https://github.com/JiRaska/open-bank-oss/commit/1db0b5e5230865ac0849f151cb7f1cf94e842fd9))
* **infra:** lifecycle & vulnerability intelligence on /infrastructure (ADR-0077) ([#669](https://github.com/JiRaska/open-bank-oss/issues/669)) ([96c3f78](https://github.com/JiRaska/open-bank-oss/commit/96c3f788366ea98ded27001a39de000b4ef05bd8))
* **observability:** LGTM+Pyroscope correlation layer + GlitchTip on one pane (ADR-0079) ([#788](https://github.com/JiRaska/open-bank-oss/issues/788)) ([0645c63](https://github.com/JiRaska/open-bank-oss/commit/0645c63d4914f98b4a45fbcb0a1a441d9e97b6de))
* **sanctions:** list-scope selector in manual screening ([a2560dd](https://github.com/JiRaska/open-bank-oss/commit/a2560dd2f23fecf6cbcc50c5b750b36a92e1ac2a))
* **security-scanner:** deploy security-scanner to GitOps + sync governance manifest ([#354](https://github.com/JiRaska/open-bank-oss/issues/354)) ([eca7198](https://github.com/JiRaska/open-bank-oss/commit/eca71982de5c16f4c7c827087f98b3af1f81cd97))
* **statement:** harden monthly close cadence and enable the cron ([#470](https://github.com/JiRaska/open-bank-oss/issues/470)) ([#629](https://github.com/JiRaska/open-bank-oss/issues/629)) ([43b1fd7](https://github.com/JiRaska/open-bank-oss/commit/43b1fd77b0cd4cfb839fc23cdffadec83587f8d1))


### Bug Fixes

* **admin-ui:** add -service suffix candidate in SBOM path lookup + bump 0.23.0→0.23.1 ([#385](https://github.com/JiRaska/open-bank-oss/issues/385)) ([9cd7fb3](https://github.com/JiRaska/open-bank-oss/commit/9cd7fb3b0ff6061489f32581f16af65a09da540a))
* **admin-ui:** add /approvals layout so the page renders inside the app shell ([#660](https://github.com/JiRaska/open-bank-oss/issues/660)) ([ad6f566](https://github.com/JiRaska/open-bank-oss/commit/ad6f5667b61d93f7ff8a3f321ea678a5c340cc50))
* **admin-ui:** add app-level error boundary, not bare global-error ([#551](https://github.com/JiRaska/open-bank-oss/issues/551)) ([0b24b47](https://github.com/JiRaska/open-bank-oss/commit/0b24b474f4d174e3759cfb89dc5eed9d7a3aeb6b))
* **admin-ui:** add customer-edge and onboarding-service to governance manifest ([#491](https://github.com/JiRaska/open-bank-oss/issues/491)) ([366fbd2](https://github.com/JiRaska/open-bank-oss/commit/366fbd27b012efa26cd46a1515dd11a4c9ce1bf3))
* **admin-ui:** add missing namespace→group mappings and RoleBindings for discovery ([#487](https://github.com/JiRaska/open-bank-oss/issues/487)) ([80f7786](https://github.com/JiRaska/open-bank-oss/commit/80f77864e42c2bec6ddc9de95effd0f43c16486e))
* **admin-ui:** add sanctions+security-scanner to namespace discovery ([#370](https://github.com/JiRaska/open-bank-oss/issues/370)) ([9e05ee6](https://github.com/JiRaska/open-bank-oss/commit/9e05ee66408caa7040221c03d16f4b44b0536397))
* **admin-ui:** align FinOps cost bars on a fixed label column ([#325](https://github.com/JiRaska/open-bank-oss/issues/325)) ([253146e](https://github.com/JiRaska/open-bank-oss/commit/253146ebbb15e5d2df8b13fddd10ac6fc4bc7f74))
* **admin-ui:** correct account-search copy to match deployed capability ([#292](https://github.com/JiRaska/open-bank-oss/issues/292)) ([2bfa4a9](https://github.com/JiRaska/open-bank-oss/commit/2bfa4a93b5709775645ba9f457a542854b5df26d))
* **admin-ui:** correct security-scanner specId in API docs page ([fe954e5](https://github.com/JiRaska/open-bank-oss/commit/fe954e51e799b399c8ebba50eeed6c784818864f))
* **admin-ui:** discover the kyc namespace (KYC section showed 'not deployed') ([#532](https://github.com/JiRaska/open-bank-oss/issues/532)) ([90bc867](https://github.com/JiRaska/open-bank-oss/commit/90bc867ab04dc9d28fa26d0d9241f01d93af1343))
* **admin-ui:** distinguish scaled-to-zero services from not-deployed ([#544](https://github.com/JiRaska/open-bank-oss/issues/544)) ([d9e9a6f](https://github.com/JiRaska/open-bank-oss/commit/d9e9a6ffc16e6b8b9a55ed32959118ccdd26771d))
* **admin-ui:** drive Service Documentation list from live cluster, not a static array ([#271](https://github.com/JiRaska/open-bank-oss/issues/271)) ([30bdb2b](https://github.com/JiRaska/open-bank-oss/commit/30bdb2b79fbbb838f608cf9d8958bfc8ec3e9172))
* **admin-ui:** dynamic Kafka topics from Kafka UI API ([#386](https://github.com/JiRaska/open-bank-oss/issues/386)) ([33a28dc](https://github.com/JiRaska/open-bank-oss/commit/33a28dc6892bfc4beef9ff176592b278cdc5e648))
* **admin-ui:** FinOps platform components reflect real in-cluster stack ([#260](https://github.com/JiRaska/open-bank-oss/issues/260)) ([e1ddb25](https://github.com/JiRaska/open-bank-oss/commit/e1ddb25944624a5cbffbcfe77d6807b928253e45))
* **admin-ui:** force dynamic rendering in RootLayout for nonce CSP ([#739](https://github.com/JiRaska/open-bank-oss/issues/739)) ([8f21a79](https://github.com/JiRaska/open-bank-oss/commit/8f21a7958f0968f67971f9c8a50307353c2b7031))
* **admin-ui:** read KYC check field as checkType, not type ([#543](https://github.com/JiRaska/open-bank-oss/issues/543)) ([7171dc1](https://github.com/JiRaska/open-bank-oss/commit/7171dc1c2bf9c2782e76dfa045b37d5ac7e946b3))
* **admin-ui:** realign version.txt + deploy refreshed dossier ([#647](https://github.com/JiRaska/open-bank-oss/issues/647)) ([39aa0b3](https://github.com/JiRaska/open-bank-oss/commit/39aa0b38705f3be6943732f4f83424db9f5fe076))
* **admin-ui:** refresh /iaops AI-governance statuses to current reality (ADR-0031) ([#741](https://github.com/JiRaska/open-bank-oss/issues/741)) ([38599f1](https://github.com/JiRaska/open-bank-oss/commit/38599f11c84733f7dc14baab380ded8b3b982071))
* **admin-ui:** refresh stale hardcoded values across pages (currency audit) ([#742](https://github.com/JiRaska/open-bank-oss/issues/742)) ([7b9739c](https://github.com/JiRaska/open-bank-oss/commit/7b9739cf8dd6048dda04f910e87abdd8d58e789e))
* **admin-ui:** remove redundant flags layout.tsx — double sidebar bug ([23328b0](https://github.com/JiRaska/open-bank-oss/commit/23328b0b74032a2b73287985f6f779c3f8825054))
* **admin-ui:** Service Map — fix render crash + restore edges (graph-derived) ([#599](https://github.com/JiRaska/open-bank-oss/issues/599)) ([a0235ea](https://github.com/JiRaska/open-bank-oss/commit/a0235ea00b552e32eb7d0f4563a489025c903f0d))
* **admin-ui:** Service Map LEGO bricks — real proportions ([#615](https://github.com/JiRaska/open-bank-oss/issues/615)) ([f10e1dc](https://github.com/JiRaska/open-bank-oss/commit/f10e1dc1d0a9502fd8af436b6d4abb4df1394ab5))
* **admin-ui:** Service Map LEGO bricks — uniform height (length scales with degree) ([#613](https://github.com/JiRaska/open-bank-oss/issues/613)) ([167faf4](https://github.com/JiRaska/open-bank-oss/commit/167faf4f0ac7b6db4f62844c0832a9d438582b8f))
* **admin-ui:** strip glob wildcards from IBAN fragment search + show BBAN in account detail ([#396](https://github.com/JiRaska/open-bank-oss/issues/396)) ([cea664f](https://github.com/JiRaska/open-bank-oss/commit/cea664f43a2bad12c16c3e9f93a3b11589d92d98))
* **admin-ui:** wire account search to the trigram /search endpoint ([#277](https://github.com/JiRaska/open-bank-oss/issues/277)) ([de50213](https://github.com/JiRaska/open-bank-oss/commit/de50213a08ffdd521aa3bd16d3d0cad7f08e12a9))
* **admin-ui:** wire lang prop to DefenseRings aria-label (i18n guard) ([#778](https://github.com/JiRaska/open-bank-oss/issues/778)) ([8ad68f6](https://github.com/JiRaska/open-bank-oss/commit/8ad68f6b364a30ecdd653700d53b5678ed09c1f3))
* **audit:** align Kafka topic names + add missing KafkaTopic manifests ([#380](https://github.com/JiRaska/open-bank-oss/issues/380)) ([fe954e5](https://github.com/JiRaska/open-bank-oss/commit/fe954e51e799b399c8ebba50eeed6c784818864f))
* **finops:** correct monthly total ( not /bin/zsh.17) + domain/process breakdown ([#331](https://github.com/JiRaska/open-bank-oss/issues/331)) ([ce46ae8](https://github.com/JiRaska/open-bank-oss/commit/ce46ae8fbb9832b2a93fbe4c94c8d94539fc7baf))
* **gitops:** add Kafka value.deserializer env vars for payment services ([#366](https://github.com/JiRaska/open-bank-oss/issues/366)) ([b578775](https://github.com/JiRaska/open-bank-oss/commit/b57877557a04f6d4b7fe19bba90db3494eb6d6de))
* **gitops:** single-owner ArgoCD apps for product-catalog and audit-oidc ([#609](https://github.com/JiRaska/open-bank-oss/issues/609)) ([48959b1](https://github.com/JiRaska/open-bank-oss/commit/48959b1459fe696b05f0ec983a4daec3fce24207))
* **infra:** restore Keycloak login theme to dark blue/cyan ([#358](https://github.com/JiRaska/open-bank-oss/issues/358)) ([2e56cbc](https://github.com/JiRaska/open-bank-oss/commit/2e56cbc39dab44a2a7c6ed66edea533aebdca317))
* **security:** gate the last unauthenticated API routes (post-pentest review) ([#752](https://github.com/JiRaska/open-bank-oss/issues/752)) ([fdb6822](https://github.com/JiRaska/open-bank-oss/commit/fdb68227b5c8663f6c5d27a2c2339a6525f9693a))
* **security:** P1 follow-up — CSP on /auth pages + federated-logout public origin ([#707](https://github.com/JiRaska/open-bank-oss/issues/707)) ([08ed9eb](https://github.com/JiRaska/open-bank-oss/commit/08ed9eb67eee0f92fd6353c41f7deabb684e1711))
* **security:** pentest P0 — auth internal endpoints + least-privilege agent (ADR-0078) ([#700](https://github.com/JiRaska/open-bank-oss/issues/700)) ([6d6866c](https://github.com/JiRaska/open-bank-oss/commit/6d6866c48f7692b8478b19ec5915392dd41675fd))
* **security:** pentest P1 — federated logout, nonce CSP, BFF payments, cookies (ADR-0078) ([#705](https://github.com/JiRaska/open-bank-oss/issues/705)) ([6bcbd5d](https://github.com/JiRaska/open-bank-oss/commit/6bcbd5d7c476dcdc0154d9b4c7e1fac042f8e3a0))
* **security:** pentest P2 — prompt-leak hardening, 1h session, AI-proposal warning (ADR-0078) ([#746](https://github.com/JiRaska/open-bank-oss/issues/746)) ([6c35555](https://github.com/JiRaska/open-bank-oss/commit/6c355558b10498efefbfeebabb40b36aeb0895cb))


### Security

* **admin-ui:** drop cleartext localhost Keycloak URL default from the bundle ([#634](https://github.com/JiRaska/open-bank-oss/issues/634)) ([ec6d5b3](https://github.com/JiRaska/open-bank-oss/commit/ec6d5b3e7e5f72ad9684092786cd65bc0a018651))
* **admin-ui:** require operator session for /api/agent/mcp relay ([#622](https://github.com/JiRaska/open-bank-oss/issues/622)) ([7121b1c](https://github.com/JiRaska/open-bank-oss/commit/7121b1caf0517699ad39b5ee7048252e9c2e7ca8))
* harden HTTP headers + block Keycloak admin API from internet ([#359](https://github.com/JiRaska/open-bank-oss/issues/359)) ([be8efc1](https://github.com/JiRaska/open-bank-oss/commit/be8efc1ceea36f630054af44fa5293676a9f0a8f))
* **libs:** harden shared config + DB constraints + logging (beta pentest) ([#342](https://github.com/JiRaska/open-bank-oss/issues/342)) ([e368296](https://github.com/JiRaska/open-bank-oss/commit/e3682965a4f7df3b7328e8a741e4809604706390))

## [0.16.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.15.0...admin-ui-v0.16.0) (2026-06-09)


### Features

* **agent:** HITL proposal queue — draft_ticket tool + admin-ui approvals (ADR-0031 D4) ([#657](https://github.com/JiRaska/open-bank-oss/issues/657)) ([ba90e1b](https://github.com/JiRaska/open-bank-oss/commit/ba90e1bde400f3641630743f4779db1c17f5659e))
* **statement:** harden monthly close cadence and enable the cron ([#470](https://github.com/JiRaska/open-bank-oss/issues/470)) ([#629](https://github.com/JiRaska/open-bank-oss/issues/629)) ([43b1fd7](https://github.com/JiRaska/open-bank-oss/commit/43b1fd77b0cd4cfb839fc23cdffadec83587f8d1))


### Bug Fixes

* **admin-ui:** add /approvals layout so the page renders inside the app shell ([#660](https://github.com/JiRaska/open-bank-oss/issues/660)) ([ad6f566](https://github.com/JiRaska/open-bank-oss/commit/ad6f5667b61d93f7ff8a3f321ea678a5c340cc50))
* **admin-ui:** realign version.txt + deploy refreshed dossier ([#647](https://github.com/JiRaska/open-bank-oss/issues/647)) ([39aa0b3](https://github.com/JiRaska/open-bank-oss/commit/39aa0b38705f3be6943732f4f83424db9f5fe076))


### Security

* **admin-ui:** drop cleartext localhost Keycloak URL default from the bundle ([#634](https://github.com/JiRaska/open-bank-oss/issues/634)) ([ec6d5b3](https://github.com/JiRaska/open-bank-oss/commit/ec6d5b3e7e5f72ad9684092786cd65bc0a018651))
* **admin-ui:** require operator session for /api/agent/mcp relay ([#622](https://github.com/JiRaska/open-bank-oss/issues/622)) ([7121b1c](https://github.com/JiRaska/open-bank-oss/commit/7121b1caf0517699ad39b5ee7048252e9c2e7ca8))

## [0.15.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.14.0...admin-ui-v0.15.0) (2026-06-09)


### Features

* **admin-ui:** add Day-end close cockpit visualizing the EoD ledger tie-out ([#464](https://github.com/JiRaska/open-bank-oss/issues/464)) ([f633063](https://github.com/JiRaska/open-bank-oss/commit/f633063a2ea75e119ac8a2394af5fed8e40d513a))
* **admin-ui:** customer-app dossier + CI content-check & cross-repo transport (ADR-0072) ([#583](https://github.com/JiRaska/open-bank-oss/issues/583)) ([c639c3c](https://github.com/JiRaska/open-bank-oss/commit/c639c3c7247340a85a19b27f6ada31b80653ecc0))
* **admin-ui:** derive governance manifest from governance.yaml (ADR-0071 phase 2) ([#498](https://github.com/JiRaska/open-bank-oss/issues/498)) ([46c85e9](https://github.com/JiRaska/open-bank-oss/commit/46c85e98fe1e887eb82e2110efb5286fe0220d12))
* **admin-ui:** retire manifest.ts data + CI governance gate (ADR-0071 phase 4) ([#527](https://github.com/JiRaska/open-bank-oss/issues/527)) ([7a4db5a](https://github.com/JiRaska/open-bank-oss/commit/7a4db5a6420ac9074d96c85fcb1b8a1980f54342))
* **admin-ui:** Service Map LEGO bricks — side view ([#608](https://github.com/JiRaska/open-bank-oss/issues/608)) ([42ced8e](https://github.com/JiRaska/open-bank-oss/commit/42ced8e86941f8995f130f127234257e0a97d3bd))
* **admin-ui:** Service Map redesign — LEGO bricks, clean layout, readable edges ([#606](https://github.com/JiRaska/open-bank-oss/issues/606)) ([876adb9](https://github.com/JiRaska/open-bank-oss/commit/876adb9589cf23e9fa06dc7b360bbe8d8591be92))
* **admin-ui:** switch governance pages to derived data + fix drift (ADR-0071 phase 3) ([#526](https://github.com/JiRaska/open-bank-oss/issues/526)) ([7d032ed](https://github.com/JiRaska/open-bank-oss/commit/7d032edff2cf638e279dfffb8b9db66117bb95c1))
* **sanctions:** list-scope selector in manual screening ([a2560dd](https://github.com/JiRaska/open-bank-oss/commit/a2560dd2f23fecf6cbcc50c5b750b36a92e1ac2a))


### Bug Fixes

* **admin-ui:** add -service suffix candidate in SBOM path lookup + bump 0.23.0→0.23.1 ([#385](https://github.com/JiRaska/open-bank-oss/issues/385)) ([9cd7fb3](https://github.com/JiRaska/open-bank-oss/commit/9cd7fb3b0ff6061489f32581f16af65a09da540a))
* **admin-ui:** add app-level error boundary, not bare global-error ([#551](https://github.com/JiRaska/open-bank-oss/issues/551)) ([0b24b47](https://github.com/JiRaska/open-bank-oss/commit/0b24b474f4d174e3759cfb89dc5eed9d7a3aeb6b))
* **admin-ui:** add customer-edge and onboarding-service to governance manifest ([#491](https://github.com/JiRaska/open-bank-oss/issues/491)) ([366fbd2](https://github.com/JiRaska/open-bank-oss/commit/366fbd27b012efa26cd46a1515dd11a4c9ce1bf3))
* **admin-ui:** add missing namespace→group mappings and RoleBindings for discovery ([#487](https://github.com/JiRaska/open-bank-oss/issues/487)) ([80f7786](https://github.com/JiRaska/open-bank-oss/commit/80f77864e42c2bec6ddc9de95effd0f43c16486e))
* **admin-ui:** discover the kyc namespace (KYC section showed 'not deployed') ([#532](https://github.com/JiRaska/open-bank-oss/issues/532)) ([90bc867](https://github.com/JiRaska/open-bank-oss/commit/90bc867ab04dc9d28fa26d0d9241f01d93af1343))
* **admin-ui:** distinguish scaled-to-zero services from not-deployed ([#544](https://github.com/JiRaska/open-bank-oss/issues/544)) ([d9e9a6f](https://github.com/JiRaska/open-bank-oss/commit/d9e9a6ffc16e6b8b9a55ed32959118ccdd26771d))
* **admin-ui:** read KYC check field as checkType, not type ([#543](https://github.com/JiRaska/open-bank-oss/issues/543)) ([7171dc1](https://github.com/JiRaska/open-bank-oss/commit/7171dc1c2bf9c2782e76dfa045b37d5ac7e946b3))
* **admin-ui:** remove redundant flags layout.tsx — double sidebar bug ([23328b0](https://github.com/JiRaska/open-bank-oss/commit/23328b0b74032a2b73287985f6f779c3f8825054))
* **admin-ui:** Service Map — fix render crash + restore edges (graph-derived) ([#599](https://github.com/JiRaska/open-bank-oss/issues/599)) ([a0235ea](https://github.com/JiRaska/open-bank-oss/commit/a0235ea00b552e32eb7d0f4563a489025c903f0d))
* **admin-ui:** Service Map LEGO bricks — real proportions ([#615](https://github.com/JiRaska/open-bank-oss/issues/615)) ([f10e1dc](https://github.com/JiRaska/open-bank-oss/commit/f10e1dc1d0a9502fd8af436b6d4abb4df1394ab5))
* **admin-ui:** Service Map LEGO bricks — uniform height (length scales with degree) ([#613](https://github.com/JiRaska/open-bank-oss/issues/613)) ([167faf4](https://github.com/JiRaska/open-bank-oss/commit/167faf4f0ac7b6db4f62844c0832a9d438582b8f))
* **gitops:** single-owner ArgoCD apps for product-catalog and audit-oidc ([#609](https://github.com/JiRaska/open-bank-oss/issues/609)) ([48959b1](https://github.com/JiRaska/open-bank-oss/commit/48959b1459fe696b05f0ec983a4daec3fce24207))

## [0.14.0](https://github.com/JiRaska/open-bank-oss/compare/admin-ui-v0.13.0...admin-ui-v0.14.0) (2026-06-06)


### Features

* **admin-ui,infra:** D4 proposal flag in UI + D9 block mode in sandbox ([#324](https://github.com/JiRaska/open-bank-oss/issues/324)) ([03e2254](https://github.com/JiRaska/open-bank-oss/commit/03e2254511c75156cff1af8642937da3d99c6f87))
* **admin-ui:** add FinOps cost allocation showback (service/domain/business-flow) ([#348](https://github.com/JiRaska/open-bank-oss/issues/348)) ([7e0ce40](https://github.com/JiRaska/open-bank-oss/commit/7e0ce4006ee29c8acb00a4e773620d65ea9b8533))
* **admin-ui:** add onboarding cockpit page (ADR-0068 Gap 4) ([#455](https://github.com/JiRaska/open-bank-oss/issues/455)) ([9a5797b](https://github.com/JiRaska/open-bank-oss/commit/9a5797b9f343680434cec80e3f9ceae5b37407cc))
* **admin-ui:** code-derived catalog + service-graph generators (ADR-0029 D1+D3) ([#285](https://github.com/JiRaska/open-bank-oss/issues/285)) ([c5f8050](https://github.com/JiRaska/open-bank-oss/commit/c5f805006f3dda015d6cb99e1fee5bb1fc1afa16))
* **admin-ui:** cost route prefers live ConfigMap, falls back to baked ([#269](https://github.com/JiRaska/open-bank-oss/issues/269)) ([cdab7fa](https://github.com/JiRaska/open-bank-oss/commit/cdab7fa7fcc3f421fa3ee2dceaf7aad59a934584))
* **admin-ui:** DORA Deployment Frequency from a git-derived snapshot (ADR-0061) ([#328](https://github.com/JiRaska/open-bank-oss/issues/328)) ([490cf68](https://github.com/JiRaska/open-bank-oss/commit/490cf6891a806989074ffe855d8f924fbdd59b60))
* **admin-ui:** governance & zero-trust visualization surfaces ([#392](https://github.com/JiRaska/open-bank-oss/issues/392)) ([5c4f40d](https://github.com/JiRaska/open-bank-oss/commit/5c4f40de95c44d87d5e0eac831efbd5fbcc6d9d7))
* **admin-ui:** IAOps — AI governance section (ADR-0031) ([#283](https://github.com/JiRaska/open-bank-oss/issues/283)) ([ae753a9](https://github.com/JiRaska/open-bank-oss/commit/ae753a9587540d493d73cd75f31817045ebad642))
* **admin-ui:** quality dashboard — Pact contract tests, pitest mutation, composite score (ADR-0063) ([#360](https://github.com/JiRaska/open-bank-oss/issues/360)) ([00b25bc](https://github.com/JiRaska/open-bank-oss/commit/00b25bcc934fea8728bb4b404166cd21c273495b))
* **admin-ui:** read-only feature-flag registry at /docs/flags (ADR-0067) ([#461](https://github.com/JiRaska/open-bank-oss/issues/461)) ([3a8db98](https://github.com/JiRaska/open-bank-oss/commit/3a8db989b719fa1ebcf3a0886d407f15f9f93f5e))
* **admin-ui:** real AWS cloud cost panel in FinOps (Cost Explorer snapshot) ([#262](https://github.com/JiRaska/open-bank-oss/issues/262)) ([8d715db](https://github.com/JiRaska/open-bank-oss/commit/8d715dbe259c15e39f351f1941c3acac01f4fd87))
* **admin-ui:** Trace Explorer & Compliance Control Tower ([#393](https://github.com/JiRaska/open-bank-oss/issues/393)) ([6cad862](https://github.com/JiRaska/open-bank-oss/commit/6cad8622018ae2babee3c1d3d191780601822c34))
* **admin-ui:** visualise serverless tiers + scale-to-zero plan on services ([#308](https://github.com/JiRaska/open-bank-oss/issues/308)) ([7de927e](https://github.com/JiRaska/open-bank-oss/commit/7de927e1a416db8102ce91ace2f91b732fe6d5e7))
* **admin-ui:** wire /parties/search BFF — ADR-0055 Phase 4 ([#411](https://github.com/JiRaska/open-bank-oss/issues/411)) ([6f53864](https://github.com/JiRaska/open-bank-oss/commit/6f5386440b1f630539961ad110ac920951f1e3a1))
* **infra:** deploy Kafka UI to messaging namespace + fix dynamic topic list ([#389](https://github.com/JiRaska/open-bank-oss/issues/389)) ([1db0b5e](https://github.com/JiRaska/open-bank-oss/commit/1db0b5e5230865ac0849f151cb7f1cf94e842fd9))
* **security-scanner:** deploy security-scanner to GitOps + sync governance manifest ([#354](https://github.com/JiRaska/open-bank-oss/issues/354)) ([eca7198](https://github.com/JiRaska/open-bank-oss/commit/eca71982de5c16f4c7c827087f98b3af1f81cd97))


### Bug Fixes

* **admin-ui:** add sanctions+security-scanner to namespace discovery ([#370](https://github.com/JiRaska/open-bank-oss/issues/370)) ([9e05ee6](https://github.com/JiRaska/open-bank-oss/commit/9e05ee66408caa7040221c03d16f4b44b0536397))
* **admin-ui:** align FinOps cost bars on a fixed label column ([#325](https://github.com/JiRaska/open-bank-oss/issues/325)) ([253146e](https://github.com/JiRaska/open-bank-oss/commit/253146ebbb15e5d2df8b13fddd10ac6fc4bc7f74))
* **admin-ui:** correct account-search copy to match deployed capability ([#292](https://github.com/JiRaska/open-bank-oss/issues/292)) ([2bfa4a9](https://github.com/JiRaska/open-bank-oss/commit/2bfa4a93b5709775645ba9f457a542854b5df26d))
* **admin-ui:** correct security-scanner specId in API docs page ([fe954e5](https://github.com/JiRaska/open-bank-oss/commit/fe954e51e799b399c8ebba50eeed6c784818864f))
* **admin-ui:** drive Service Documentation list from live cluster, not a static array ([#271](https://github.com/JiRaska/open-bank-oss/issues/271)) ([30bdb2b](https://github.com/JiRaska/open-bank-oss/commit/30bdb2b79fbbb838f608cf9d8958bfc8ec3e9172))
* **admin-ui:** dynamic Kafka topics from Kafka UI API ([#386](https://github.com/JiRaska/open-bank-oss/issues/386)) ([33a28dc](https://github.com/JiRaska/open-bank-oss/commit/33a28dc6892bfc4beef9ff176592b278cdc5e648))
* **admin-ui:** FinOps platform components reflect real in-cluster stack ([#260](https://github.com/JiRaska/open-bank-oss/issues/260)) ([e1ddb25](https://github.com/JiRaska/open-bank-oss/commit/e1ddb25944624a5cbffbcfe77d6807b928253e45))
* **admin-ui:** strip glob wildcards from IBAN fragment search + show BBAN in account detail ([#396](https://github.com/JiRaska/open-bank-oss/issues/396)) ([cea664f](https://github.com/JiRaska/open-bank-oss/commit/cea664f43a2bad12c16c3e9f93a3b11589d92d98))
* **admin-ui:** wire account search to the trigram /search endpoint ([#277](https://github.com/JiRaska/open-bank-oss/issues/277)) ([de50213](https://github.com/JiRaska/open-bank-oss/commit/de50213a08ffdd521aa3bd16d3d0cad7f08e12a9))
* **audit:** align Kafka topic names + add missing KafkaTopic manifests ([#380](https://github.com/JiRaska/open-bank-oss/issues/380)) ([fe954e5](https://github.com/JiRaska/open-bank-oss/commit/fe954e51e799b399c8ebba50eeed6c784818864f))
* **finops:** correct monthly total ( not /bin/zsh.17) + domain/process breakdown ([#331](https://github.com/JiRaska/open-bank-oss/issues/331)) ([ce46ae8](https://github.com/JiRaska/open-bank-oss/commit/ce46ae8fbb9832b2a93fbe4c94c8d94539fc7baf))
* **gitops:** add Kafka value.deserializer env vars for payment services ([#366](https://github.com/JiRaska/open-bank-oss/issues/366)) ([b578775](https://github.com/JiRaska/open-bank-oss/commit/b57877557a04f6d4b7fe19bba90db3494eb6d6de))
* **infra:** restore Keycloak login theme to dark blue/cyan ([#358](https://github.com/JiRaska/open-bank-oss/issues/358)) ([2e56cbc](https://github.com/JiRaska/open-bank-oss/commit/2e56cbc39dab44a2a7c6ed66edea533aebdca317))


### Security

* harden HTTP headers + block Keycloak admin API from internet ([#359](https://github.com/JiRaska/open-bank-oss/issues/359)) ([be8efc1](https://github.com/JiRaska/open-bank-oss/commit/be8efc1ceea36f630054af44fa5293676a9f0a8f))
* **libs:** harden shared config + DB constraints + logging (beta pentest) ([#342](https://github.com/JiRaska/open-bank-oss/issues/342)) ([e368296](https://github.com/JiRaska/open-bank-oss/commit/e3682965a4f7df3b7328e8a741e4809604706390))
