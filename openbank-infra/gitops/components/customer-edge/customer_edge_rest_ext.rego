# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
# See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package openbank.rest

import rego.v1

# The general customer allowance admits human customers-realm tokens. Connect review/selection
# needs the first-party app as well, independently of the resource's audience and profile checks.
prohibited if {
	startswith(input.action, "customer.mcp-connect.")
	not customer_app_session
}

mcp_native_app_session if {
	input.attributes.token_azp in {"openbank-app", "openbank-edge-webauthn"}
	input.attributes.token_act == false
}

prohibited if {
	input.action in {"customer.mcp-native-connect.claim", "customer.mcp-native-connect.prove", "customer.mcp-native-connect.read", "customer.mcp-native-connect.select", "customer.mcp-native-connect.connections.read", "customer.mcp-native-connect.connections.revoke", "customer.mcp-native-connect.connections.activity.read"}
	not mcp_native_app_session
}

# Proposal review shares the native first-party app boundary. The route still checks the
# audience, exact owner and single-use proposal-specific SCA before payment initiation.
prohibited if {
	input.action in {"customer.mcp-native-proposals.read", "customer.mcp-native-proposals.decide"}
	not mcp_native_app_session
}

# The debtor's own protected-account status (o.s.r. par. 304c) reveals that a person is in
# enforcement: only the first-party app's own session may read it, never another client or an
# exchanged/delegated token. The route checks the same, plus the audience and X-Acting-For.
prohibited if {
	startswith(input.action, "customer.protectedAccount.")
	not mcp_native_app_session
}

# The general customer allowance does not look at the role, so staff and service accounts are
# refused here too, not only by the route's @RolesAllowed.
prohibited if {
	startswith(input.action, "customer.protectedAccount.")
	not "ROLE_CUSTOMER" in input.principal.roles
}

# A business receivables read needs a direct customer session. The edge and the
# factoring service independently verify the actor, represented business and facility.
prohibited if {
	startswith(input.action, "customer.business.factoring.")
	not factoring_customer_session
}

factoring_customer_session if {
	input.action == "customer.business.factoring.read"
	mcp_native_app_session
	input.principal.type == "HUMAN"
	input.principal.service_account == false
	"ROLE_CUSTOMER" in input.principal.roles
}
