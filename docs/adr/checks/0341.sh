# DERIVED from docs/adr/0341-pinned-product-revision-is-the-single-source-of-price-accounting-class-and-regulatory-class.md `## Delivery check` by
# .github/scripts/gen-adr-delivery-checks.py — never hand-edit; edit the ADR and regenerate.
# Each command line's expectation is its trailing `# ...` comment, or the comment line above it.
test -f .github/scripts/check-product-revision-pinned.py && echo check-product-revision-pinned.py  # adoption checker
python3 .github/scripts/check-product-revision-pinned.py --root . --enforce  # enforced full-fleet product-revision adoption
