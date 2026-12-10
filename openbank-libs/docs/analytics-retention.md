# MCP analytics retention and erasure

`RetentionPolicies.categoryForAggregateType` classifies `MCP_PARTY` as `BEHAVIOURAL` under
ADR-0384 D3. This aggregate type represents customer MCP channel telemetry, not the party's KYC
record. The shared behavioural policy uses legitimate interest, retains data for **13 months**, and
permits erasure.

The classification is deliberately narrow:

- `MCP_PARTY` is erasable behavioural telemetry and carries a shreddable pseudonym subject.
- `PARTY`, `KYC`, and `KYB` remain `KYC`, under legal obligation and statutory hold; they are not
  made erasable by the MCP mapping.
- Unmapped aggregate types keep the conservative `ACCOUNTING` default and its statutory hold.

The **90-day ClickHouse TTL** for `silver_mcp_tool_calls` is a storage-specific bound for MCP
history. It is separate from, and does not change, the shared 13-month `BEHAVIOURAL` category
policy. Do not substitute one period for the other when changing either the Kotlin catalogue or
ClickHouse DDL.
