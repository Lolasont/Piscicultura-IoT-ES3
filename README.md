# Piscicultura IoT — Evaluación Sumativa 3 (TI3042)

Aplicación Android para monitorear y controlar un prototipo físico de piscicultura a pequeña escala mediante ESP32 y MQTT.

## 1. Datos del proyecto

| Dato | Descripción |
|---|---|
| Asignatura | TI3042 — Aplicaciones Móviles para IoT |
| Integrantes | Martín Riffo Fuentes y Felipe Ruiz Valdebenito |
| Sección | D-FB50-N4-P13-C1(E-F) |
| Problema | La supervisión manual de un estanque dificulta detectar cambios ambientales y mantener una alimentación regular. |
| Solución | Monitoreo remoto, alertas, alimentación automática y manual, control de aireación e historial local. |
| Microcontrolador | ESP32 Dev Module. |
| Sensores | DHT11 de temperatura ambiental y potenciómetro como simulador de turbidez. |
| Actuadores | Servomotor SG90 como alimentador y LED integrado como representación del aireador. |
| Comunicación | Wi-Fi de 2,4 GHz y MQTT sobre TLS, utilizando el broker público HiveMQ. |

### Reparto de tareas

| Integrante | Responsabilidades |
|---|---|
| Martín Riffo Fuentes | Desarrollo de la aplicación Android e integración de sus funcionalidades de monitoreo, control y comunicación con el ESP32. |
| Felipe Ruiz Valdebenito | Montaje físico del ESP32, conexión de sensores y actuadores. |

El proyecto continúa el trabajo realizado en la ES2 ([repositorio original](https://github.com/Lolasont/Piscicultura-a-peque-a-escala)). Para la ES3 se integra el ESP32 físico, se elimina Firebase, el inicio de sesión y el modo de simulación mediante otro teléfono, y se incorporan mecanismos de persistencia, reconexión y autenticación de mensajes.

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

El esquema representa las conexiones lógicas y no la posición física de los pines.

Todo el prototipo se alimenta mediante la conexión USB del ESP32. El servomotor recibe 5 V nominales desde el pin VIN y comparte GND con la placa. No se alimenta desde GPIO ni desde 3V3.

El DHT11 mide temperatura ambiental y no se encuentra sumergido en agua.

## 3. Protocolo de comunicación

**Broker:** `broker.hivemq.com:8883` (MQTT sobre TLS).

**Cliente web de diagnóstico:** [HiveMQ WebSocket Client](https://www.hivemq.com/demos/websocket-client/), puerto 8884 con SSL.

**Namespace:** `inacap/ti3042/piscicultura_riffo_ruiz`.

MQTT delimita cada mensaje. Los mensajes de aplicación contienen un JSON exterior con dos campos: `payload` (cadena JSON interior exacta) y `mac` (firma HMAC-SHA256 hexadecimal).

La firma se calcula sobre el tópico completo, un salto LF y el texto interior UTF-8, utilizando una clave compartida de 64 caracteres hexadecimales ASCII. La clave no se transmite mediante MQTT.

El firmware limita el mensaje exterior a 1400 bytes y el contenido interior de órdenes y confirmaciones a 512 bytes. El buffer MQTT es de 2048 bytes.

Se verifica la estructura, la firma y los parámetros antes de ejecutar órdenes. Las tramas exteriores corruptas o con firma inválida se descartan sin accionar dispositivos ni eliminar registros. Los errores de comandos autenticados reciben ERR cuando corresponde.

| Tópico relativo | Dirección | Contenido |
|---|---|---|
| `/telemetria` | ESP32 → Android | Temperatura, turbidez, estado de actuadores, intervalo, identificador, secuencia, hora, uptime, sesión y marca histórica. Firmado. |
| `/comandos` | Android → ESP32 | Orden, UUID, sesión de arranque, contador temporal y valor si corresponde. Firmado, sin retain. |
| `/respuestas` | ESP32 → Android | UUID, tipo ACK/ERR, código, sesión, timestamp y uptime. Firmado. |
| `/sync/ack` | Android → ESP32 | `reading_id` y `seq` después del guardado en Room. Firmado, QoS 1, sin retain. |
| `/estado` | ESP32 → Android | `online` / `offline` retenido (LWT). Orientativo, sin firma. |

### Órdenes

| Comando | Parámetro | Validación | Respuesta |
|---|---|---|---|
| `FEED` | Sin valor | Solo si el aireador está apagado y el servo no está activo. | ACK OK o ERR FEED_BLOCKED |
| `AIREADOR` | Booleano `valor` | `true` fuerza encendido; `false` devuelve a automático si las condiciones lo permiten. | ACK OK o ERR SAFETY_BLOCK / INVALID_VALUE |
| `SET_INTERVAL` | Entero `valor` en segundos | Entre 5 y 300 segundos inclusive. Guarda cambios mediante Preferences. | ACK OK o ERR OUT_OF_RANGE / INVALID_VALUE / STORAGE_ERROR |

Ejemplo ilustrativo del JSON interior:

```json
{
  "id": "test-01",
  "cmd": "SET_INTERVAL",
  "valor": 30,
  "boot_session": "SESION_ACTUAL",
  "counter": 1796062597000
}
```

La sesión y el contador deben obtenerse en tiempo real y el mensaje debe firmarse antes de transmitirse.

Otros errores contemplados:

- `INVALID_LENGTH`
- `INVALID_JSON`
- `INVALID_FIELDS`
- `INVALID_ID`
- `INVALID_SESSION`
- `REPLAY_OR_EXPIRED`
- `UNKNOWN_CMD`

El ID tiene un máximo de 48 caracteres. El contador debe ser creciente para la sesión y estar dentro de una ventana de ±60 segundos respecto del reloj del ESP32.

### Parámetros de funcionamiento

| Parámetro | Valor |
|---|---|
| Frecuencia de telemetría | Cada 3 segundos. |
| Temperatura ambiental demostrativa | Entre 18 y 26 °C. |
| Turbidez simulada | Entre 0 y 100 %. |
| Umbral de alerta de turbidez | Superior al 60 %. |
| Apertura del servomotor | 90° durante 500 ms, con retorno a 0°. |
| Intervalo inicial de alimentación | 15 segundos. |
| Intervalo configurable | Entre 5 y 300 segundos. |

La telemetría incluye `timestamp_ms` en UTC cuando NTP está disponible y `null` cuando no existe una hora sincronizada. Android conserva las marcas temporales originales y presenta los registros mediante el historial.

### Cliente web HiveMQ

Abrir [HiveMQ WebSocket Client](https://www.hivemq.com/demos/websocket-client/).

| Campo | Valor |
|---|---|
| Host | `broker.hivemq.com` |
| Port | `8884` |
| ClientID | Automático y único. |
| Username / Password | Vacíos. |
| Keep Alive | 60 |
| SSL / Clean Session | Activados. |
| Last-Will Topic / Message | Vacíos. |
| Last-Will Retain | Desactivado. |

Pulsar **Connect**. En Subscriptions, agregar el siguiente tópico con QoS 0:

```text
inacap/ti3042/piscicultura_riffo_ruiz/#
```

No se necesita la clave HMAC para observar los mensajes. La firma transmitida no corresponde a la clave secreta.

Para probar el rechazo de autenticación, publicar en:

```text
inacap/ti3042/piscicultura_riffo_ruiz/comandos
```

Utilizar QoS 0, Retain desactivado y el siguiente mensaje sin firma:

```json
{"id":"prueba-01","cmd":"FEED"}
```

El monitor serial debe mostrar:

```text
[SEC] Mensaje sin firma valida descartado
```

El carácter `#` se utiliza solamente en suscripciones.

Para comprobar específicamente los errores `UNKNOWN_CMD` y `OUT_OF_RANGE`, se deben utilizar órdenes firmadas con la sesión y el contador actuales. Los mensajes sin firma son rechazados antes de alcanzar esas validaciones.

## 4. Seguridad

| Control | Implementación | Comprobación |
|---|---|---|
| Cifrado de transporte TLS | Firmware con `WiFiClientSecure`; Android mediante conexión `ssl://` al puerto 8883. | Conexión y transmisión de telemetría comprobadas durante las pruebas físicas. |
| Autenticación e integridad HMAC-SHA256 | Firmware: `makeMac`, `publishSigned`, `verifyEnvelope`, `mensaje`. Android: `HmacCrypto.kt`, `HmacKeyStore.kt` y lógica MQTT. | Comunicación firmada funcional y rechazo de mensajes sin autenticación válida. |
| Prevención de repetición de órdenes | Sesión de arranque y contador creciente con ventana temporal de ±60 segundos. | Validaciones incorporadas en el firmware. |
| Protección de secretos | `secrets.h` local excluido de Git. Clave configurada en Android y protegida mediante Android Keystore cuando está disponible. | Configuración local de credenciales sin necesidad de incorporarlas al código público. |

La evidencia de rechazo de mensajes sin autenticación válida se encuentra en [10-rechazo-hmac.png](docs/evidencias/10-rechazo-hmac.png).

### Limitación de TLS

Durante las pruebas del ESP32 se produjo el error X509 -9984. Para recuperar el funcionamiento se utilizó `net.setInsecure()`, que conserva el cifrado del transporte, pero desactiva la autenticación del servidor.

Android mantiene la validación de certificados y hostname.

No se afirma que el certificado del servidor sea validado por el ESP32. Esta configuración permite la demostración académica del prototipo, pero debe corregirse antes de considerar una implementación en producción.

### Riesgos sin controles de seguridad

Un tercero podría intentar enviar órdenes, alterar datos o falsificar confirmaciones de almacenamiento.

HMAC permite rechazar mensajes alterados o enviados sin una clave válida. Sin embargo, no oculta los datos frente a otros clientes del broker público.

El tópico de estado sin firma puede falsificarse, por lo que la telemetría autenticada constituye la referencia para habilitar los controles remotos.

### Protección de credenciales

- Generar una clave HMAC aleatoria propia.
- Utilizar la misma clave en ESP32 y Android.
- Mantener las credenciales Wi-Fi y HMAC fuera del repositorio.
- Utilizar `secrets.example.h` únicamente como plantilla.
- No incluir claves reales en capturas, documentación ni APK.
- Mantener los archivos de firma privados fuera del repositorio.

El broker público utilizado no requiere nombre de usuario ni contraseña.

El enfoque se relaciona con los principios de confidencialidad, integridad y reducción de exposición de ISO 27000, sin afirmar certificación ni cumplimiento integral de la norma.

## 5. Datos personales

La aplicación no solicita cuentas, nombres, correo electrónico, ubicación ni información personal de operarios. Tampoco utiliza Firebase ni autenticación de usuarios.

| Dato | Viaja por MQTT | Almacenamiento y protección |
|---|---|---|
| Temperatura, turbidez y actuadores | Sí | LittleFS y Room. HMAC y TLS con la limitación indicada. Datos visibles para otros clientes del broker público. |
| Identificador de dispositivo y hora | Sí | Historial técnico. Puede permitir correlacionar un dispositivo o actividad, aunque no se asocia a una cuenta. |
| Clave HMAC | No | `secrets.h` local y Android Keystore, o memoria de sesión si no está disponible. |
| Credenciales Wi-Fi | No | Configuración local del ESP32. |

El broker y la red pueden procesar metadatos de conexión, como direcciones IP. No se transmiten datos personales de usuarios de forma intencional.

## 6. Reconexión y plan de contingencia

Android reintenta automáticamente la conexión con tiempos de espera de 1, 2, 4, 8, 16 y 30 segundos, reiniciando la espera cuando recupera la conexión.

El firmware aplica una espera creciente con un máximo de 30 segundos y una espera inicial Wi-Fi de 15 segundos.

La interfaz diferencia la conexión al broker de la disponibilidad del ESP32 y conserva la última lectura disponible.

| Falla | Detección y respuesta | Recuperación |
|---|---|---|
| Pérdida de Wi-Fi o MQTT | Aviso en Android y controles remotos deshabilitados sin datos actuales válidos. ESP32 mantiene el control autónomo, guarda lecturas y retorna el aireador a AUTO al detectar la pérdida de conexión. | Reconexión automática y envío de registros pendientes. |
| ESP32 apagado o reiniciado | Ausencia de telemetría reciente y estado LWT orientativo. | Reinicio con servo cerrado, recuperación de cola e intervalo guardado, nueva sesión y reconexión. |
| Aplicación cerrada | No llegan confirmaciones de Room y el ESP32 conserva lecturas pendientes. | Reabrir la aplicación y sincronizar los registros sin duplicarlos. |
| Sensor DHT11 inválido | Temperatura `null` y aviso de sensor no disponible. | Control basado en turbidez hasta recuperar una lectura válida. |
| Turbidez alta o temperatura fuera de rango | Aireador automático encendido y alimentador bloqueado. | Retorno al estado permitido al normalizarse las condiciones. |
| Falla de NTP o TLS | Se conserva la operación local. El firmware espera una hora válida para conectarse. | Reintento de conexión y revisión de red o certificados. |
| Flash llena | Se conservan registros anteriores. Las nuevas lecturas pueden perderse si no se pueden enviar. | Liberación de registros mediante ACK válido tras la reconexión. |

### Estado seguro demostrativo

El servomotor permanece cerrado y se inhibe la alimentación cuando el aireador está activo. El ESP32 mantiene el control autónomo ante la pérdida de conexión.

El firmware incorpora un watchdog como mecanismo adicional de recuperación. No se dispone de una evidencia individualizada que permita acreditar un reinicio provocado específicamente por el watchdog.

## 7. Almacenamiento temporal sin conexión

### Android

Room/SQLite conserva las lecturas utilizando `reading_id` como identificador único.

Los datos recibidos se procesan en lotes, se almacenan antes de emitir un ACK firmado y se reconfirman los registros duplicados que ya están almacenados.

El historial observa los cambios de Room y actualiza la lista y los contadores en tiempo real. Permite consultar registros sin conexión y conserva la posición de desplazamiento cuando el usuario revisa lecturas antiguas.

La sincronización implementada corresponde a ESP32 → Android/Room.

De acuerdo con las indicaciones del docente, no se requiere Firebase para este proyecto. La implementación actual utiliza almacenamiento local mediante Room y no incorpora un segundo destino externo de sincronización.

### ESP32

| Dato | Valor |
|---|---|
| Mecanismo | LittleFS para lecturas y Preferences/NVS para el intervalo de alimentación. |
| Tamaño de lectura | JSON variable, máximo 511 bytes antes del sobre HMAC. |
| Espacio físico asignado | Depende del esquema de particiones de la placa. Consultable mediante `LittleFS.totalBytes()` y `LittleFS.usedBytes()` en el monitor serial. |
| Capacidad lógica | 256 lecturas, con un máximo de 130.816 bytes de contenido (127,75 KiB), sin contar metadatos. |
| Duración teórica | 12 minutos y 48 segundos a una lectura cada 3 segundos, sin órdenes adicionales. |
| Cola llena | Conserva registros anteriores. Si no hay espacio ni envío posible, descarta nuevas lecturas y contabiliza pérdidas. |
| Reducción de desgaste | Online conserva hasta 8 lecturas temporalmente en RAM esperando ACK. Si no llega en aproximadamente 6 segundos, intenta persistir. Offline guarda directamente en flash. Utiliza archivo temporal y renombrado. |
| Vaciado de registros | Publicación de pendientes separada por 500 ms y reintentos de 15 segundos. Elimina registros únicamente tras recibir un ACK firmado que coincide con `reading_id` y `seq`. |

La capacidad lógica de almacenamiento está definida en el firmware. La capacidad física efectiva depende del esquema de particiones y del espacio ocupado por el sistema de archivos.

### Resultados de almacenamiento

Durante las pruebas se observó:

- Recuperación de 162 registros almacenados al iniciar el ESP32.
- Acumulación de lecturas durante una desconexión Wi-Fi.
- Reconexión automática al recuperar la conectividad.
- Envío de registros pendientes.
- Recepción de confirmaciones ACK.
- Vaciado de la cola de almacenamiento hasta cero registros pendientes.
- Actualización del historial de Android.

Las evidencias se encuentran disponibles en el [índice de evidencias](docs/evidencias/INDICE.md).

Con `STRICT_PERSISTENCE=false`, una pérdida abrupta de energía puede ocasionar la pérdida de lecturas que todavía se encuentren en RAM. Tampoco se garantiza pérdida cero cuando la cola está completamente llena.

La versión entregada establece `FORMAT_IF_MOUNT_FAILED=false` para evitar borrados accidentales. Si la memoria se encuentra sin inicializar, se debe autorizar el formateo solamente cuando no existan registros que preservar y volver a desactivarlo posteriormente.

## 8. Consumo energético

Todo el prototipo se alimenta mediante USB del ESP32. El servomotor recibe 5 V nominales desde el pin VIN de la placa y comparte GND.

No se utiliza batería, por lo que no corresponde calcular una autonomía real.

El siguiente cálculo corresponde a una estimación teórica basada en fichas técnicas y supuestos de funcionamiento. No representa una medición física del consumo.

| Componente y estado | Tensión | Corriente de referencia | Tiempo supuesto | Corriente promedio |
|---|---:|---:|---:|---:|
| ESP32 Wi-Fi RX | 3,3 V | 100 mA [1] | 90 % | 90 mA |
| ESP32 Wi-Fi TX 802.11b | 3,3 V | 240 mA [1] | 10 % | 24 mA |
| DHT11 medición | 3,3 V | 1,5 mA [2] | 100 % | 1,5 mA |
| Potenciómetro (supuesto 10 kΩ) | 3,3 V | 0,33 mA | 100 % | 0,33 mA |
| LED (supuesto R=330 Ω, Vf=2 V) | 3,3 V | 3,94 mA | 50 % | 1,97 mA |
| Servo SG90 en movimiento sin carga | 5 V | 140 mA [3] | 6,67 % | 9,33 mA |
| Servo SG90 detenido | 5 V | 5 mA [3] | 93,33 % | 4,67 mA |

### Cálculo de potencia

Riel de 3,3 V:

```text
Corriente promedio: 117,8 mA
Potencia = 3,3 × 0,1178
Potencia = 0,389 W
```

Riel de 5 V:

```text
Corriente promedio: 14 mA
Potencia = 5 × 0,014
Potencia = 0,070 W
```

Potencia total estimada:

```text
P = 0,389 + 0,070
P = 0,459 W
```

**Potencia promedio estimada: 0,459 W.**

Este valor equivale idealmente a unos 92 mA a 5 V, sin considerar pérdidas del regulador, otros consumos de la placa ni carga mecánica.

No se deben sumar directamente corrientes correspondientes a tensiones diferentes.

### Consideraciones

La resistencia real del potenciómetro no fue identificada, por lo que se utiliza un valor referencial de 10 kΩ para el cálculo.

La ficha del servomotor consultada corresponde a una variante SG90 digital a 4,8 V y se utiliza como referencia aproximada, no como identificación exacta del componente instalado.

Los picos de corriente bajo carga pueden ser considerablemente superiores. La estimación no permite dimensionar por sí sola la fuente USB ni la capacidad de corriente del pin VIN.

En caso de producirse reinicios por picos de consumo del servomotor, una mejora futura sería utilizar una fuente externa de 5 V adecuada con GND común. Esta fuente no forma parte del montaje actual.

### Decisiones de ahorro energético

- Muestreo del DHT11 y transmisión periódica cada 3 segundos.
- Reconexión mediante backoff exponencial.
- Almacenamiento temporal en RAM cuando existe confirmación de recepción.
- Procesamiento de lecturas por lotes en Android.
- Reducción de operaciones repetitivas mediante tiempos de espera.

No se utiliza deep sleep porque el controlador necesita monitorear continuamente los sensores y permanecer disponible para recibir órdenes.

En Android, la conexión MQTT, la pantalla y las operaciones de almacenamiento generan consumo energético. El procesamiento por lotes y los tiempos de espera reducen trabajo repetitivo.

Para consultar el análisis complementario, revisar [ENERGIA.md](docs/ENERGIA.md).

### Referencias técnicas

1. [Espressif Systems — ESP32 Series Datasheet, sección 5.4, consumo RF](https://documentation.espressif.com/esp32_datasheet_en.html).
2. [Aosong — DHT11 Datasheet, sección 7, características eléctricas](https://www.electronicoscaldas.com/datasheet/DHT11_Aosong.pdf).
3. [SunFounder — Ficha técnica SF0180 SG90, corriente de movimiento y reposo](https://www.sunfounder.com/products/sf0180-servo-motor).

## 9. Compatibilidad

### Configuración de Android

| Parámetro | Valor |
|---|---|
| minSdk | 26 (Android 8.0). |
| targetSdk | 34 (Android 14). |
| compileSdk | 36, minor API 1. |
| ABIs declaradas | armeabi-v7a, arm64-v8a, x86, x86_64. |
| Lenguaje | Kotlin. |
| Base de datos local | Room/SQLite. |
| Formato de distribución | APK. |

### Dispositivos utilizados

| Dispositivo | Arquitectura del procesador | Pruebas |
|---|---|---|
| Samsung Galaxy A52 | ARM de 64 bits | Dispositivo utilizado durante las pruebas de la aplicación. |
| Samsung Galaxy A55 5G | ARM de 64 bits | Segundo dispositivo utilizado durante las pruebas de la aplicación. |

Se utilizaron dos dispositivos físicos Android para realizar pruebas del prototipo.

Las versiones exactas del sistema operativo instaladas en los equipos no fueron registradas. Las arquitecturas declaradas por el proyecto tampoco equivalen a pruebas físicas en las cuatro ABIs.

### Pruebas automatizadas

Durante el desarrollo, Google AI Studio informó un total de 31 pruebas unitarias y Robolectric aprobadas.

Las pruebas abarcan aspectos como:

- Protocolo MQTT.
- Autenticación y seguridad HMAC.
- Persistencia de telemetría.
- Prevención de registros duplicados.
- Actualización del historial en tiempo real.
- Validaciones de mensajes.

El resultado corresponde al reporte de la herramienta utilizada durante el desarrollo. Los informes originales de ejecución no se adjuntan al repositorio.

Adicionalmente, se realizó una compilación local exitosa del APK mediante Android Studio, después de corregir la configuración de firma debug.

## 10. Cómo compilar y ejecutar

### Firmware ESP32

1. Abrir Arduino IDE.
2. Abrir el archivo:

```text
firmware/piscicultura_esp32/piscicultura_esp32.ino
```

3. Seleccionar la placa `ESP32 Dev Module`.
4. Seleccionar el puerto correspondiente al ESP32.
5. Instalar las bibliotecas necesarias:

- PubSubClient.
- ArduinoJson 7.
- ESP32Servo.
- DHT sensor library.
- Adafruit Unified Sensor.

WiFi, WiFiClientSecure, Preferences, LittleFS y mbedTLS pertenecen al entorno ESP32.

6. Copiar `secrets.example.h` a un archivo llamado `secrets.h` y completar localmente:

- SSID de la red Wi-Fi.
- Contraseña de la red Wi-Fi.
- Clave HMAC compartida.

La clave HMAC puede generarse mediante:

```bash
python firmware/generar_clave.py
```

Mantener `root_ca.h` junto al sketch. La versión actual utiliza `setInsecure()` y no valida el certificado del servidor en el ESP32.

7. Compilar y cargar el firmware.
8. Abrir el monitor serial a 115200 baudios.
9. Verificar conexión Wi-Fi, sincronización NTP y conexión MQTT.

Mantener el esquema de particiones y evitar borrar la flash durante las pruebas de persistencia.

### Aplicación Android

Abrir el proyecto en Android Studio con el SDK correspondiente y utilizar el JDK integrado compatible con Gradle y AGP.

El proyecto incluye Gradle Wrapper.

Para ejecutar las pruebas unitarias:

```bash
./gradlew :app:testDebugUnitTest
```

Para generar el APK:

```bash
./gradlew :app:assembleDebug
```

En Windows:

```powershell
.\gradlew.bat :app:testDebugUnitTest
.\gradlew.bat :app:assembleDebug
```

También es posible generar el APK directamente desde Android Studio:

```text
Build
└── Generate App Bundles or APKs
    └── Generate APKs
```

La configuración utiliza la firma debug estándar de Android Studio y no requiere incorporar un archivo `debug.keystore` personalizado al repositorio.

El APK generado se encuentra en:

```text
app/build/outputs/apk/debug/app-debug.apk
```

### Descarga del APK

Nombre del archivo de distribución:

```text
Piscicultura-IoT-ES3-v1.0.0.apk
```

El apartado de distribución del proyecto corresponde a:

[GitHub Releases — Piscicultura IoT ES3](https://github.com/Lolasont/Piscicultura-IoT-ES3/releases)

### Configuración de la aplicación

| Campo | Valor |
|---|---|
| Host | `broker.hivemq.com` |
| Puerto | `8883` |
| TLS | Activado. |
| Namespace | `inacap/ti3042/piscicultura_riffo_ruiz` |
| Usuario MQTT | Vacío. |
| Contraseña MQTT | Vacía. |
| Clave HMAC | La misma configurada localmente en el ESP32. |

### Orden de arranque

1. Alimentar el ESP32 mediante USB.
2. Esperar la conexión Wi-Fi, NTP y MQTT.
3. Abrir la aplicación Android.
4. Ingresar los parámetros MQTT y la clave HMAC.
5. Guardar la configuración y establecer la conexión.
6. Comprobar la recepción de telemetría.
7. Probar los controles del servomotor y aireador.
8. Revisar el historial de lecturas.

## 11. Qué no funcionó y qué mejoraríamos

### Problemas encontrados y soluciones

| Problema | Solución aplicada |
|---|---|
| DHT11 no entregaba lecturas válidas. | Revisión de conexiones y utilización del GPIO 14. |
| Errores de montaje de LittleFS. | Inicialización del sistema de archivos y comprobación posterior de persistencia. |
| NTP inicialmente no entregaba una hora válida. | Incorporación de servidores NTP alternativos y comprobación de timestamps. |
| Error X509 -9984 durante la conexión TLS del ESP32. | Utilización de `setInsecure()` para recuperar la comunicación, manteniendo documentada su limitación de seguridad. |
| Problemas de conexión MQTT en Android. | Correcciones en la integración y comprobación de comunicación firmada. |
| El historial mantenía el desplazamiento anclado y ocultaba nuevas lecturas. | Corrección del comportamiento de RecyclerView y actualización en tiempo real. |
| Error de compilación por ausencia de `debug.keystore`. | Sustitución de la configuración personalizada por la firma debug estándar de Android Studio. |

### Pruebas funcionales

Durante el desarrollo y la integración se realizaron pruebas de monitoreo, control de actuadores, validación de mensajes, desconexión, reconexión y recuperación de registros.

| Prueba | Resultado o estado |
|---|---|
| Recepción periódica de telemetría. | Funcionamiento comprobado. |
| Lectura del sensor DHT11. | Funcionamiento comprobado tras corregir las conexiones. |
| Variación de turbidez mediante potenciómetro. | Funcionamiento comprobado. |
| Activación automática del aireador simulado. | Funcionamiento comprobado. |
| Control del servomotor desde Android. | Funcionamiento comprobado. |
| Transmisión de mensajes autenticados con HMAC. | Funcionamiento comprobado. |
| Rechazo de mensajes sin firma válida. | Comprobado mediante el monitor serial. |
| Validación de mensajes JSON incorrectos. | Pruebas realizadas durante la integración. |
| Comandos inexistentes y valores fuera de rango. | Pruebas reportadas por el equipo; no se dispone de capturas individualizadas de cada respuesta autenticada. |
| Desconexión y recuperación de Wi-Fi. | Funcionamiento comprobado. |
| Almacenamiento de lecturas sin conexión. | Funcionamiento comprobado. |
| Recuperación de registros persistentes. | Funcionamiento comprobado. |
| Sincronización y vaciado de registros pendientes. | Funcionamiento comprobado. |
| Actualización del historial en tiempo real. | Funcionamiento comprobado. |
| Visualización de fecha y hora de lecturas. | Funcionamiento comprobado tras resolver los problemas NTP. |
| Reinicio intencional mediante watchdog. | Mecanismo incorporado; sin evidencia individualizada. |
| Compilación local del APK. | Exitosa. |

### Limitaciones del prototipo

- El DHT11 mide temperatura ambiental y no temperatura del agua.
- El potenciómetro representa un sensor de turbidez.
- El LED integrado representa un aireador.
- Los límites de temperatura y turbidez son demostrativos y no corresponden a parámetros validados para una especie acuícola.
- El broker MQTT público no garantiza privacidad ni disponibilidad permanente.
- El ESP32 no valida actualmente la identidad del servidor TLS.
- La capacidad de almacenamiento es finita y existe riesgo de pérdida de lecturas que permanezcan temporalmente en RAM.
- Una conexión simultánea de varios controladores puede producir conflictos de contador.
- El consumo energético corresponde a una estimación teórica.

### Mejoras futuras

Para una implementación en un entorno acuícola real, se considera:

- Incorporar sensores adecuados para medir temperatura y turbidez del agua.
- Sustituir el LED por un sistema de aireación real con una etapa de control apropiada.
- Incorporar un sistema de alimentación con capacidad mecánica adecuada.
- Validar completamente los certificados TLS en el ESP32.
- Utilizar un broker MQTT privado con autenticación y permisos.
- Dimensionar una alimentación eléctrica apropiada para los actuadores.
- Realizar mediciones físicas de consumo energético.
- Ampliar el almacenamiento persistente y fortalecer la recuperación ante cortes abruptos de energía.

### Evidencias y demostración

Las evidencias del proceso de desarrollo, integración y funcionamiento se encuentran en:

[docs/evidencias/](docs/evidencias/)

Consultar el [índice de evidencias y pruebas](docs/evidencias/INDICE.md) para revisar las capturas correspondientes a:

- Configuración del broker MQTT.
- Configuración y diagnóstico de Android.
- Transmisión de telemetría firmada.
- Alertas y confirmaciones ACK.
- Pruebas de mensajes inválidos.
- Rechazo de autenticación HMAC.
- Desconexión Wi-Fi.
- Almacenamiento sin conexión.
- Recuperación y sincronización de registros.
- Problemas técnicos encontrados durante la integración.

Las capturas de errores documentan el proceso de diagnóstico y resolución de problemas, y no constituyen por sí solas evidencia de una prueba exitosa.

---

**Proyecto desarrollado para la Evaluación Sumativa 3 de Aplicaciones Móviles para IoT — INACAP.**

**Integrantes:** Martín Riffo Fuentes y Felipe Ruiz Valdebenito.

**Año:** 2026.