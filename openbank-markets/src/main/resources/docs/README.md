# Market manifests

A market manifest describes the domain packs and offering limits for one licensed entity in one host market (ADR-0394 D2 and D7). The CZ home-market example is under `markets/`.

`MarketManifestLoader` reads the closed JSON format, including governed v1 approval, signature, and effective dates. The unsigned example may omit the v1 envelope marker. `MarketManifestValidator` checks the payload hash, pack references, and the order and narrowing of offering layers. It returns the envelope hash as the pack-set digest. The resolver can leave pack references unresolved for a caller without the repository artefacts.

Activation must verify the manifest's approval, signature, and effective dates through `GovernedArtifactVerifier` and resolve every required pack. The module supplies a bill of materials to that process and owns no service or datastore.
