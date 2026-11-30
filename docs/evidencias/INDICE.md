# Evidencias ES3

Capturas reales del desarrollo y las pruebas del 30 de noviembre. Las capturas de diagnóstico no se presentan como pruebas exitosas.

| Archivo | Qué acredita |
|---|---|
| [01-broker-estado-previo.webp](01-broker-estado-previo.webp) | Navegador conectado; estado retenido offline, no acredita conexión del ESP32. |
| [02-android-configuracion.webp](02-android-configuracion.webp) | Configuración TLS/HMAC, clave oculta. |
| [03-android-reconexion.webp](03-android-reconexion.webp) | Reconexión de Android durante fallo de comunicación. |
| [04-serial-error-tls.png](04-serial-error-tls.png) | Diagnóstico de conexión; no acredita validación del certificado. |
| [05-hivemq-telemetria-firmada.png](05-hivemq-telemetria-firmada.png) | Telemetría firmada, lecturas históricas y actuales y envío de FEED sin firma. |
| [06-hivemq-alerta-y-ack.png](06-hivemq-alerta-y-ack.png) | Turbidez 100 %, aireador activo y ACK de almacenamiento firmado QoS 1; comando inexistente sin firma. |
| [07-hivemq-valor-invalido.png](07-hivemq-valor-invalido.png) | Envío de SET_INTERVAL 999 sin firma; no acredita OUT_OF_RANGE. |
| [08-hivemq-json-incompleto.png](08-hivemq-json-incompleto.png) | Envío de JSON incompleto. |
| [09-hivemq-firma-invalida.png](09-hivemq-firma-invalida.png) | Envío de sobre con MAC de ceros; no acredita por sí solo rechazo. |
| [10-rechazo-hmac.png](10-rechazo-hmac.png) | Serial confirma rechazo de mensaje sin firma válida y ACK RAM posteriores. |
| [11-desconexion-wifi.png](11-desconexion-wifi.png) | Reintentos Wi-Fi crecientes y persistencia durante desconexión. |
| [12-almacenamiento-offline.png](12-almacenamiento-offline.png) | LittleFS acumula siete lecturas pendientes. |
| [13-sincronizacion-completada.webp](13-sincronizacion-completada.webp) | ACK de registros de flash, pendientes=0, WiFi=3 y MQTT=0. |
| [14-serial-error-flash.webp](14-serial-error-flash.webp) | Incidencia anterior: memoria no disponible; corregida posteriormente según capturas 11–13. |
| [android-diagnostico-1.jpg](android-diagnostico-1.jpg) | Configuración Android: tópicos y botones; clave oculta. |
| [android-diagnostico-2.jpg](android-diagnostico-2.jpg) | Configuración Android: TLS y clave oculta. |
| [android-diagnostico-3.jpg](android-diagnostico-3.jpg) | Monitor Android en reconexión; no es captura de éxito. |
| [android-diagnostico-4.jpg](android-diagnostico-4.jpg) | Monitor Android sin lecturas durante diagnóstico. |
| [android-diagnostico-5.jpg](android-diagnostico-5.jpg) | Configuración Android: parámetros del broker, clave oculta. |

## Incorporar antes de la entrega

El equipo reportó que tomó capturas finales en el teléfono, pero estas no fueron adjuntadas a este paquete. Agregar al mismo directorio: monitor en vivo, control manual y ACK, historial actualizado, segundo dispositivo si fue probado y fotografía del circuito si está disponible. Registrar modelos/versiones Android, capacidad física LittleFS y resultados de comandos correctamente firmados UNKNOWN_CMD y OUT_OF_RANGE. No inventar resultados.

Las pruebas negativas sin firma demuestran autenticación, no validación de rango o comando después de autenticar. No publicar secretos ni claves HMAC.
