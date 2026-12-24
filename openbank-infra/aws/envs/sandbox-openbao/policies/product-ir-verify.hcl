# product-ir-verify — the product-IR shadows of billing, interest, account and lending (ADR-0352). Verify only: a
# consumer that could sign could forge the revision it is checking.
path "transit/verify/product-ir-publish" {
  capabilities = ["update"]
}

# ADR-0403 D5: the dual format's fresh classical key. The ML-DSA-87 half is verified locally against
# a configured public key, so there is deliberately no verify grant on product-ir-publish-ml-dsa.
path "transit/verify/product-ir-publish-v2" {
  capabilities = ["update"]
}
