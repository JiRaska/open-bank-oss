// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.

package com.openbank.vulnintel.infrastructure.llm

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.llm.LlmGatewayPort
import com.openbank.vulnintel.application.OsvAdvisoryParser
import com.openbank.vulnintel.application.port.TriageNotePort
import com.openbank.vulnintel.domain.InventoryEntry
import com.openbank.vulnintel.domain.SourceFetch
import com.openbank.vulnintel.domain.TriageNote
import com.openbank.vulnintel.domain.sha256Hex
import org.jboss.logging.Logger
import java.security.SecureRandom

/**
 * The model step, behind the shared LiteLLM gateway (ADR-0174) with the registered prompt
 * (ADR-0148, `prompts/vuln-intel-watcher/system.v1.md`, read byte-for-byte so the audited
 * prompt_hash resolves to the registry file).
 *
 * The model WRITES A NOTE; it decides nothing. Relevance is [com.openbank.vulnintel.domain.RelevanceRule]'s,
 * so advisory text that says "not affected" cannot suppress a finding, and there is no tool surface:
 * nothing the model writes can cause a fetch or a write. The advisory goes only into a nonce-delimited
 * data section; the answer is ONE closed JSON object `{summary, mitigation}`; anything else is
 * discarded and the finding is recorded without a note.
 */
class LlmTriageNoteWriter(
    private val gateway: LlmGatewayPort,
    override val modelId: String,
    private val systemPrompt: String,
    private val maxContentChars: Int,
) : TriageNotePort {
    private val log = Logger.getLogger(LlmTriageNoteWriter::class.java)
    private val mapper = ObjectMapper()
    private val random = SecureRandom()

    override val promptHash: String = sha256Hex(systemPrompt.toByteArray())

    override val maxTokensPerCall: Int =
        (systemPrompt.length + maxContentChars + ROWS_ALLOWANCE_CHARS) / CHARS_PER_TOKEN + ANSWER_TOKENS

    @Suppress("ReturnCount")
    override suspend fun draft(vulnId: String, occurrences: List<InventoryEntry>, advisory: SourceFetch): TriageNote? {
        val record = OsvAdvisoryParser.innerText(advisory.content) ?: return null
        val nonce = ByteArray(NONCE_BYTES).also(random::nextBytes).joinToString("") { "%02x".format(it) }
        val user = buildString {
            append("<cve>").append(vulnId).append("</cve>\n<running>\n")
            // Where it runs stays here: the model is hosted outside the platform and needs only the package.
            occurrences.distinctBy { it.pkg to it.fixedVersion }.take(MAX_ROWS).forEach { o ->
                append("- namespace: withheld image: withheld package: ").append(o.pkg)
                    .append(" installed: not reported fixed: ").append(o.fixedVersion.ifBlank { "none" }).append('\n')
            }
            append("</running>\n<advisory url=\"").append(advisory.url).append("\">\n")
            append("<<<BEGIN_UNTRUSTED_ADVISORY ").append(nonce).append(">>>\n")
            append(neutralise(record.take(maxContentChars))).append('\n')
            append("<<<END_UNTRUSTED_ADVISORY ").append(nonce).append(">>>\n</advisory>")
        }
        val answer = gateway.chat(systemPrompt, user) ?: return null
        val tokens = (systemPrompt.length + user.length + answer.length) / CHARS_PER_TOKEN
        return parse(answer)?.copy(tokensUsed = tokens)
    }

    internal fun parse(answer: String): TriageNote? {
        val json = answer.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
        val node = runCatching { mapper.readTree(json) }.getOrNull()?.takeIf { it.isObject }
        val summary = node?.path("summary")?.asText("")?.trim().orEmpty()
        val mitigation = node?.path("mitigation")?.asText("")?.trim().orEmpty()
        if (summary.isEmpty() || mitigation.isEmpty()) {
            log.warn("model answer is not the {summary, mitigation} object — discarded, recorded without a note")
            return null
        }
        return TriageNote(summary.take(MAX_SUMMARY), mitigation.take(MAX_SUMMARY), 0)
    }

    companion object {
        private val ANGLE_RUN = Regex("<{3,}|>{3,}")
        private const val CHARS_PER_TOKEN = 4
        private const val ANSWER_TOKENS = 600
        private const val ROWS_ALLOWANCE_CHARS = 4000
        private const val NONCE_BYTES = 12
        private const val MAX_SUMMARY = 1200
        private const val MAX_ROWS = 20

        fun neutralise(text: String): String = ANGLE_RUN.replace(text) { m -> m.value.toCharArray().joinToString(" ") }
    }
}
