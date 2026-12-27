// SPDX-License-Identifier: Apache-2.0

/**
 * Size limit of the content snapshot, shared by collector, publisher and reader. It bounds the
 * repository documentation, which grows with every ADR and threat model.
 * Keep this file free of imports: the publisher loads it without the UI dependencies.
 */
export const ADMIN_UI_CONTENT_MAX_BYTES = 12 * 1024 * 1024
