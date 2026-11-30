package cl.inacap.piscicultura.security

/**
 * Credenciales de dispositivo para autenticación MQTT con TLS/mTLS en despliegues productivos.
 * Los valores reales nunca deben almacenarse en el repositorio; deben proveerse en tiempo de
 * ejecución (por ejemplo, desde almacenamiento cifrado o aprovisionamiento seguro).
 */
data class DeviceCredentials(
    val deviceId: String,
    val username: String? = null,
    val tokenOrPassword: String? = null,
    val clientCertificateAlias: String? = null
)

/**
 * Contrato para proveer identidad y credenciales del dispositivo en futuras iteraciones
 * con broker MQTT autenticado y cifrado TLS.
 */
interface DeviceAuthProvider {
    suspend fun getDeviceCredentials(): DeviceCredentials?
}
