# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
# See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package openbank.scheduled_jobs

import rego.v1

default view := "deny"

# Choose one projection. A composite role never joins the fields of two projections.
blocked if {
    some role in input.roles
    role in {"ROLE_DEMO", "ROLE_API"}
}

view := "oversight" if {
    not blocked
    some role in input.roles
    role in {"ROLE_RISK", "ROLE_AUDITOR", "ROLE_COMPLIANCE"}
    not audit
} else := "audit" if {
    not blocked
    audit
} else := "platform" if {
    not blocked
    "ROLE_ADMIN" in input.roles
} else := "operations" if {
    not blocked
    "ROLE_OPERATOR" in input.roles
} else := "frontline" if {
    not blocked
    "ROLE_VIEWER" in input.roles
}

audit if {
    some role in input.roles
    role in {"ROLE_AUDITOR", "ROLE_COMPLIANCE"}
}
