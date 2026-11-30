package cl.inacap.piscicultura.mqtt

import java.net.InetAddress
import java.net.Socket
import java.security.KeyStore
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory

/**
 * Fábrica TLS estricta para conexiones MQTT sobre puerto 8883.
 * - Usa exclusivamente el Trust Store del sistema (sin TrustManager permisivo).
 * - Delega todos los métodos createSocket (incluido createSocket() sin argumentos usado por Paho).
 * - Configura endpointIdentificationAlgorithm = "HTTPS" y SNIHostName para verificación estricta.
 */
object TlsSupport {

    fun createSystemVerifiedSocketFactory(expectedHost: String? = null): SSLSocketFactory {
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
            init(null as KeyStore?)
        }
        val sslContext = SSLContext.getInstance("TLS").apply {
            init(null, tmf.trustManagers, null)
        }
        return HostnameVerifyingSSLSocketFactory(
            delegate = sslContext.socketFactory,
            expectedHost = expectedHost?.trim()?.takeIf { it.isNotEmpty() }
        )
    }

    private class HostnameVerifyingSSLSocketFactory(
        private val delegate: SSLSocketFactory,
        private val expectedHost: String? = null
    ) : SSLSocketFactory() {

        override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites

        override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites

        override fun createSocket(): Socket {
            return configureSocket(delegate.createSocket(), expectedHost)
        }

        override fun createSocket(s: Socket?, host: String?, port: Int, autoClose: Boolean): Socket {
            return configureSocket(delegate.createSocket(s, host, port, autoClose), host ?: expectedHost)
        }

        override fun createSocket(host: String?, port: Int): Socket {
            return configureSocket(delegate.createSocket(host, port), host ?: expectedHost)
        }

        override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket {
            return configureSocket(delegate.createSocket(host, port, localHost, localPort), host ?: expectedHost)
        }

        override fun createSocket(host: InetAddress?, port: Int): Socket {
            return configureSocket(delegate.createSocket(host, port), expectedHost ?: host?.hostName)
        }

        override fun createSocket(
            address: InetAddress?,
            port: Int,
            localAddress: InetAddress?,
            localPort: Int
        ): Socket {
            return configureSocket(
                delegate.createSocket(address, port, localAddress, localPort),
                expectedHost ?: address?.hostName
            )
        }

        private fun configureSocket(socket: Socket, hostForSni: String?): Socket {
            if (socket is SSLSocket) {
                val params = socket.sslParameters
                params.endpointIdentificationAlgorithm = "HTTPS"
                val candidateHost = hostForSni?.trim()?.takeIf { it.isNotEmpty() }
                if (candidateHost != null && !isNumericIpAddress(candidateHost)) {
                    try {
                        params.serverNames = listOf(SNIHostName(candidateHost))
                    } catch (_: IllegalArgumentException) {
                        // Si el host no es un nombre DNS válido para SNI, se mantiene verificación HTTPS sin SNIHostName.
                    }
                }
                socket.sslParameters = params
            }
            return socket
        }

        private fun isNumericIpAddress(host: String): Boolean {
            return host.all { it.isDigit() || it == '.' } || host.contains(':')
        }
    }
}
