# Piscicultura IoT — Evaluación Sumativa 3 (TI3042)

Aplicación Android para monitorear y controlar un prototipo físico de piscicultura a pequeña escala mediante ESP32 y MQTT.

## 1. Datos del proyecto

| Dato | Descripción |
|---|---|
| Asignatura | TI3042 — Aplicaciones Móviles para IoT |
| Integrantes | Martín Riffo Fuentes y Felipe Ruiz Valdebenito |
| Sección | Por completar por el equipo |
| Problema | La supervisión manual de un estanque dificulta detectar cambios ambientales y mantener una alimentación regular. |
| Solución | Monitoreo remoto, alertas, alimentación automática y manual, control de aireación e historial local. |
| Microcontrolador | ESP32 clásico; placa seleccionada en Arduino IDE: ESP32 Dev Module (referencia comercial exacta por confirmar). |
| Sensores | DHT11 de temperatura ambiental y potenciómetro como simulador de turbidez. |
| Actuadores | Servomotor SG90 como alimentador y LED integrado como representación del aireador. |
| Comunicación | Wi-Fi de 2,4 GHz y MQTT sobre TLS, broker público HiveMQ. |
| Reparto de tareas | Por completar por los integrantes según su participación efectiva. |

El proyecto continúa el trabajo de la ES2 ([repositorio original](https://github.com/Lolasont/Piscicultura-a-peque-a-escala)). Para la ES3 se integra el ESP32 físico, se elimina Firebase, el inicio de sesión y el modo de simulación mediante otro teléfono, y se incorporan persistencia, reconexión y autenticación de mensajes.

## 2. Esquema de conexiones

![Esquema lógico de conexiones ESP32](docs/esquema.svg)

| Componente | Pin o cable | Conexión |
|---|---|---|
| DHT11 | S (señal) | GPIO 14 |
| DHT11 | V | 3V3 |
| DHT11 | G | GND |
| Potenciómetro | Central | GPIO 34 (ADC de 12 bits) |
| Potenciómetro | Extremos | 3V3 y GND |
| SG90 | Amarillo (señal) | GPIO 15 |
| SG90 | Rojo | VIN del ESP32 (5 V nominales desde USB) |
| SG90 | Café | GND común |
| LED integrado | Señal | GPIO 2; sin cable adicional |

El esquema es lógico, no un plano de la posición física de los pines. El servo se alimenta desde VIN del ESP32 (5 V nominales con la placa conectada por USB) y comparte GND con la placa. No se alimenta desde GPIO ni desde 3V3. El DHT11 no se sumerge en agua.

## 3. Protocolo de comunicación

**Broker:** `broker.hivemq.com:8883` (MQTT sobre TLS). Cliente web de diagnóstico: [HiveMQ WebSocket Client](https://www.hivemq.com/demos/websocket-client/), puerto 8884 con SSL.

**Namespace:** `inacap/ti3042/piscicultura_riffo_ruiz`.

MQTT delimita cada mensaje; los mensajes de aplicación contienen un JSON exterior con dos campos: `payload` (cadena JSON interior exacta) y `mac` (firma HMAC-SHA256 hexadecimal). La firma se calcula sobre el tópico completo, un salto LF y el texto interior UTF-8, utilizando una clave compartida de 64 caracteres hexadecimales ASCII. No se transmite la clave.

El firmware limita el mensaje exterior a 1400 bytes y el contenido interior de órdenes y confirmaciones a 512 bytes; el buffer MQTT es de 2048 bytes. Se verifica la estructura, la firma y los parámetros antes de ejecutar órdenes. Las tramas exteriores corruptas o con firma inválida se descartan sin accionar ni eliminar registros; los errores de comandos autenticados reciben ERR cuando corresponde.

| Tópico relativo | Dirección | Contenido |
|---|---|---|
| `/telemetria` | ESP32 → Android | Temperatura, turbidez, estado de actuadores, intervalo, identificador, secuencia, hora, uptime, sesión y marca histórica. Firmado. |
| `/comandos` | Android → ESP32 | Orden, UUID, sesión de arranque, contador temporal y valor si corresponde. Firmado, sin retain. |
| `/respuestas` | ESP32 → Android | UUID, tipo ACK/ERR, código, sesión, timestamp y uptime. Firmado. |
| `/sync/ack` | Android → ESP32 | `reading_id` y `seq` después del guardado en Room; firmado, QoS 1, sin retain. |
| `/estado` | ESP32 → Android | `online` / `offline` retenido (LWT); orientativo, sin firma. |

### Órdenes

| Comando | Parámetro | Validación | Respuesta |
|---|---|---|---|
| `FEED` | Sin valor | Solo si el aireador está apagado y el servo no está activo | ACK OK o ERR FEED_BLOCKED |
| `AIREADOR` | Booleano `valor` | `true` fuerza encendido; `false` devuelve a automático si las condiciones lo permiten | ACK OK o ERR SAFETY_BLOCK / INVALID_VALUE |
| `SET_INTERVAL` | Entero `valor` en segundos | 5–300 inclusive; guarda cambios mediante Preferences | ACK OK o ERR OUT_OF_RANGE / INVALID_VALUE / STORAGE_ERROR |

Ejemplo del JSON interior (ilustrativo; sesión y contador deben obtenerse en tiempo real y firmarse):

```json
{"id":"test-01","cmd":"SET_INTERVAL","valor":30,"boot_session":"SESION_ACTUAL","counter":1796062597000}
```

Otros errores: `INVALID_LENGTH`, `INVALID_JSON`, `INVALID_FIELDS`, `INVALID_ID`, `INVALID_SESSION`, `REPLAY_OR_EXPIRED`, `UNKNOWN_CMD`. El ID tiene un máximo de 48 caracteres. El contador debe ser creciente para la sesión y estar dentro de una ventana de ±60 segundos respecto del reloj del ESP32.

La telemetría se genera cada 3 segundos, con `timestamp_ms` UTC cuando NTP está disponible y `null` cuando no hay hora sincronizada. Android conserva las marcas originales y presenta el historial. Los valores de turbidez son porcentajes simulados (0–100); el umbral de alerta es superior a 60 %. Los límites demostrativos de temperatura ambiental son 18–26 °C. El servo abre a 90° durante 500 ms y retorna a 0°; intervalo inicial de 15 s.

### Cliente web HiveMQ (pruebas y observación)

Abrir [HiveMQ WebSocket Client](https://www.hivemq.com/demos/websocket-client/).

| Campo | Valor |
|---|---|
| Host | `broker.hivemq.com` |
| Port | `8884` (WebSocket TLS; ESP32 y Android usan 8883) |
| ClientID | Automático y único |
| Username / Password | Vacíos |
| Keep Alive | 60 |
| SSL / Clean Session | Activados |
| Last-Will Topic / Message | Vacíos |
| Last-Will Retain | Desactivado |

Pulsar Connect. En Subscriptions, agregar `inacap/ti3042/piscicultura_riffo_ruiz/#` con QoS 0. No se necesita la clave HMAC para observar mensajes; la firma no es la clave secreta.

Para probar rechazo de autenticación, publicar en `inacap/ti3042/piscicultura_riffo_ruiz/comandos` (QoS 0, Retain desactivado) el siguiente mensaje sin firma:

```json
{"id":"prueba-01","cmd":"FEED"}
```

El monitor serial debe mostrar `[SEC] Mensaje sin firma valida descartado`. El carácter `#` se usa solamente en suscripciones. Para demostrar específicamente `UNKNOWN_CMD` y `OUT_OF_RANGE` se necesitan órdenes firmadas con la sesión y el contador actuales; las tramas sin firma no llegan a esas validaciones.

## 4. Seguridad

| Control | Implementación | Comprobación |
|---|---|---|
| Cifrado de transporte TLS | Firmware con `WiFiClientSecure`; Android mediante conexión `ssl://` al puerto 8883. | Conexión y telemetría observadas en pruebas físicas reportadas por el equipo. Capturar configuración y monitor serial; prueba de tráfico cifrado pendiente de documentar. |
| Autenticación e integridad HMAC-SHA256 | Firmware: `makeMac`, `publishSigned`, `verifyEnvelope`, `mensaje`; Android: `HmacCrypto.kt`, `HmacKeyStore.kt` y lógica MQTT. | Comunicación firmada funcional reportada. Prueba negativa observada en monitor serial: [rechazo HMAC](docs/evidencias/10-rechazo-hmac.png). Google AI Studio reportó pruebas automatizadas de seguridad aprobadas. |
| Prevención de repetición de órdenes | Sesión de arranque y contador creciente con ventana temporal de ±60 s. | Implementado en firmware; prueba de repetición pendiente de registrar. |
| Protección de secretos | `secrets.h` local excluido de Git; clave configurada en Android y protegida mediante Android Keystore cuando está disponible. | Pantalla de configuración muestra almacenamiento cifrado; revisar repositorio y APK antes de publicar. |

**Limitación TLS:** durante las pruebas del ESP32 se produjo el error X509 -9984. Para recuperar el funcionamiento se utilizó `net.setInsecure()`, que conserva el cifrado pero desactiva la autenticación del servidor. No se afirma que el certificado del ESP32 esté validado. Android mantiene su validación de certificados y hostname. Este es un prototipo académico; no es adecuado para producción sin resolver dicha limitación.

**Riesgo sin controles:** un tercero podría intentar enviar órdenes, alterar datos o falsificar confirmaciones de almacenamiento. HMAC impide aceptar mensajes alterados o sin clave válida; no oculta los datos a otros clientes del broker público. El tópico de estado sin firma puede falsificarse, por lo que la telemetría firmada es la referencia para habilitar el control.

**Credenciales:** generar una clave aleatoria propia, igual en ESP32 y Android, sin incluirla en el repositorio, capturas ni APK. Usar `secrets.example.h` únicamente como plantilla. El broker público no requiere usuario ni contraseña. El enfoque se alinea con los principios de confidencialidad, integridad y reducción de exposición de ISO 27000, sin afirmar certificación ni cumplimiento integral.

## 5. Datos personales

La aplicación no solicita cuentas, nombres, correo, ubicación ni información personal de operarios. No utiliza Firebase ni autenticación de usuarios.

| Dato | Viaja por MQTT | Almacenamiento y protección |
|---|---|---|
| Temperatura, turbidez y actuadores | Sí | LittleFS y Room; HMAC y TLS con la limitación indicada. Broker público visible para terceros. |
| Identificador de dispositivo y hora | Sí | Historial técnico; puede permitir correlacionar un dispositivo o actividad, aunque no se asocia a una cuenta. |
| Clave HMAC | No | `secrets.h` local y Android Keystore (o memoria de sesión si no está disponible). |
| Credenciales Wi-Fi | No | Configuración local del ESP32; no publicar. |

El broker y la red pueden procesar metadatos de conexión como direcciones IP. No se transmiten datos personales de usuarios de forma intencional.

## 6. Reconexión y plan de contingencia

Android reintenta automáticamente con espera de 1, 2, 4, 8, 16 y 30 segundos, reiniciando la espera al recuperar la conexión. El firmware aplica espera creciente con tope de 30 s y una espera inicial Wi-Fi de 15 s. La interfaz diferencia conexión al broker de disponibilidad del ESP32 y conserva la última lectura disponible.

| Falla | Detección y respuesta | Recuperación |
|---|---|---|
| Pérdida de Wi-Fi o MQTT | Aviso en Android, controles remotos deshabilitados sin datos actuales válidos; ESP32 mantiene control autónomo, guarda lecturas y retorna aireador a AUTO al detectar la pérdida de conexión. | Reconexión automática y envío de pendientes. |
| ESP32 apagado o reiniciado | Ausencia de telemetría reciente y estado LWT orientativo. | Reinicio con servo cerrado, recuperación de cola e intervalo guardado, nueva sesión y reconexión. |
| App cerrada | No llegan confirmaciones de Room; el ESP32 conserva lecturas pendientes. | Reabrir aplicación y sincronizar sin duplicados. |
| Sensor DHT11 inválido | Temperatura `null`, aviso de sensor no disponible. | Control basado en turbidez hasta recuperar lectura válida; limitación de seguridad del prototipo. |
| Turbidez alta o temperatura fuera de rango | Aireador automático encendido y alimentador bloqueado/cerrado. | Retorno al estado permitido al normalizar condiciones. |
| NTP o TLS falla | Se conserva operación local; el firmware espera hora válida para conectarse. | Reintento de conexión; revisar red y certificados. |
| Flash llena | Se conservan registros anteriores; nuevas lecturas pueden perderse si no se pueden enviar. | Liberar registros mediante ACK válido tras reconexión. |

**Estado seguro demostrativo:** servo cerrado e inhibición de alimentación cuando el aireador está activo; control autónomo ante pérdida de red. El watchdog está incorporado; su reinicio intencional aún requiere evidencia específica.

## 7. Almacenamiento temporal sin conexión

### Android

Room/SQLite conserva las lecturas con `reading_id` como clave única. Se reciben datos en lotes, se persisten antes de emitir ACK firmado y se reconfirman duplicados ya almacenados. El historial observa los cambios de Room y actualiza la lista y contadores en tiempo real; permite consultar registros sin conexión y conserva la posición al revisar lecturas antiguas.

La sincronización implementada es ESP32 → Android/Room. No se utiliza Firebase ni existe un segundo destino externo desde Room. Esta limitación se declara expresamente respecto del apartado de almacenamiento externo de la plantilla.

### ESP32

| Dato | Valor |
|---|---|
| Mecanismo | LittleFS para lecturas; Preferences/NVS para intervalo de alimentación. |
| Tamaño de lectura | JSON variable, máximo 511 bytes antes del sobre HMAC. |
| Espacio asignado | Depende del esquema de particiones; el firmware informa `LittleFS.totalBytes()` y `usedBytes()` en monitor serial. Valor real pendiente de registrar. |
| Capacidad lógica | 256 lecturas; máximo 130.816 bytes de contenido (127,75 KiB), sin contar metadatos. La capacidad física efectiva puede ser menor. |
| Duración teórica | 12 min 48 s a una lectura cada 3 s, sin órdenes adicionales. |
| Cola llena | Conserva registros anteriores; si no hay espacio ni envío posible, descarta nuevas lecturas y contabiliza pérdidas. |
| Desgaste | Online conserva hasta 8 lecturas temporalmente en RAM esperando ACK; si no llega en aproximadamente 6 s, intenta persistir. Offline guarda directamente en flash. Usa archivo temporal y renombrado. |
| Vaciado | Publicación de pendientes separada por 500 ms, reintentos de 15 s; elimina solo tras ACK firmado que coincide con `reading_id` y `seq`. |

Se observó recuperación de 162 registros al arrancar y, el 30 de noviembre, acumulación de lecturas durante una desconexión Wi-Fi y vaciado posterior de la cola hasta cero mediante ACK. Véanse las [capturas de almacenamiento y recuperación](docs/evidencias/INDICE.md). Con `STRICT_PERSISTENCE=false`, una pérdida abrupta de energía puede perder lecturas aún en RAM; no se garantiza pérdida cero para cortes ni colas llenas. La versión incluida establece `FORMAT_IF_MOUNT_FAILED=false` para evitar borrados accidentales. Si la memoria está sin inicializar, autorizar el formateo solo cuando no haya registros que preservar, y volver a desactivarlo después.

## 8. Consumo energético

Todo el prototipo se alimenta por USB del ESP32; el servo recibe 5 V nominales desde el pin VIN de la placa, con GND común. No se utiliza batería, por lo que no corresponde estimar autonomía real. El cálculo de referencia siguiente es teórico, no medido. Los porcentajes son hipótesis de trabajo y los componentes sin identificación exacta se indican como tales.

| Componente y estado | Tensión | Corriente de referencia | Tiempo supuesto | Corriente promedio |
|---|---:|---:|---:|---:|
| ESP32 Wi-Fi RX | 3,3 V | 100 mA [1] | 90 % | 90 mA |
| ESP32 Wi-Fi TX 802.11b | 3,3 V | 240 mA [1] | 10 % | 24 mA |
| DHT11 medición (estimación conservadora) | 3,3 V | 1,5 mA [2] | 100 % | 1,5 mA |
| Potenciómetro (supuesto 10 kΩ) | 3,3 V | 0,33 mA (I=V/R) | 100 % | 0,33 mA |
| LED (supuesto R=330 Ω, Vf=2 V) | 3,3 V | 3,94 mA | 50 % | 1,97 mA |
| Servo SG90 movimiento sin carga | 5 V | 140 mA [3] | 6,67 % (1 s / 15 s) | 9,33 mA |
| Servo SG90 detenido | 5 V | 5 mA [3] | 93,33 % | 4,67 mA |

- Riel 3,3 V: 117,8 mA promedio; potencia = 3,3 × 0,1178 = 0,389 W.
- Riel 5 V: 14 mA promedio; potencia = 5 × 0,014 = 0,070 W.
- **Potencia total estimada: 0,459 W**, equivalente ideal a unos **92 mA a 5 V**, sin pérdidas del regulador, otros consumos de placa ni carga mecánica. No sumar directamente corrientes de tensiones distintas.

La ficha de servo consultada corresponde a una variante SG90 digital a 4,8 V y sirve como referencia aproximada, no como identificación del servo instalado. Los picos bajo carga pueden ser considerablemente superiores; esta estimación no dimensiona la fuente USB ni el pin VIN. Si aparecen reinicios por picos del servo, se recomienda una fuente externa de 5 V adecuada con GND común como mejora futura; no forma parte del montaje actual. Confirmar resistencia del potenciómetro, LED y modelo de placa/servo para afinar el cálculo.

**Decisiones de ahorro:** muestreo DHT11 y envío periódico cada 3 s, reintentos con backoff, guardado en RAM cuando hay ACK y procesamiento por lotes en Android. No se aplica deep sleep porque el controlador necesita monitoreo y disponibilidad para recibir órdenes. En Android, la conexión MQTT, la pantalla y las operaciones de almacenamiento consumen energía; el procesamiento por lotes y el backoff reducen trabajo repetitivo.

**Referencias técnicas:**

1. [Espressif Systems — ESP32 Series Datasheet, sección 5.4, consumo RF](https://documentation.espressif.com/esp32_datasheet_en.html).
2. [Aosong — DHT11 Datasheet, sección 7, características eléctricas](https://www.electronicoscaldas.com/datasheet/DHT11_Aosong.pdf).
3. [SunFounder — ficha técnica SF0180 SG90, corriente de movimiento y reposo](https://www.sunfounder.com/products/sf0180-servo-motor).

## 9. Compatibilidad

| Parámetro | Valor |
|---|---|
| minSdk | 26 (Android 8.0); mínimo declarado por el proyecto. |
| targetSdk | 34 (Android 14). |
| compileSdk | 36, minor API 1 (según configuración del proyecto exportado). |
| ABIs declaradas | armeabi-v7a, arm64-v8a, x86, x86_64. |

| Dispositivo | Versión Android | Arquitectura | Resultado |
|---|---|---|---|
| Teléfono utilizado por el equipo | Por registrar | Por registrar | Monitoreo y control funcional reportado; historial actualizado posteriormente. |
| Segundo dispositivo | Por registrar | Por registrar | Pendiente de confirmar y documentar. |

Las ABIs declaradas no equivalen a pruebas físicas en las cuatro arquitecturas. Google AI Studio informó 31/31 pruebas unitarias/Robolectric aprobadas y compilación debug exitosa tras corregir el historial. No se han adjuntado aquí los reportes originales de Gradle.

## 10. Cómo compilar y ejecutar

### Firmware

1. Abrir `firmware/piscicultura_esp32/piscicultura_esp32.ino` en Arduino IDE, seleccionar `ESP32 Dev Module` y el puerto correspondiente.
2. Instalar PubSubClient, ArduinoJson 7, ESP32Servo, DHT sensor library y Adafruit Unified Sensor. WiFi, WiFiClientSecure, Preferences, LittleFS y mbedTLS pertenecen al entorno ESP32. Registrar las versiones utilizadas si están disponibles.
3. Copiar `secrets.example.h` a `secrets.h` y completar localmente SSID, contraseña Wi-Fi y clave HMAC. Conservar `root_ca.h` junto al sketch (la versión probada utiliza `setInsecure()` y no valida actualmente el certificado). La clave puede generarse con `python firmware/generar_clave.py`. Nunca publicar secretos.
4. Compilar y cargar; abrir monitor serial a 115200 baudios. Mantener el esquema de particiones y evitar borrar la flash durante pruebas de persistencia.

### Android

Abrir el proyecto en Android Studio con el SDK indicado y JDK compatible con Gradle/AGP (usar el JDK integrado de Android Studio compatible; Java 11 es el nivel de compilación del código, no necesariamente el JDK requerido por Gradle). El proyecto incluye Gradle Wrapper.

```bash
./gradlew :app:testDebugUnitTest
./gradlew :app:assembleDebug
```

En Windows utilizar `gradlew.bat` en lugar de `./gradlew`. Si la configuración debug referencia un keystore local inexistente, utilizar la firma debug estándar de Android Studio; no publicar el keystore ni su contraseña.

APK generado en `app/build/outputs/apk/debug/app-debug.apk`. Descarga de la entrega: [GitHub Releases](https://github.com/Lolasont/Piscicultura-IoT-ES3/releases) (publicar el APK instalable antes de cerrar la entrega).

**Orden de arranque:** alimentar ESP32 → esperar Wi-Fi, NTP y MQTT → abrir Android → configurar host `broker.hivemq.com`, puerto `8883`, TLS, namespace y misma clave HMAC → guardar y reconectar → comprobar telemetría firmada y controles. Usuario y contraseña del broker vacíos.

## 11. Qué no funcionó y qué mejoraríamos

- El DHT11 inicialmente no entregaba lecturas válidas; se revisaron conexiones y se utilizó GPIO 14. Actualmente el equipo reporta funcionamiento correcto.
- LittleFS presentó errores de montaje; se inicializó y luego recuperó registros persistentes.
- NTP inicialmente no entregaba hora; se incorporaron servidores alternativos y se confirmó timestamp válido.
- La conexión TLS del ESP32 falló con X509 -9984; se empleó `setInsecure()` para recuperar comunicación. Falta validar correctamente la identidad del servidor.
- Android presentó errores MQTT durante la integración; posteriormente el equipo confirmó comunicación firmada funcional.
- El historial mantenía el scroll anclado y ocultaba nuevas lecturas. Se corrigió el comportamiento del RecyclerView y Google AI Studio reportó una prueba automatizada específica aprobada.
- El DHT11 mide aire, no agua; el potenciómetro y LED representan turbidez y aireación. Los límites son demostrativos, no parámetros validados para una especie acuícola.
- El broker público no garantiza privacidad ni disponibilidad; existe capacidad finita de almacenamiento y riesgo de pérdidas en RAM. Una conexión simultánea de varios controladores puede producir conflictos de contador. Para uso real se requerirían sensores acuáticos, control seguro, broker con permisos y validación TLS completa.

### Evidencias y demostración

Las evidencias se guardan en `docs/evidencias/`. Consultar [índice de evidencias y pruebas](docs/evidencias/INDICE.md). Las capturas de errores sirven para documentar el proceso, no para acreditar una prueba exitosa. Registrar los resultados reales de los comandos inválidos, límites, desconexión, recuperación, hora de lectura y los dos controles de seguridad.
