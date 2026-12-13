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

package org.tfv.deskflow.client.net

import javax.net.ssl.KeyManager

/**
 * Holds the optional TLS client identity used when Deskflow requires mutual TLS.
 *
 * The Android application installs a device-specific key manager at startup.
 * Command-line clients keep the original server-only TLS behavior when no
 * identity is supplied.
 */
object TlsIdentity {
  @Volatile
  private var installedKeyManagers: Array<KeyManager>? = null
  @Volatile
  private var installedServerCertificatePin: String? = null

  fun install(keyManagers: Array<KeyManager>, serverCertificatePin: String? = null) {
    installedKeyManagers = keyManagers
    installedServerCertificatePin = serverCertificatePin
  }

  fun keyManagers(): Array<KeyManager>? = installedKeyManagers

  fun serverCertificatePin(): String? = installedServerCertificatePin
}
