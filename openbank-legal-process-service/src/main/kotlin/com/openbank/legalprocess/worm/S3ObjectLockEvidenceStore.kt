// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.legalprocess.worm

import com.openbank.legalprocess.reply.sha256Hex
import software.amazon.awssdk.core.sync.RequestBody
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.model.ChecksumAlgorithm
import software.amazon.awssdk.services.s3.model.GetObjectRequest
import software.amazon.awssdk.services.s3.model.HeadObjectRequest
import software.amazon.awssdk.services.s3.model.NoSuchKeyException
import software.amazon.awssdk.services.s3.model.ObjectLockMode
import software.amazon.awssdk.services.s3.model.PutObjectRequest
import software.amazon.awssdk.services.s3.model.S3Exception
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Base64
import java.util.HexFormat

/**
 * Production adapter: S3 Object Lock in COMPLIANCE mode. Each object carries its own retain-until
 * date, after which (and not before) it can be deleted; in COMPLIANCE mode no credential, root
 * included, can shorten that. The bucket must be created with Object Lock enabled — checked by
 * [verifyBucket] at startup, so a bucket without it stops the pod instead of silently storing
 * mutable evidence.
 *
 * Writes are conditional (`If-None-Match: *`): a second write of the same key is refused by S3
 * itself, then compared by SHA-256 so an idempotent retry succeeds and a different payload is an
 * [EvidenceConflict].
 */
class S3ObjectLockEvidenceStore(private val client: S3Client, private val bucket: String, private val prefix: String) :
    EvidenceObjectStore {
    override val storageEnforcedImmutability: Boolean = true

    fun verifyBucket() {
        val config = client.getObjectLockConfiguration { it.bucket(bucket) }.objectLockConfiguration()
        check(config?.objectLockEnabledAsString() == "Enabled") { "Evidence bucket must have S3 Object Lock enabled" }
    }

    override fun put(key: String, bytes: ByteArray, retainUntil: LocalDate): StoredEvidence {
        EvidenceObjectStore.requireKey(key)
        val digest = sha256Hex(bytes)
        val request = PutObjectRequest.builder()
            .bucket(bucket)
            .key(prefix + key)
            .ifNoneMatch("*")
            .objectLockMode(ObjectLockMode.COMPLIANCE)
            .objectLockRetainUntilDate(retainUntil.plusDays(1).atStartOfDay().toInstant(ZoneOffset.UTC))
            .checksumAlgorithm(ChecksumAlgorithm.SHA256)
            .checksumSHA256(Base64.getEncoder().encodeToString(HexFormat.of().parseHex(digest)))
            .metadata(mapOf("sha256" to digest))
            .build()
        try {
            client.putObject(request, RequestBody.fromBytes(bytes))
        } catch (failure: S3Exception) {
            if (failure.statusCode() != PRECONDITION_FAILED && failure.statusCode() != CONFLICT) throw failure
            val head = client.headObject(HeadObjectRequest.builder().bucket(bucket).key(prefix + key).build())
            if (head.metadata()["sha256"] != digest) throw EvidenceConflict(key)
        }
        return StoredEvidence(key, digest, bytes.size, retainUntil)
    }

    override fun get(key: String, expectedSha256: String): ByteArray? = try {
        val bytes = client.getObjectAsBytes(GetObjectRequest.builder().bucket(bucket).key(prefix + key).build())
            .asByteArray()
        EvidenceObjectStore.verified(key, bytes, expectedSha256)
    } catch (_: NoSuchKeyException) {
        null
    }

    private companion object {
        const val PRECONDITION_FAILED = 412
        const val CONFLICT = 409
    }
}
