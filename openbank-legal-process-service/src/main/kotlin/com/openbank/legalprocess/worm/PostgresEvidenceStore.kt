// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.legalprocess.worm

import com.openbank.legalprocess.isds.query
import com.openbank.legalprocess.reply.sha256Hex
import java.time.LocalDate
import javax.sql.DataSource

/**
 * Local / test adapter: bytes in `legal_worm_blob`, whose triggers refuse UPDATE and DELETE.
 * Immutability is enforced by the database the application itself connects to, so an owner of
 * that database could still drop the trigger — hence [storageEnforcedImmutability] is false and
 * PRODUCTION refuses this backend at startup.
 */
class PostgresEvidenceStore(private val source: DataSource) : EvidenceObjectStore {
    override val storageEnforcedImmutability: Boolean = false

    override fun put(key: String, bytes: ByteArray, retainUntil: LocalDate): StoredEvidence {
        EvidenceObjectStore.requireKey(key)
        val digest = sha256Hex(bytes)
        source.connection.use { db ->
            val inserted = db.query(
                """
                INSERT INTO legal_worm_blob (object_key, content, content_sha256, retain_until)
                VALUES (?, ?, ?, ?)
                ON CONFLICT (object_key) DO NOTHING
                RETURNING NULL
                """.trimIndent(),
                key,
                bytes,
                digest,
                retainUntil,
            ) { next() }
            if (!inserted) {
                val stored = db.query("SELECT content_sha256 FROM legal_worm_blob WHERE object_key = ?", key) {
                    check(next())
                    getString(1)
                }
                if (stored != digest) throw EvidenceConflict(key)
            }
        }
        return StoredEvidence(key, digest, bytes.size, retainUntil)
    }

    override fun get(key: String, expectedSha256: String): ByteArray? = source.connection.use { db ->
        db.query("SELECT content FROM legal_worm_blob WHERE object_key = ?", key) {
            if (next()) EvidenceObjectStore.verified(key, getBytes(1), expectedSha256) else null
        }
    }
}
