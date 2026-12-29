# Compliance pack decoding

`CompliancePackParser` in `openbank-libs-lending` reads a pack against a closed schema and rejects the whole
pack on an unknown key, an unknown enum value, a missing mandatory field or a value of the wrong type. This
includes list elements, and whole-number fields that carry a fraction or fall outside the `Int` range.

An absent optional key and an explicit `null` both keep the default.

Stored activation rows are decoded by the same parser. A row that no longer decodes stops the lending
service at boot and is logged and skipped by the periodic refresh.
