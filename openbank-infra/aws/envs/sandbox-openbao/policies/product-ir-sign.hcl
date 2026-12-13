# product-ir-sign — product-catalog's publish path (ADR-0352). Sign with the IR keys, nothing else:
# no verify (the publisher never needs to), no key read/rotate/export, no other Transit key.
path "transit/sign/product-ir-publish" {
  capabilities = ["update"]
}

# ADR-0403 D5 dual format: the fresh classical key (the dual-required key marker) and its ML-DSA-87
# partner (type mldsa-87). Sign only; the ML-DSA key's type is proven at boot by a signed probe
# verified against the configured public key, so no `read` on transit/keys is needed.
path "transit/sign/product-ir-publish-v2" {
  capabilities = ["update"]
}
path "transit/sign/product-ir-publish-ml-dsa" {
  capabilities = ["update"]
}
