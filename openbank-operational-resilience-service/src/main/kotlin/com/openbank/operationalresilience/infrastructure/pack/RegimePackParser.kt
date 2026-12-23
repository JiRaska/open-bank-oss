// SPDX-License-Identifier: Apache-2.0
package com.openbank.operationalresilience.infrastructure.pack

import com.fasterxml.jackson.databind.ObjectMapper
import com.networknt.schema.JsonSchemaFactory
import com.networknt.schema.SpecVersion
import com.openbank.libs.governed.Jcs
import com.openbank.operationalresilience.domain.RegimePack
import jakarta.enterprise.context.ApplicationScoped

/** Only the bundled closed domain schema is used; input JSON cannot select an external schema. */
@ApplicationScoped
class RegimePackParser(private val mapper: ObjectMapper) {
    private val schema = requireNotNull(javaClass.getResourceAsStream("/schema/regime-pack-v1.schema.json")).use {
        JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012).getSchema(mapper.readTree(it))
    }

    fun parse(bytes: ByteArray): RegimePack {
        // Shared strict UTF-8/duplicate member/depth/size checks run before JSON tree parsing.
        val document = mapper.readTree(Jcs.canonicalizeJson(bytes))
        require(schema.validate(document).isEmpty()) { "Invalid regime pack payload" }
        return mapper.treeToValue(document, RegimePack::class.java)
    }
}
