// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.iso20022

import com.openbank.libs.xml.SecureXml
import com.openbank.libs.xml.saxReader
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.SAXParseException
import org.xml.sax.helpers.DefaultHandler
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference
import javax.xml.validation.Schema

/** A schema-bound reader. Only successful parses return a pipeline to the single idle slot. */
internal class ValidatedXml(resource: String, private val namespace: String?) {
    private val schema = Iso20022Validator.loadSchema(resource)
    private val idle = AtomicReference<Pipeline?>()

    // Both JAXP objects are mutable. A concurrent call gets its own pair and its own index.
    private class Pipeline(schema: Schema) {
        val validator = schema.newValidatorHandler().apply { errorHandler = RejectInvalid }
        val reader = SecureXml.saxReader().apply {
            contentHandler = validator
            errorHandler = RejectInvalid
        }
    }

    private object RejectInvalid : DefaultHandler() {
        override fun error(e: SAXParseException): Nothing = throw e

        override fun fatalError(e: SAXParseException): Nothing = throw e
    }

    fun parse(xml: String, fail: (String) -> Nothing): StaxMessage.Field {
        val pipeline = idle.getAndSet(null) ?: Pipeline(schema)
        val fields = StaxMessage(namespace).Collector()
        pipeline.validator.contentHandler = fields
        try {
            pipeline.reader.parse(InputSource(xml.byteInputStream()))
        } catch (_: SAXException) {
            fail("malformed or non-conforming XML")
        } catch (_: IOException) {
            fail("unreadable XML")
        }
        // Never expose partial data, including when a complete transaction has an invalid tail.
        val root = fields.root()
        pipeline.validator.contentHandler = null
        idle.compareAndSet(null, pipeline)
        return root
    }
}
