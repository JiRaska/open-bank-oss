// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.psd2.integration

/**
 * State shared by a test resource and its test class, which live in different classloaders. It is kept
 * as String system properties: any other object in there makes the next Quarkus start in the same JVM
 * fail, because the transaction manager copies every system property as a String.
 */
class JvmTestState(name: String) : AbstractMutableMap<String, String>() {
    private val prefix = "openbank.psd2.it.$name."

    override val entries: MutableSet<MutableMap.MutableEntry<String, String>>
        get() = System.getProperties().stringPropertyNames().filter { it.startsWith(prefix) }
            .associateTo(mutableMapOf()) { it.removePrefix(prefix) to System.getProperty(it) }
            .entries

    override fun get(key: String): String? = System.getProperty(prefix + key)

    override fun containsKey(key: String): Boolean = get(key) != null

    override fun put(key: String, value: String): String? = System.setProperty(prefix + key, value)

    /** Atomic, unlike the inherited one: the upstream stubs answer on several threads. */
    override fun putIfAbsent(key: String, value: String): String? =
        System.getProperties().putIfAbsent(prefix + key, value) as? String

    override fun remove(key: String): String? = System.clearProperty(prefix + key)

    /** [entries] is a snapshot, so the inherited clear would remove nothing. */
    override fun clear() = keys.toList().forEach { remove(it) }
}
