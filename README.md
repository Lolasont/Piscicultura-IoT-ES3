# Piscicultura IoT — Evaluación Sumativa 3 (TI3042)
**Asignatura:** TI3042 — Aplicaciones Móviles para IoT  
**Plataforma:** Android nativo (Kotlin + Material 3) conectado a ESP32 físico vía MQTT  

## Descripción del Proyecto
Aplicación móvil de monitoreo y control para estanques de piscicultura a pequeña escala. La app inicia directamente en el Panel de Control (`EstacionActivity`), conectándose al microcontrolador **ESP32 físico** a través del broker MQTT **HiveMQ** (`broker.hivemq.com:1883`) sin requerir autenticación Firebase ni modo de simulación Bluetooth.

### Capacidades Principales
- **Monitoreo en tiempo real por MQTT:**
  - **Temperatura ambiental (sensor DHT11 en GPIO 4):** lectura en °C, estado del sensor (`ok` / `error`), alerta visual fuera de rango (`18.0–26.0 °C` configurables por telemetría) y aviso honesto *"Sensor no disponible"* si falla.
  - **Turbidez del agua (potenciómetro):** porcentaje `0–100 %` con umbral de alerta sobre `60 %`.
  - **Aireador y Alimentador:** estado operativo actual, indicador de interbloqueo (pospuesto cuando el aireador está encendido) y cuenta regresiva de próxima alimentación.
- **Control remoto bidireccional con correlación UUID:**
  - Encender/Apagar aireador, dispensar alimento manual (`FEED`) y configurar intervalo de alimentación entre `5` y `300` segundos (`SET_INTERVAL`).
  - Visualización de la última respuesta `ACK`/`ERR` del ESP32 con código exacto, hora de recepción y `uptime_ms`.
- **Persistencia local con Room y recuperación tras desconexiones:**
  - Almacenamiento local completo en SQLite (`piscicultura_telemetry.db`) mediante **Room** (`TelemetryEntity`, `TelemetryDao`, `PisciculturaDatabase` v2 con `MIGRATION_1_2`).
  - Deduplicación por `reading_id` y envío de confirmaciones **MQTT QoS 1 sin retain** en `/sync/ack` únicamente después de confirmar el guardado en Room (incluyendo reconfirmación de duplicados).
  - Procesamiento por micro-lotes fuera del hilo principal para ráfagas históricas enviadas desde LittleFS del ESP32, gráficos por lotes (turbidez y temperatura) e historial filtrable (`Todas`, `En vivo`, `Históricas`) disponible incluso sin conexión.
- **Resiliencia y seguridad preparada:**
  - Reconexión automática al broker MQTT con *backoff* exponencial (`1, 2, 4, 8, 16, 30 s`) y detección de ESP32 desconectado tras 10 s sin paquetes.
  - Contrato `DeviceAuthProvider`, `MqttConfig` y `MqttConfigStorage` con pantalla **Configuración MQTT** (`ConfiguracionActivity`) listos para ajustar broker, puerto, namespace, TLS (puerto `8883`) y credenciales de dispositivo.

---

## Protocolo MQTT (`inacap/ti3042/piscicultura_riffo_ruiz`)

| Tópico | Dirección | Formato / Uso |
| :--- | :---: | :--- |
| `.../telemetria` | ESP32 → App | JSON con `reading_id`, `seq`, `turbidez`, `aireador`, `alimentador`, `intervalo_ms`, `prox_alim_ms`, `temperatura`, `temperatura_disponible`, `sensor_temperatura`, `sensor_estado`, `temperatura_min`, `temperatura_max`, `estado`, `timestamp_ms`, `uptime_ms`. |
| `.../respuestas` | ESP32 → App | JSON `{"id":"UUID","tipo":"ACK|ERR","codigo":"...","uptime_ms":12345}`. |
| `.../estado` | ESP32 → App | Estado `online` / `offline` del ESP32. |
| `.../comandos` | App → ESP32 | Sin *retain*: `{"id":"UUID","cmd":"AIREADOR","valor":true|false}`, `{"id":"UUID","cmd":"FEED"}`, `{"id":"UUID","cmd":"SET_INTERVAL","valor":30}`. |
| `.../sync/ack` | App → ESP32 | QoS 1, sin *retain*: `{"reading_id":"...","seq":123}` tras guardar en Room. |

---

## Arquitectura del Código Android

- `cl.inacap.piscicultura.domain.Protocol`: construcción y parseo defensivo de tramas JSON MQTT, mensajes descriptivos de ACK/ERR y selección segura de lectura más reciente considerando `timestamp_ms` y reinicios del ESP32.
- `cl.inacap.piscicultura.mqtt`: `MqttConfig`, `MqttConfigStorage` y `MqttManager` (Eclipse Paho MQTTv3 + corrutinas `Dispatchers.IO`, canales sin pérdida para ráfagas).
- `cl.inacap.piscicultura.data.local`: base de datos Room (`PisciculturaDatabase`, `TelemetryEntity`, `TelemetryDao`, `RoomTelemetryLocalDataSource`).
- `cl.inacap.piscicultura.data.repository`: `EstacionRepository` y contratos de almacenamiento local.
- `cl.inacap.piscicultura.security`: `DeviceAuthProvider` para futura autenticación/TLS del cliente MQTT.
- `cl.inacap.piscicultura.ui`: `EstacionActivity`, `EstacionViewModel`, `HistorialActivity`, `HistorialViewModel`, `ConfiguracionActivity`, `TelemetryHistoryAdapter`, `TurbidityTrendChartView` y `TemperatureTrendChartView`.
- `firmware/firmware.ino`: código fuente del microcontrolador ESP32 (conservado sin cambios desde Android).

---

## Compilación y Pruebas

1. **Requisitos:** Android Studio (SDK 36 / minSdk 26 / targetSdk 34) y JDK 11+. No requiere `google-services.json` ni configuración de Firebase.
2. **Permisos en AndroidManifest:** únicamente `INTERNET` y `ACCESS_NETWORK_STATE`.
3. **Pruebas unitarias y Robolectric:**
   ```bash
   gradle :app:testDebugUnitTest --tests "cl.inacap.piscicultura.MqttProtocolRobolectricTest" --tests "cl.inacap.piscicultura.TelemetryPersistenceRobolectricTest" --tests "com.example.ExampleUnitTest"
   ```
