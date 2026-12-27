// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.psd2.integration

import com.openbank.libs.testing.mtls.ListenerMaterial
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import javax.net.ssl.KeyManager
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509KeyManager

/** Throwaway certificates made with the JDK's own keytool; nothing is committed. */
object TppCertificates {
    fun generate(file: Path, subject: String, password: String): X509Certificate {
        val process = ProcessBuilder(
            Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
            "-genkeypair", "-alias", ALIAS, "-keyalg", "EC", "-groupname", "secp256r1", "-validity", "2",
            "-storetype", "PKCS12", "-keystore", file.toString(), "-storepass", password, "-dname", subject,
        ).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "keytool failed: $output" }
        return load(file, password).getCertificate(ALIAS) as X509Certificate
    }

    fun load(file: Path, password: String): KeyStore = KeyStore.getInstance("PKCS12").apply {
        Files.newInputStream(file).use { load(it, password.toCharArray()) }
    }

    const val ALIAS = "tpp"
}

/**
 * The listener of [ListenerMaterial] (server certificate, trusted fleet workload, OIDC stand-in) whose
 * trust store also accepts two TPP certificates. A third TPP certificate stays untrusted.
 */
class TppListenerMaterial : QuarkusTestResourceLifecycleManager {
    private val listener = ListenerMaterial()
    private var directory: Path? = null

    override fun start(): Map<String, String> {
        val base = listener.start()
        val dir = Files.createTempDirectory("psd2-tpp-").also { directory = it }
        val password = UUID.randomUUID().toString()
        val certificates = listOf(AUTHORIZED, OTHER, UNTRUSTED).associateWith { name ->
            TppCertificates.generate(dir.resolve("$name.p12"), subject(name), password)
        }
        val trust = dir.resolve("trust.pem")
        val fleet = Files.readString(Path.of(base.getValue(TRUST_FILES)))
        val tppRoots = listOf(AUTHORIZED, OTHER).joinToString("") { pem(certificates.getValue(it)) }
        Files.writeString(trust, fleet + "\n" + tppRoots)
        System.setProperty(DIR_PROPERTY, dir.toString())
        System.setProperty(PASSWORD_PROPERTY, password)
        System.setProperty(SERVER_PROPERTY, base.getValue("quarkus.http.ssl.certificate.files"))
        return base + mapOf(TRUST_FILES to "$trust", "%test.$TRUST_FILES" to "$trust")
    }

    override fun stop() {
        listener.stop()
        directory?.toFile()?.deleteRecursively()
    }

    private fun pem(certificate: X509Certificate) = "-----BEGIN CERTIFICATE-----\n" +
        Base64.getMimeEncoder(PEM_LINE, "\n".toByteArray()).encodeToString(certificate.encoded) +
        "\n-----END CERTIFICATE-----\n"

    companion object {
        const val AUTHORIZED = "authorized"
        const val OTHER = "other"
        const val UNTRUSTED = "untrusted"
        private const val TRUST_FILES = "quarkus.http.ssl.certificate.trust-store-files"
        private const val DIR_PROPERTY = "openbank.psd2.it.tpp-dir"
        private const val PASSWORD_PROPERTY = "openbank.psd2.it.tpp-password"
        private const val SERVER_PROPERTY = "openbank.psd2.it.tpp-server"
        private const val PEM_LINE = 64

        /** Subjects of the client certificates handed to a TLS handshake, in order. */
        val PRESENTED = ConcurrentLinkedQueue<String>()

        /** [UNTRUSTED] claims the authorised TPP's identifier: only the issuer tells the two apart. */
        private fun subject(name: String): String {
            val id = if (name == OTHER) "PSDCZ-CNB-ITOTHER" else FakeTppRegistryRestClient.AUTHORIZED_TPP
            return "CN=$name, OID.2.5.4.97=$id, O=Synthetic TPP, C=CZ"
        }

        /** A client that trusts the test server and presents the certificate called [name]. */
        fun sslContext(name: String): SSLContext {
            val password = System.getProperty(PASSWORD_PROPERTY)
            val file = Path.of(System.getProperty(DIR_PROPERTY)).resolve("$name.p12")
            val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
                .apply { init(TppCertificates.load(file, password), password.toCharArray()) }
            val server = Files.newInputStream(Path.of(System.getProperty(SERVER_PROPERTY))).use {
                CertificateFactory.getInstance("X.509").generateCertificate(it)
            }
            val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
                init(
                    KeyStore.getInstance("PKCS12").apply {
                        load(null, null)
                        setCertificateEntry("server", server)
                    },
                )
            }
            return SSLContext.getInstance("TLSv1.3").apply {
                init(
                    arrayOf<KeyManager>(AlwaysPresents(keys.keyManagers.single() as X509KeyManager)),
                    trust.trustManagers,
                    null,
                )
            }
        }
    }
}

/**
 * Presents the certificate whatever issuers the server names. The JDK's own key manager withholds one
 * the server would not trust, and the server would then only see a client without a certificate.
 */
private class AlwaysPresents(private val keys: X509KeyManager) : X509ExtendedKeyManager() {
    override fun chooseEngineClientAlias(types: Array<String>?, issuers: Array<Principal>?, engine: SSLEngine?) =
        TppCertificates.ALIAS

    override fun chooseClientAlias(types: Array<String>?, issuers: Array<Principal>?, socket: Socket?) =
        TppCertificates.ALIAS

    override fun getClientAliases(type: String?, issuers: Array<Principal>?) = arrayOf(TppCertificates.ALIAS)
    override fun getServerAliases(type: String?, issuers: Array<Principal>?): Array<String>? = null
    override fun chooseServerAlias(type: String?, issuers: Array<Principal>?, socket: Socket?): String? = null
    override fun getCertificateChain(alias: String?): Array<X509Certificate>? = keys.getCertificateChain(alias)
        ?.also { TppListenerMaterial.PRESENTED += it.first().subjectX500Principal.name }

    override fun getPrivateKey(alias: String?): PrivateKey? = keys.getPrivateKey(alias)
}
