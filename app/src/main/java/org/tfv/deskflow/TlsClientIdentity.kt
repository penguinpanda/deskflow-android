/*
 * MIT License
 *
 * Copyright (c) 2025 Jonathan Glanz
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */

package org.tfv.deskflow

import android.content.Context
import android.util.Base64
import java.security.KeyFactory
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import javax.net.ssl.KeyManagerFactory
import org.tfv.deskflow.client.net.TlsIdentity

/**
 * Loads the personalized Deskflow mTLS identity bundled for this DBY-W09 build.
 *
 * This is intentionally a locally-built, personal APK. The private key should
 * not be reused in a public distribution.
 */
object TlsClientIdentity {
  private val password = "dby-w09-local".toCharArray()

  fun install(context: Context) {
    val certificate =
      context.resources.openRawResource(R.raw.deskflow_client_cert).use {
        CertificateFactory.getInstance("X.509")
          .generateCertificate(it) as X509Certificate
      }

    val privateKey =
      context.resources.openRawResource(R.raw.deskflow_client_key).use {
        val pem = it.bufferedReader().readText()
        val encoded =
          pem
            .replace("-----BEGIN PRIVATE KEY-----", "")
            .replace("-----END PRIVATE KEY-----", "")
            .filterNot(Char::isWhitespace)
        val keyBytes = Base64.decode(encoded, Base64.DEFAULT)
        KeyFactory.getInstance("RSA")
          .generatePrivate(PKCS8EncodedKeySpec(keyBytes))
      }

    val keyStore =
      KeyStore.getInstance("PKCS12").apply {
        load(null, password)
        setKeyEntry("dby-w09", privateKey, password, arrayOf(certificate))
      }
    val keyManagerFactory =
      KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        .apply { init(keyStore, password) }

    TlsIdentity.install(
      keyManagerFactory.keyManagers,
      BuildConfig.DESKFLOW_SERVER_CERT_SHA256.takeIf(String::isNotBlank),
    )
  }
}
