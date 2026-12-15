// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.legalprocess.worm

import com.openbank.legalprocess.reply.sha256Hex
import java.time.LocalDate

enum class EvidenceBackend { POSTGRES, S3_OBJECT_LOCK }

/** Kinds of evidence written once and kept until their retention date. */
enum class EvidenceKind { INBOUND_MESSAGE, REPLY_REQUEST, REPLY_SIGNED_MESSAGE, REPLY_DELIVERY_INFO }

/** Where an object lives and what it hashed to when written. */
data class StoredEvidence(val key: String, val sha256: String, val size: Int, val retainUntil: LocalDate)

/** The same key was written before with DIFFERENT bytes. Never overwritten; always a defect. */
class EvidenceConflict(key: String) : IllegalStateException("Evidence object $key already holds different content")

/**
 * The expected digest does not match the stored bytes. An integrity failure by default; a caller
 * validating a client-supplied digest (legal case intake) maps it to a client error itself.
 */
class EvidenceDigestMismatch(key: String) : IllegalStateException("Evidence object $key failed its hash check")

/**
 * Write-once evidence storage. `put` is idempotent for identical bytes (a retry after a crash
 * returns the existing object) and refuses different bytes under an existing key. Adapters
 * must make the object immutable until [StoredEvidence.retainUntil] at the storage layer itself:
 * an application bug or a stolen application credential must not be able to delete or
 * overwrite it.
 */
interface EvidenceObjectStore {
    /** True when immutability is enforced by the storage system, not only by this application. */
    val storageEnforcedImmutability: Boolean

    fun put(key: String, bytes: ByteArray, retainUntil: LocalDate): StoredEvidence

    /** The bytes, verified against [expectedSha256]; null when absent. A mismatch throws. */
    fun get(key: String, expectedSha256: String): ByteArray?

    companion object {
        private val KEY = Regex("[a-z0-9][a-z0-9/._-]{0,250}")

        fun requireKey(key: String) = require(KEY.matches(key) && ".." !in key) { "Invalid evidence key" }

        fun verified(key: String, bytes: ByteArray, expectedSha256: String): ByteArray {
            if (sha256Hex(bytes) != expectedSha256) throw EvidenceDigestMismatch(key)
            return bytes
        }
    }
}
