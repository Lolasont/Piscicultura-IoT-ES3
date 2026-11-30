package cl.inacap.piscicultura.mqtt

import java.net.InetAddress
import java.net.Socket
import java.security.KeyStore
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory

/**
 * Fábrica TLS estricta para conexiones MQTT sobre puerto 8883.
 * - Usa exclusivamente el Trust Store del sistema (sin TrustManager permisivo).
 * - Fuerza endpointIdentificationAlgorithm = "HTTPS" en cada SSLSocket para verificar hostname.
 */
object TlsSupport {

    fun createSystemVerifiedSocketFactory(): SSLSocketFactory {
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
            init(null as KeyStore?)
        }
        val sslContext = SSLContext.getInstance("TLS").apply {
            init(null, tmf.trustManagers, null)
        }
        return HostnameVerifyingSSLSocketFactory(sslContext.socketFactory)
    }

    private class HostnameVerifyingSSLSocketFactory(
        private val delegate: SSLSocketFactory
    ) : SSLSocketFactory() {

        override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites

        override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites

        override fun createSocket(s: Socket?, host: String?, port: Int, autoClose: Boolean): Socket {
            return configureSocket(delegate.createSocket(s, host, port, autoClose))
        }

        override fun createSocket(host: String?, port: Int): Socket {
            return configureSocket(delegate.createSocket(host, port))
        }

        override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket {
            return configureSocket(delegate.createSocket(host, port, localHost, localPort))
        }

        override fun createSocket(host: InetAddress?, port: Int): Socket {
            return configureSocket(delegate.createSocket(host, port))
        }

        override fun createSocket(
            address: InetAddress?,
            port: Int,
            localAddress: InetAddress?,
            localPort: Int
        ): Socket {
            return configureSocket(delegate.createSocket(address, port, localAddress, localPort))
        }

        private fun configureSocket(socket: Socket): Socket {
            if (socket is SSLSocket) {
                val params = socket.sslParameters
                params.endpointIdentificationAlgorithm = "HTTPS"
                socket.sslParameters = params
            }
            return socket
        }
    }
}
