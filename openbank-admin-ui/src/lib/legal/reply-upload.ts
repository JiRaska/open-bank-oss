// SPDX-License-Identifier: Apache-2.0

// The admin Gateway caps the entire JSON request, including base64 and metadata.
const MAX_DRAFT_REQUEST_BYTES = 1024 * 1024

/** Check the wire size using draft metadata with empty base64 fields and the raw attachment sizes. */
export function replyDraftFitsUpload(metadata: unknown, attachmentSizes: readonly number[]): boolean {
  const metadataBytes = new TextEncoder().encode(JSON.stringify(metadata)).length
  const base64Bytes = attachmentSizes.reduce((total, size) => total + 4 * Math.ceil(size / 3), 0)
  return metadataBytes + base64Bytes <= MAX_DRAFT_REQUEST_BYTES
}
