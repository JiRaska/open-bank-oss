// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.delegation.infrastructure.receipt

import com.openbank.delegation.application.port.out.MlDsaReceiptSigner
import com.openbank.delegation.application.port.out.ReceiptSigner
import com.openbank.delegation.application.port.out.ReceiptSignerUnavailableException
import com.openbank.delegation.domain.model.ApprovalReceiptStatement
import com.openbank.delegation.domain.model.ApprovalReceipts
import com.openbank.delegation.domain.model.ApprovalReceiptsV2
import com.openbank.delegation.domain.model.Jcs
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/** A signed receipt, ready to store: [body] is the exact signed JCS, [published] the full receipt. */
data class SignedReceipt(
    val kid: String,
    val body: String,
    val signature: String,
    val mlDsaSignature: String?,
    val published: String,
)

/**
 * Builds and signs one receipt as v1 (ES256) or v2 (ES256 + ML-DSA-87, ADR-0403 D2). Blocking:
 * every call may reach the managed keys. Both halves are re-verified before anything is returned,
 * the v2 one through [ApprovalReceiptsV2.verify] — the exact wire format the offline verifier
 * checks — so a receipt the published keys would not verify is never stored.
 */
object ReceiptEnvelopes {
    fun sign(statement: ApprovalReceiptStatement, es: ReceiptSigner, mlDsa: MlDsaReceiptSigner?): SignedReceipt =
        if (mlDsa == null) signV1(statement, es) else signV2(statement, es, mlDsa)

    private fun signV1(statement: ApprovalReceiptStatement, es: ReceiptSigner): SignedReceipt {
        val kid = es.kid
        val publicKey = es.publicKeyDer()
        val body = statement.body(kid)
        val input = ApprovalReceipts.signingInput(body)
        val der = es.signDer(input)
        if (!verifiesEs256(publicKey, input, der)) throw mismatch()
        val jose = ApprovalReceipts.derToJose(der)
        return SignedReceipt(kid, Jcs.canonicalize(body), jose, null, ApprovalReceipts.published(body, jose))
    }

    private fun signV2(
        statement: ApprovalReceiptStatement,
        es: ReceiptSigner,
        mlDsa: MlDsaReceiptSigner,
    ): SignedReceipt {
        val kid = es.kid
        val mlDsaKid = mlDsa.kid
        val esKey = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(es.publicKeyDer()))
        val mlKey = KeyFactory.getInstance("ML-DSA").generatePublic(X509EncodedKeySpec(mlDsa.publicKeyDer()))
        val body = ApprovalReceiptsV2.body(statement, kid, mlDsaKid)
        val input = ApprovalReceiptsV2.signingInput(body) // over 4096 bytes is refused here, never sent
        val jose = ApprovalReceipts.derToJose(es.signDer(input))
        val mlRaw = mlDsa.sign(input)
        // A wrong-length answer is a malformed signer response, not a key mismatch: its own reason.
        if (mlRaw.size != ApprovalReceiptsV2.ML_DSA_87_SIGNATURE_BYTES) {
            throw ReceiptSignerUnavailableException(
                "signature_malformed: ML-DSA-87 signature is ${mlRaw.size} bytes, " +
                    "not ${ApprovalReceiptsV2.ML_DSA_87_SIGNATURE_BYTES}",
            )
        }
        val mlSignature = B64.encodeToString(mlRaw)
        val receipt = body + mapOf(
            ApprovalReceiptsV2.SIGNATURE_FIELD to jose,
            ApprovalReceiptsV2.ML_DSA_SIGNATURE_FIELD to mlSignature,
        )
        if (!ApprovalReceiptsV2.verify(receipt, esKey, mlKey)) throw mismatch()
        return SignedReceipt(kid, Jcs.canonicalize(body), jose, mlSignature, Jcs.canonicalize(receipt))
    }

    private fun verifiesEs256(spki: ByteArray, input: ByteArray, der: ByteArray): Boolean =
        Signature.getInstance("SHA256withECDSA").run {
            initVerify(KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(spki)))
            update(input)
            verify(der)
        }

    private fun mismatch() =
        ReceiptSignerUnavailableException("signature_mismatch: the signature does not verify under the key")

    private val B64: Base64.Encoder = Base64.getUrlEncoder().withoutPadding()
}
