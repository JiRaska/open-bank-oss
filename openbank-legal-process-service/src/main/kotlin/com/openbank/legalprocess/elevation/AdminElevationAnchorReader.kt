// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.legalprocess.elevation

/** The newest admin elevation commitment durably ingested by audit-service. */
internal data class AdminElevationAnchor(val seq: Long, val hash: String)

/** Independent evidence store: its watermark is not writable with legal-process DB privileges. */
internal fun interface AdminElevationAnchorReader {
    fun head(): AdminElevationAnchor?
}
