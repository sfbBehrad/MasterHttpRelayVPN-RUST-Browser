package io.mhrv.android.security

import android.net.http.SslCertificate
import android.os.Build
import java.io.ByteArrayInputStream
import java.io.File
import java.security.InvalidKeyException
import java.security.KeyStore
import java.security.MessageDigest
import java.security.NoSuchAlgorithmException
import java.security.SignatureException
import java.security.cert.CertificateException
import java.security.cert.CertificateExpiredException
import java.security.cert.CertificateFactory
import java.security.cert.CertificateNotYetValidException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

sealed class CaVerificationResult {
    data class TrustedByLocalCa(
        val subjectDn: String,
        val issuerDn: String,
        val leafSha256: String
    ) : CaVerificationResult()

    data class Untrusted(
        val reason: String,
        val subjectDn: String,
        val issuerDn: String
    ) : CaVerificationResult()
}

class LocalCaTrustVerifier(private val filesDir: File) {

    @Volatile
    private var cachedRootCa: X509Certificate? = null

    @Volatile
    private var cachedLastModified: Long = -1L

    fun caFile(): File = File(filesDir, "certs/ca.pem")

    @Synchronized
    fun loadLocalRootCa(forceReload: Boolean = false): X509Certificate? {
        val pemFile = caFile()
        if (!pemFile.exists() || !pemFile.canRead()) {
            cachedRootCa = null
            cachedLastModified = -1L
            return null
        }

        val modTime = pemFile.lastModified()
        if (!forceReload && cachedRootCa != null && modTime == cachedLastModified) {
            return cachedRootCa
        }

        return runCatching {
            val cf = CertificateFactory.getInstance("X.509")
            pemFile.inputStream().use { input ->
                cf.generateCertificate(input) as? X509Certificate
            }
        }.onSuccess { cert ->
            cachedRootCa = cert
            cachedLastModified = modTime
        }.getOrNull()
    }

    /**
     * Extracts the raw X509Certificate from Android WebView's SslCertificate wrapper
     * on API 29+ (direct x509Certificate property) and API 26..28 (saved Bundle DER bytes).
     */
    fun extractX509Certificate(sslCertificate: SslCertificate?): X509Certificate? {
        if (sslCertificate == null) return null

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            sslCertificate.x509Certificate?.let { return it }
        }

        return runCatching {
            val bundle = SslCertificate.saveState(sslCertificate)
            val derBytes = bundle.getByteArray("x509-certificate") ?: return null
            val cf = CertificateFactory.getInstance("X.509")
            cf.generateCertificate(ByteArrayInputStream(derBytes)) as? X509Certificate
        }.getOrNull()
    }

    /**
     * Cryptographically verifies that the presented WebView leaf certificate was
     * signed by our app-private mhrv-rs Root CA stored in filesDir/certs/ca.pem.
     */
    fun verifyWebViewCertificate(sslCertificate: SslCertificate?): CaVerificationResult {
        val fallbackSubject = sslCertificate?.issuedTo?.dName.orEmpty()
        val fallbackIssuer = sslCertificate?.issuedBy?.dName.orEmpty()

        val localCa = loadLocalRootCa()
            ?: return CaVerificationResult.Untrusted(
                reason = "App-private mhrv-rs Root CA not found in filesDir/certs/ca.pem",
                subjectDn = fallbackSubject,
                issuerDn = fallbackIssuer
            )

        val leafCert = extractX509Certificate(sslCertificate)
            ?: return CaVerificationResult.Untrusted(
                reason = "Unable to extract X.509 leaf certificate from SslError",
                subjectDn = fallbackSubject,
                issuerDn = fallbackIssuer
            )

        val subjectDn = leafCert.subjectX500Principal?.name ?: fallbackSubject
        val issuerDn = leafCert.issuerX500Principal?.name ?: fallbackIssuer

        // 1. Validate temporal validity on both local Root CA and presented leaf cert
        try {
            localCa.checkValidity()
            leafCert.checkValidity()
        } catch (ex: CertificateExpiredException) {
            return CaVerificationResult.Untrusted("Certificate expired: ${ex.message}", subjectDn, issuerDn)
        } catch (ex: CertificateNotYetValidException) {
            return CaVerificationResult.Untrusted("Certificate not yet valid: ${ex.message}", subjectDn, issuerDn)
        }

        // 2. Confirm exact X.500 Issuer Distinguished Name matches local Root CA Subject
        if (leafCert.issuerX500Principal != localCa.subjectX500Principal) {
            return CaVerificationResult.Untrusted(
                reason = "Issuer DN mismatch: certificate was NOT issued by local mhrv-rs Root CA",
                subjectDn = subjectDn,
                issuerDn = issuerDn
            )
        }

        // 3. Cryptographically verify signature against local Root CA public key
        return try {
            leafCert.verify(localCa.publicKey)
            CaVerificationResult.TrustedByLocalCa(
                subjectDn = subjectDn,
                issuerDn = issuerDn,
                leafSha256 = sha256Fingerprint(leafCert)
            )
        } catch (ex: SignatureException) {
            CaVerificationResult.Untrusted("Invalid cryptographic signature: ${ex.message}", subjectDn, issuerDn)
        } catch (ex: InvalidKeyException) {
            CaVerificationResult.Untrusted("Public key mismatch: ${ex.message}", subjectDn, issuerDn)
        } catch (ex: NoSuchAlgorithmException) {
            CaVerificationResult.Untrusted("Unsupported signature algorithm: ${ex.message}", subjectDn, issuerDn)
        } catch (ex: CertificateException) {
            CaVerificationResult.Untrusted("Malformed certificate: ${ex.message}", subjectDn, issuerDn)
        }
    }

    /**
     * Composite TrustManager (Android System CAs + app-private mhrv-rs Root CA)
     * scoped strictly to OkHttpClient for proxied file downloads.
     */
    fun createCompositeSslContext(): Pair<SSLContext, X509TrustManager> {
        val systemTmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        systemTmf.init(null as KeyStore?)
        val systemTm = systemTmf.trustManagers.filterIsInstance<X509TrustManager>().first()

        val localKeyStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            loadLocalRootCa()?.let { ca -> setCertificateEntry("mhrv_local_root_ca", ca) }
        }
        val localTmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        localTmf.init(localKeyStore)
        val localTm = localTmf.trustManagers.filterIsInstance<X509TrustManager>().first()

        val compositeTm = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                systemTm.checkClientTrusted(chain, authType)
            }

            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                if (chain.isNullOrEmpty()) throw CertificateException("Empty server certificate chain")
                try {
                    localTm.checkServerTrusted(chain, authType)
                } catch (_: CertificateException) {
                    systemTm.checkServerTrusted(chain, authType)
                }
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> =
                localTm.acceptedIssuers + systemTm.acceptedIssuers
        }

        val sslContext = SSLContext.getInstance("TLS").apply {
            init(null, arrayOf(compositeTm), null)
        }
        return sslContext to compositeTm
    }

    fun sha256Fingerprint(cert: X509Certificate): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(cert.encoded)
        return digest.joinToString(":") { "%02X".format(it) }
    }
}
