package com.hebron.preloadviewer

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.util.Calendar
import javax.security.auth.x500.X500Principal

/**
 * A single RSA key pair kept in AndroidKeyStore (never leaves the device, and
 * is reused across app restarts). AndroidKeyStore generates a self-signed
 * X.509 certificate for the key automatically — no certificate-authoring
 * code is needed here — which is exactly what APK signing needs.
 */
object SigningKey {
    private const val ALIAS = "hebron_apk_editor_signer"

    fun privateKey(): PrivateKey {
        val ks = keyStore()
        return ks.getKey(ALIAS, null) as? PrivateKey ?: generate().first
    }

    fun certificate(): X509Certificate {
        val ks = keyStore()
        return ks.getCertificate(ALIAS) as? X509Certificate ?: generate().second
    }

    private fun keyStore(): KeyStore =
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    private fun generate(): Pair<PrivateKey, X509Certificate> {
        val notBefore = Calendar.getInstance()
        val notAfter = Calendar.getInstance().apply { add(Calendar.YEAR, 100) }

        val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
            .setKeySize(2048)
            .setDigests(KeyProperties.DIGEST_SHA256)
            .setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1)
            .setCertificateSubject(X500Principal("CN=Hebron APK Editor"))
            .setCertificateSerialNumber(BigInteger.valueOf(1))
            .setCertificateNotBefore(notBefore.time)
            .setCertificateNotAfter(notAfter.time)
            .build()

        val kpg = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, "AndroidKeyStore")
        kpg.initialize(spec)
        kpg.generateKeyPair()

        val ks = keyStore()
        val key = ks.getKey(ALIAS, null) as PrivateKey
        val cert = ks.getCertificate(ALIAS) as X509Certificate
        return key to cert
    }
}
