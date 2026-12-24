package app.aroundtheblock.wallet.core.network

import java.io.File
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/** A certificate kept under `src/test/resources/tls/` ([path] without ".pem"). */
internal fun certificateResource(path: String): X509Certificate {
    val stream = checkNotNull(CompromisedKeys::class.java.classLoader!!.getResourceAsStream("tls/$path.pem")) { "tls/$path.pem is missing" }
    return stream.use { CertificateFactory.getInstance("X.509").generateCertificate(it) as X509Certificate }
}

/**
 * A key and a self-signed certificate for localhost, made by the JDK's own `keytool` in [dir] when the
 * test runs: no key is kept in the repository.
 */
internal class HeldKey(dir: File, name: String) {
    private val store: KeyStore
    val certificate: X509Certificate

    init {
        val file = File(dir, "$name.p12")
        val keytool = File(System.getProperty("java.home"), "bin/keytool").path
        val run = ProcessBuilder(
            keytool, "-genkeypair", "-alias", name, "-keyalg", "EC", "-groupname", "secp256r1",
            "-dname", "CN=$name", "-ext", "SAN=dns:localhost", "-validity", "2",
            "-storetype", "PKCS12", "-keystore", file.path, "-storepass", PASS,
        ).redirectErrorStream(true).start()
        val said = run.inputStream.bufferedReader().readText()
        check(run.waitFor() == 0) { "keytool: $said" }
        store = KeyStore.getInstance("PKCS12").apply { file.inputStream().use { load(it, PASS.toCharArray()) } }
        certificate = store.getCertificate(name) as X509Certificate
    }

    /** A server context that presents this certificate. */
    fun serverContext(): SSLContext {
        val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, PASS.toCharArray()) }
        return SSLContext.getInstance("TLS").apply { init(keys.keyManagers, null, null) }
    }

    private companion object { const val PASS = "test-only" }
}

/** A trust manager that trusts exactly [certificates]. */
internal fun trusting(vararg certificates: X509Certificate): X509TrustManager {
    val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null) }
    certificates.forEachIndexed { i, c -> store.setCertificateEntry("c$i", c) }
    return TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(store) }
        .trustManagers.filterIsInstance<X509TrustManager>().single()
}
