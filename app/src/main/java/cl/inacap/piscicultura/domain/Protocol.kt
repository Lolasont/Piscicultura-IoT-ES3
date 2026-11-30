package cl.inacap.piscicultura.domain

import org.json.JSONObject
import java.util.UUID
import kotlin.math.abs

/**
 * Protocolo de comunicación IoT/OT para salmonicultura sobre MQTT + TLS + HMAC-SHA256 con ESP32.
 *
 * Contratos interiores (envueltos externamente en {"payload":"<JSON>","mac":"<64 hex>"} en
 * /comandos, /sync/ack, /telemetria y /respuestas):
 * - /comandos (App -> ESP32, QoS 1 sin retain):
 *   - AIREADOR:     {"id":"UUID","cmd":"AIREADOR","valor":true|false,"boot_session":"...","counter":1764096446000}
 *   - FEED:         {"id":"UUID","cmd":"FEED","boot_session":"...","counter":1764096446001}
 *   - SET_INTERVAL: {"id":"UUID","cmd":"SET_INTERVAL","valor":30,"boot_session":"...","counter":1764096446002}
 * - /telemetria (ESP32 -> App):
 *   - Incluye reading_id, seq, turbidez, aireador, alimentador, intervalo_ms, temperatura DHT11,
 *     historica (boolean), boot_session, timestamp_ms (nullable), uptime_ms.
 * - /respuestas (ESP32 -> App):
 *   - Campos: id, tipo (ACK/ERR), codigo, uptime_ms, boot_session, timestamp_ms.
 * - /estado (ESP32 -> App, texto plano online/offline LWT sin firma; solo señal orientativa).
 * - /sync/ack (App -> ESP32, QoS 1 sin retain tras guardar en Room):
 *   - {"reading_id":"...","seq":123}
 */
object Protocol {

    const val MAX_PAYLOAD_SIZE = 4096
    const val MIN_FEED_INTERVAL_SEC = 5
    const val MAX_FEED_INTERVAL_SEC = 300
    const val DEFAULT_TEMP_MIN_C = 18.0f
    const val DEFAULT_TEMP_MAX_C = 26.0f
    const val CONTROL_TIMESTAMP_MAX_SKEW_MS = 60_000L
    const val RESPONSE_TIMESTAMP_MAX_SKEW_MS = 120_000L
    const val VAL_ON = "ON"
    const val VAL_OFF = "OFF"

    enum class ControlTelemetryValidation {
        VALID_FRESH,
        HISTORICAL_IGNORED,
        MISSING_BOOT_SESSION,
        MISSING_TIMESTAMP,
        TIMESTAMP_TOO_OLD_OR_SKEWED
    }

    // --- Modelos MQTT ---

    data class MqttOutgoingCommand(
        val id: String,
        val cmd: String,
        val bootSession: String,
        val counter: Long,
        val jsonPayload: String,
        val description: String,
        val sentAtMillis: Long = System.currentTimeMillis()
    )

    data class MqttTelemetry(
        val readingId: String? = null,
        val seq: Long? = null,
        val turbidez: Float,
        val aireadorEncendido: Boolean,
        val alimentadorActivo: Boolean,
        val alimentadorPospuesto: Boolean,
        val intervaloAlimentacionSeg: Int?,
        val proxAlimentacionSeg: Int?,
        val temperatura: Float? = null,
        val temperaturaDisponible: Boolean = false,
        val sensorTemperatura: String? = null,
        val sensorEstado: String? = null,
        val temperaturaMin: Float? = null,
        val temperaturaMax: Float? = null,
        val estadoGeneral: String? = null,
        val timestampMs: Long? = null,
        val uptimeMs: Long? = null,
        val isHistorical: Boolean = false,
        val bootSession: String? = null,
        val receivedAtMillis: Long = System.currentTimeMillis()
    )

    data class MqttCommandResponse(
        val id: String,
        val tipo: String,
        val codigo: String,
        val uptimeMs: Long?,
        val bootSession: String? = null,
        val timestampMs: Long? = null,
        val isSuccess: Boolean,
        val message: String,
        val receivedAtMillis: Long = System.currentTimeMillis()
    )

    data class MqttDeviceStatus(
        val isOnline: Boolean,
        val rawStatus: String,
        val receivedAtMillis: Long = System.currentTimeMillis()
    )

    // --- Generación monotónica de contador y construcción de órdenes ---

    fun nextCommandCounter(
        nowMs: Long = System.currentTimeMillis(),
        lastCounter: Long = 0L
    ): Long {
        return maxOf(nowMs, lastCounter + 1L)
    }

    fun buildAireadorCommand(
        encender: Boolean,
        bootSession: String,
        counter: Long
    ): MqttOutgoingCommand {
        require(bootSession.isNotBlank()) { "boot_session requerido para comandos." }
        val id = UUID.randomUUID().toString()
        val payload = JSONObject().apply {
            put("id", id)
            put("cmd", "AIREADOR")
            put("valor", encender)
            put("boot_session", bootSession)
            put("counter", counter)
        }.toString()
        return MqttOutgoingCommand(
            id = id,
            cmd = "AIREADOR",
            bootSession = bootSession,
            counter = counter,
            jsonPayload = payload,
            description = if (encender) "Encender aireador" else "Apagar aireador"
        )
    }

    fun buildFeedCommand(
        bootSession: String,
        counter: Long
    ): MqttOutgoingCommand {
        require(bootSession.isNotBlank()) { "boot_session requerido para comandos." }
        val id = UUID.randomUUID().toString()
        val payload = JSONObject().apply {
            put("id", id)
            put("cmd", "FEED")
            put("boot_session", bootSession)
            put("counter", counter)
        }.toString()
        return MqttOutgoingCommand(
            id = id,
            cmd = "FEED",
            bootSession = bootSession,
            counter = counter,
            jsonPayload = payload,
            description = "Dar alimento ahora"
        )
    }

    fun buildSetIntervalCommand(
        intervaloSegundos: Int,
        bootSession: String,
        counter: Long
    ): MqttOutgoingCommand {
        require(bootSession.isNotBlank()) { "boot_session requerido para comandos." }
        val clamped = intervaloSegundos.coerceIn(MIN_FEED_INTERVAL_SEC, MAX_FEED_INTERVAL_SEC)
        val id = UUID.randomUUID().toString()
        val payload = JSONObject().apply {
            put("id", id)
            put("cmd", "SET_INTERVAL")
            put("valor", clamped)
            put("boot_session", bootSession)
            put("counter", counter)
        }.toString()
        return MqttOutgoingCommand(
            id = id,
            cmd = "SET_INTERVAL",
            bootSession = bootSession,
            counter = counter,
            jsonPayload = payload,
            description = "Cambiar intervalo a $clamped s"
        )
    }

    fun buildSyncAckPayload(readingId: String, seq: Long?): String {
        return JSONObject().apply {
            put("reading_id", readingId)
            if (seq != null) {
                put("seq", seq)
            }
        }.toString()
    }

    /**
     * Traduce códigos ACK/ERR recibidos del ESP32 a mensajes comprensibles sin ocultar el código exacto.
     */
    fun describeResponseCode(codigo: String, isSuccess: Boolean): String {
        val normalized = codigo.trim().uppercase()
        return when (normalized) {
            "OK" -> "Orden ejecutada correctamente (OK)"
            "AIREADOR_ON", "AERATOR_ON" -> "Aireador encendido ($normalized)"
            "AIREADOR_OFF", "AERATOR_OFF" -> "Aireador apagado ($normalized)"
            "FEED_OK", "FED", "ALIMENTADO" -> "Alimento dispensado ($normalized)"
            "INTERVAL_UPDATED", "INTERVALO_ACTUALIZADO" -> "Intervalo de alimentación actualizado ($normalized)"
            "INVALID_SESSION" ->
                "Sesión del ESP32 cambiada o inválida; esperando telemetría actual ($normalized)"
            "REPLAY_OR_EXPIRED" ->
                "Orden rechazada por contador repetido o desfase horario > 60 s con NTP ($normalized)"
            "STORAGE_ERROR" ->
                "Error de almacenamiento interno en el controlador ESP32 ($normalized)"
            "INVALID_FIELDS", "INVALID_JSON" -> "Formato o parámetros inválidos ($normalized)"
            "OUT_OF_RANGE", "INVALID_INTERVAL" -> "Valor fuera del rango permitido de 5 a 300 s ($normalized)"
            "INTERLOCK_ACTIVE", "AERATOR_ACTIVE", "FEED_BLOCKED", "POSPUESTO" ->
                "Alimentación bloqueada mientras el aireador está encendido ($normalized)"
            "UNKNOWN_CMD", "UNSUPPORTED_CMD" -> "Comando no soportado por el ESP32 ($normalized)"
            else -> if (isSuccess) {
                "Confirmado por el estanque ($codigo)"
            } else {
                "Orden rechazada por el estanque ($codigo)"
            }
        }
    }

    /**
     * Valida si una telemetría firmada en vivo está habilitada para activar controles y sesión activa.
     * - Rechaza lecturas históricas.
     * - Exige boot_session no vacía.
     * - Exige timestamp_ms válido dentro de ±60 s respecto a la hora actual (NTP).
     */
    fun validateTelemetryForControl(
        telemetry: MqttTelemetry,
        nowMs: Long = System.currentTimeMillis(),
        maxSkewMs: Long = CONTROL_TIMESTAMP_MAX_SKEW_MS
    ): ControlTelemetryValidation {
        if (telemetry.isHistorical) {
            return ControlTelemetryValidation.HISTORICAL_IGNORED
        }
        if (telemetry.bootSession.isNullOrBlank()) {
            return ControlTelemetryValidation.MISSING_BOOT_SESSION
        }
        val ts = telemetry.timestampMs ?: return ControlTelemetryValidation.MISSING_TIMESTAMP
        if (abs(nowMs - ts) > maxSkewMs) {
            return ControlTelemetryValidation.TIMESTAMP_TOO_OLD_OR_SKEWED
        }
        return ControlTelemetryValidation.VALID_FRESH
    }

    /**
     * Coteja id y sesión de arranque (y frescura de timestamp si viene informado) antes de reflejar
     * una respuesta ACK/ERR en la interfaz.
     */
    fun isResponseValidForSession(
        response: MqttCommandResponse,
        activeBootSession: String?,
        pendingCommand: MqttOutgoingCommand?,
        nowMs: Long = System.currentTimeMillis(),
        maxSkewMs: Long = RESPONSE_TIMESTAMP_MAX_SKEW_MS
    ): Boolean {
        if (pendingCommand == null) return false
        if (response.id.isBlank() || response.id != pendingCommand.id) return false
        val session = activeBootSession?.takeIf { it.isNotBlank() } ?: return false
        if (response.bootSession.isNullOrBlank() || response.bootSession != session) {
            return false
        }
        val respTs = response.timestampMs
        if (respTs != null && abs(nowMs - respTs) > maxSkewMs) {
            return false
        }
        return true
    }

    /**
     * Determina si una lectura entrante debe actualizar los indicadores actuales del panel,
     * considerando timestamp_ms, estado histórico vs. en vivo, boot_session y uptime_ms
     * (sin asumir que seq es globalmente creciente entre reinicios).
     */
    fun isNewerTelemetryForPanel(candidate: MqttTelemetry, current: MqttTelemetry?): Boolean {
        if (current == null) return true
        if (!candidate.readingId.isNullOrBlank() &&
            !current.readingId.isNullOrBlank() &&
            candidate.readingId == current.readingId
        ) {
            return false
        }

        // 1. Si ambas tienen timestamp_ms original válido, manda estrictamente el mayor timestamp_ms.
        if (candidate.timestampMs != null && current.timestampMs != null) {
            if (candidate.timestampMs != current.timestampMs) {
                return candidate.timestampMs > current.timestampMs
            }
            if (candidate.isHistorical != current.isHistorical) {
                return !candidate.isHistorical
            }
            if (!candidate.bootSession.isNullOrBlank() &&
                candidate.bootSession == current.bootSession &&
                candidate.uptimeMs != null &&
                current.uptimeMs != null
            ) {
                return candidate.uptimeMs > current.uptimeMs
            }
            if (candidate.uptimeMs != null && current.uptimeMs != null && candidate.uptimeMs != current.uptimeMs) {
                return candidate.uptimeMs > current.uptimeMs
            }
            return !candidate.isHistorical && candidate.receivedAtMillis > current.receivedAtMillis
        }

        // 2. Una lectura histórica nunca debe sobrescribir una lectura viva ya mostrada en el panel.
        if (candidate.isHistorical && !current.isHistorical) {
            return false
        }
        // Una lectura en vivo reemplaza una lectura histórica o precargada.
        if (!candidate.isHistorical && current.isHistorical) {
            return true
        }

        // 3. Ambas en vivo cuando al menos una carece de timestamp_ms:
        if (!candidate.isHistorical && !current.isHistorical) {
            if (current.timestampMs != null && candidate.timestampMs == null) {
                return false
            }
            val sameSession = !candidate.bootSession.isNullOrBlank() &&
                !current.bootSession.isNullOrBlank() &&
                candidate.bootSession == current.bootSession
            val candUptime = candidate.uptimeMs
            val currUptime = current.uptimeMs

            if (sameSession && candUptime != null && currUptime != null) {
                // Dentro de una misma sesión de arranque, solo un uptime estrictamente mayor es más reciente.
                return candUptime > currUptime
            }

            if (!candidate.bootSession.isNullOrBlank() &&
                !current.bootSession.isNullOrBlank() &&
                candidate.bootSession != current.bootSession
            ) {
                return candidate.receivedAtMillis >= current.receivedAtMillis
            }

            if (candUptime != null && currUptime != null && candidate.receivedAtMillis >= current.receivedAtMillis) {
                return candUptime != currUptime
            }
            return candidate.receivedAtMillis > current.receivedAtMillis
        }

        // 4. Ambas son históricas y al menos una carece de timestamp_ms:
        if (candidate.timestampMs != null && current.timestampMs == null) {
            return true
        }
        if (candidate.timestampMs == null && current.timestampMs != null) {
            return false
        }
        if (!candidate.bootSession.isNullOrBlank() &&
            candidate.bootSession == current.bootSession &&
            candidate.uptimeMs != null &&
            current.uptimeMs != null
        ) {
            return candidate.uptimeMs > current.uptimeMs
        }
        return candidate.receivedAtMillis > current.receivedAtMillis
    }

    /**
     * Selecciona únicamente la lectura más reciente de un lote respecto al estado actual del panel,
     * evitando actualizar la UI por cada lectura individual de una ráfaga histórica.
     */
    fun selectMostRecentForPanel(
        candidates: List<MqttTelemetry>,
        current: MqttTelemetry?
    ): MqttTelemetry? {
        var best: MqttTelemetry? = current
        var changed = false
        for (item in candidates) {
            if (isNewerTelemetryForPanel(item, best)) {
                best = item
                changed = true
            }
        }
        return if (changed) best else null
    }

    // --- Parsers defensivos MQTT ---

    fun parseMqttTelemetry(rawPayload: String, nowMs: Long = System.currentTimeMillis()): MqttTelemetry? {
        val trimmed = rawPayload.trim()
        if (trimmed.isEmpty() || trimmed.toByteArray(Charsets.UTF_8).size > MAX_PAYLOAD_SIZE) {
            return null
        }
        return try {
            if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) return null
            val json = JSONObject(trimmed)

            val turbidez = when {
                json.has("turbidez") && !json.isNull("turbidez") -> json.optDouble("turbidez", Double.NaN)
                json.has("turb") && !json.isNull("turb") -> json.optDouble("turb", Double.NaN)
                json.has("turbidity") && !json.isNull("turbidity") -> json.optDouble("turbidity", Double.NaN)
                else -> Double.NaN
            }
            if (turbidez.isNaN() || turbidez.isInfinite()) return null

            val readingId = if (json.has("reading_id") && !json.isNull("reading_id")) {
                json.optString("reading_id", "").trim().ifBlank { null }
            } else {
                null
            }

            val seq = if (json.has("seq") && !json.isNull("seq")) {
                val rawSeq = json.optLong("seq", -1L)
                if (rawSeq >= 0L) rawSeq else null
            } else {
                null
            }

            val timestampMs = if (json.has("timestamp_ms") && !json.isNull("timestamp_ms")) {
                val rawTs = json.optLong("timestamp_ms", -1L)
                if (rawTs > 0L) rawTs else null
            } else {
                null
            }

            val bootSession = if (json.has("boot_session") && !json.isNull("boot_session")) {
                json.optString("boot_session", "").trim().ifBlank { null }
            } else {
                null
            }

            val aireadorOn = parseFlexibleBoolean(json, "aireador", "aerator", "aireador_encendido") ?: false

            val feederRawStr = json.optString("alimentador", "")
            val alimentadorActivo = when {
                feederRawStr.equals("DISPENSANDO", ignoreCase = true) ||
                    feederRawStr.equals("ACTIVO", ignoreCase = true) -> true
                else -> parseFlexibleBoolean(json, "alimentador", "feeder", "alimentador_activo") ?: false
            }
            val alimentadorPospuesto = feederRawStr.equals("POSPUESTO", ignoreCase = true) ||
                (parseFlexibleBoolean(json, "pospuesto", "alimentador_pospuesto") ?: false)

            // Leer intervalo_ms de la telemetría y convertirlo a segundos
            val intervaloSeg = when {
                json.has("intervalo_ms") && !json.isNull("intervalo_ms") -> {
                    val ms = json.optLong("intervalo_ms", -1L)
                    if (ms > 0L) (ms / 1000L).toInt().coerceAtLeast(1) else null
                }
                json.has("intervalo_seg") && !json.isNull("intervalo_seg") ->
                    json.optInt("intervalo_seg", -1).takeIf { it > 0 }
                else -> null
            }

            val proxAlimSeg = when {
                json.has("prox_alim_ms") && !json.isNull("prox_alim_ms") -> {
                    val ms = json.optLong("prox_alim_ms", -1L)
                    if (ms >= 0L) (ms / 1000L).toInt() else null
                }
                json.has("proxAlimMs") && !json.isNull("proxAlimMs") -> {
                    val ms = json.optLong("proxAlimMs", -1L)
                    if (ms >= 0L) (ms / 1000L).toInt() else null
                }
                json.has("prox_alim_seg") && !json.isNull("prox_alim_seg") ->
                    json.optInt("prox_alim_seg", -1).takeIf { it >= 0 }
                else -> null
            }

            val uptimeMs = if (json.has("uptime_ms") && !json.isNull("uptime_ms")) {
                json.optLong("uptime_ms", -1L).takeIf { it >= 0L }
            } else {
                null
            }

            val rawTemperatura = when {
                json.has("temperatura") -> {
                    if (json.isNull("temperatura")) null
                    else json.optDouble("temperatura", Double.NaN).takeIf { !it.isNaN() && !it.isInfinite() }?.toFloat()
                }
                json.has("temp") && !json.isNull("temp") -> {
                    json.optDouble("temp", Double.NaN).takeIf { !it.isNaN() && !it.isInfinite() }?.toFloat()
                }
                else -> null
            }

            val sensorTemperatura = if (json.has("sensor_temperatura") && !json.isNull("sensor_temperatura")) {
                json.optString("sensor_temperatura", "").trim().ifBlank { null }
            } else {
                null
            }

            val sensorEstado = if (json.has("sensor_estado") && !json.isNull("sensor_estado")) {
                json.optString("sensor_estado", "").trim().lowercase().ifBlank { null }
            } else {
                null
            }

            val explicitTempAvailable = parseFlexibleBoolean(json, "temperatura_disponible")
            val isSensorError = sensorEstado.equals("error", ignoreCase = true)
            val tempAvailable = (explicitTempAvailable ?: true) && rawTemperatura != null && !isSensorError
            val effectiveTemp = if (tempAvailable) rawTemperatura else null

            val tempMin = if (json.has("temperatura_min") && !json.isNull("temperatura_min")) {
                json.optDouble("temperatura_min", Double.NaN).takeIf { !it.isNaN() && !it.isInfinite() }?.toFloat()
            } else {
                null
            }

            val tempMax = if (json.has("temperatura_max") && !json.isNull("temperatura_max")) {
                json.optDouble("temperatura_max", Double.NaN).takeIf { !it.isNaN() && !it.isInfinite() }?.toFloat()
            } else {
                null
            }

            val estadoGeneral = if (json.has("estado") && !json.isNull("estado")) {
                json.optString("estado", "").trim().lowercase().ifBlank { null }
            } else {
                null
            }

            val isHistorical = parseFlexibleBoolean(
                json,
                "historica",
                "es_historica",
                "historical",
                "is_historical",
                "buffered",
                "retransmision"
            ) ?: false

            MqttTelemetry(
                readingId = readingId,
                seq = seq,
                turbidez = turbidez.toFloat().coerceIn(0f, 100f),
                aireadorEncendido = aireadorOn,
                alimentadorActivo = alimentadorActivo,
                alimentadorPospuesto = alimentadorPospuesto,
                intervaloAlimentacionSeg = intervaloSeg,
                proxAlimentacionSeg = proxAlimSeg,
                temperatura = effectiveTemp,
                temperaturaDisponible = tempAvailable,
                sensorTemperatura = sensorTemperatura,
                sensorEstado = sensorEstado,
                temperaturaMin = tempMin,
                temperaturaMax = tempMax,
                estadoGeneral = estadoGeneral,
                timestampMs = timestampMs,
                uptimeMs = uptimeMs,
                isHistorical = isHistorical,
                bootSession = bootSession,
                receivedAtMillis = nowMs
            )
        } catch (_: Exception) {
            null
        }
    }

    fun parseMqttResponse(rawPayload: String, nowMs: Long = System.currentTimeMillis()): MqttCommandResponse? {
        val trimmed = rawPayload.trim()
        if (trimmed.isEmpty() || trimmed.toByteArray(Charsets.UTF_8).size > MAX_PAYLOAD_SIZE) {
            return null
        }

        return try {
            if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) return null
            val json = JSONObject(trimmed)
            val id = json.optString("id", "").trim()
            val rawTipo = when {
                json.has("tipo") && !json.isNull("tipo") -> json.optString("tipo", "")
                json.has("status") && !json.isNull("status") -> json.optString("status", "")
                else -> ""
            }.trim().uppercase()

            if (rawTipo.isEmpty()) return null
            val isErr = rawTipo.startsWith("ERR") || rawTipo == "ERROR"
            val tipo = if (isErr) "ERR" else rawTipo
            val isSuccess = !isErr

            val codigo = when {
                json.has("codigo") && !json.isNull("codigo") -> json.optString("codigo", "")
                json.has("code") && !json.isNull("code") -> json.optString("code", "")
                else -> if (isSuccess) "OK" else "UNKNOWN_ERROR"
            }.trim().ifBlank { if (isSuccess) "OK" else "UNKNOWN_ERROR" }

            val uptimeMs = if (json.has("uptime_ms") && !json.isNull("uptime_ms")) {
                json.optLong("uptime_ms", -1L).takeIf { it >= 0L }
            } else {
                null
            }

            val bootSession = if (json.has("boot_session") && !json.isNull("boot_session")) {
                json.optString("boot_session", "").trim().ifBlank { null }
            } else {
                null
            }

            val timestampMs = if (json.has("timestamp_ms") && !json.isNull("timestamp_ms")) {
                val rawTs = json.optLong("timestamp_ms", -1L)
                if (rawTs > 0L) rawTs else null
            } else {
                null
            }

            val extraMsg = json.optString("mensaje", json.optString("msg", "")).trim()
            val message = if (extraMsg.isNotEmpty()) {
                "$codigo ($extraMsg)"
            } else {
                codigo
            }

            MqttCommandResponse(
                id = id,
                tipo = tipo,
                codigo = codigo,
                uptimeMs = uptimeMs,
                bootSession = bootSession,
                timestampMs = timestampMs,
                isSuccess = isSuccess,
                message = message,
                receivedAtMillis = nowMs
            )
        } catch (_: Exception) {
            null
        }
    }

    fun parseMqttDeviceStatus(rawPayload: String, nowMs: Long = System.currentTimeMillis()): MqttDeviceStatus? {
        val trimmed = rawPayload.trim()
        if (trimmed.isEmpty() || trimmed.toByteArray(Charsets.UTF_8).size > MAX_PAYLOAD_SIZE) {
            return null
        }

        return try {
            if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
                val json = JSONObject(trimmed)
                val online = when {
                    json.has("online") -> json.optBoolean("online", false)
                    json.has("conectado") -> json.optBoolean("conectado", false)
                    else -> {
                        val txt = json.optString("estado", json.optString("status", "")).lowercase()
                        txt == "online" || txt == "conectado" || txt == "connected" || txt == "ok"
                    }
                }
                val rawLabel = json.optString("estado", json.optString("status", if (online) "online" else "offline"))
                MqttDeviceStatus(isOnline = online, rawStatus = rawLabel, receivedAtMillis = nowMs)
            } else {
                val lower = trimmed.lowercase()
                val online = lower == "online" || lower == "conectado" || lower == "connected" || lower == "1" || lower == "true"
                MqttDeviceStatus(isOnline = online, rawStatus = trimmed, receivedAtMillis = nowMs)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun parseFlexibleBoolean(json: JSONObject, vararg keys: String): Boolean? {
        for (key in keys) {
            if (!json.has(key) || json.isNull(key)) continue
            val value = json.opt(key)
            when (value) {
                is Boolean -> return value
                is Number -> return value.toInt() == 1
                is String -> {
                    val lower = value.trim().lowercase()
                    return when (lower) {
                        "1", "true", "on", "encendido", "activo" -> true
                        "0", "false", "off", "apagado", "inactivo" -> false
                        else -> null
                    }
                }
            }
        }
        return null
    }
}
