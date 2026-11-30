#include <WiFi.h>
#include <WiFiClientSecure.h>
#include <Preferences.h>
#include <ctype.h>
#include <mbedtls/md.h>
#include "root_ca.h"
#include <PubSubClient.h>
#include <ArduinoJson.h>
#include <ESP32Servo.h>
#include <LittleFS.h>
#include <DHT.h>
#include <time.h>
#include <esp_system.h>
#include <esp_task_wdt.h>
#include <esp_idf_version.h>
#include <algorithm>
#include "secrets.h"

// ==================================================
// CONFIGURACION GENERAL
// ==================================================

constexpr bool FORMAT_IF_MOUNT_FAILED = false;

constexpr int PIN_POT = 34;
constexpr int PIN_LED = 2;
constexpr int PIN_SERVO = 15;
constexpr int PIN_DHT = 14;

#define DHT_TYPE DHT11

constexpr float TEMP_MIN = 18.0;
constexpr float TEMP_MAX = 26.0;

constexpr uint32_t SAMPLE_MS = 200;
constexpr uint32_t DHT_SAMPLE_MS = 3000;
constexpr uint32_t TELEMETRY_MS = 3000;
constexpr uint32_t SERVO_MS = 500;

constexpr size_t MAX_COMMAND = 512;
constexpr uint32_t MAX_PENDING = 256;
constexpr uint32_t SEND_GAP_MS = 500;
// true: persistir incluso online; false: reducir desgaste (RAM hasta ACK).
constexpr bool STRICT_PERSISTENCE = false;
constexpr uint32_t RAM_ACK_MS = 6000;
constexpr size_t RECORD_BUFFER = 512;
constexpr size_t RAM_SLOTS = 8;
// Activar solo para una prueba controlada y volver a false.
constexpr bool TEST_WATCHDOG = false;
constexpr uint32_t RETRY_MS = 15000;

// ==================================================
// CONFIGURACION MQTT
// ==================================================

const char* MQTT_HOST = "broker.hivemq.com";
const int MQTT_PORT = 8883;
constexpr size_t MAX_WIRE = 1400;

const char* TOP_CMD = MQTT_NAMESPACE "/comandos";
const char* TOP_TEL = MQTT_NAMESPACE "/telemetria";
const char* TOP_REPLY = MQTT_NAMESPACE "/respuestas";
const char* TOP_STATUS = MQTT_NAMESPACE "/estado";
const char* TOP_SYNC = MQTT_NAMESPACE "/sync/ack";

WiFiClientSecure net;
Preferences preferences;
bool preferencesReady = false;
bool brokerConfigured = false;
bool immediateTelemetry = false;
PubSubClient mqtt(net);

Servo feeder;
DHT dht(PIN_DHT, DHT_TYPE);

char clientId[40];
uint32_t bootNonce = 0;
char bootSession[17];
uint64_t lastCommandCounter = 0;

// HMAC de topic + LF + JSON interior exacto (UTF-8). Clave ASCII local.
bool makeMac(const char* topic, const char* body, char out[65]) {
  const mbedtls_md_info_t* info = mbedtls_md_info_from_type(MBEDTLS_MD_SHA256);
  if (!info) return false;
  mbedtls_md_context_t ctx;
  mbedtls_md_init(&ctx);
  unsigned char digest[32];
  int rc = mbedtls_md_setup(&ctx, info, 1);
  if (!rc) rc = mbedtls_md_hmac_starts(&ctx, (const unsigned char*)HMAC_KEY, strlen(HMAC_KEY));
  if (!rc) rc = mbedtls_md_hmac_update(&ctx, (const unsigned char*)topic, strlen(topic));
  if (!rc) rc = mbedtls_md_hmac_update(&ctx, (const unsigned char*)"\n", 1);
  if (!rc) rc = mbedtls_md_hmac_update(&ctx, (const unsigned char*)body, strlen(body));
  if (!rc) rc = mbedtls_md_hmac_finish(&ctx, digest);
  mbedtls_md_free(&ctx);
  if (rc) return false;
  for (size_t i=0; i<32; ++i) snprintf(out+2*i, 3, "%02x", digest[i]);
  return true;
}

bool publishSigned(const char* topic, const char* body) {
  char mac[65];
  if (!makeMac(topic, body, mac)) return false;
  JsonDocument envelope;
  envelope["payload"] = body;
  envelope["mac"] = mac;
  char wire[MAX_WIRE+1];
  if (measureJson(envelope) > MAX_WIRE) return false;
  size_t n = serializeJson(envelope, wire, sizeof(wire));
  return mqtt.publish(topic, (const uint8_t*)wire, n, false);
}

bool verifyEnvelope(const char* topic, const byte* raw, size_t len, String& body) {
  if (!len || len > MAX_WIRE) return false;
  JsonDocument env;
  if (deserializeJson(env, raw, len) || !env.is<JsonObject>() || env.size()!=2 ||
      !env["payload"].is<const char*>() || !env["mac"].is<const char*>()) return false;
  JsonString payload = env["payload"].as<JsonString>();
  JsonString received = env["mac"].as<JsonString>();
  if (payload.size() == 0 || payload.size() > MAX_COMMAND || received.size()!=64 ||
      strlen(payload.c_str()) != payload.size() || strlen(received.c_str()) != 64) return false;
  char expected[65];
  if (!makeMac(topic, payload.c_str(), expected)) return false;
  unsigned char diff=0;
  for (size_t i=0; i<64; ++i) diff |= expected[i] ^ received.c_str()[i];
  if (diff) return false;
  body = payload.c_str();
  return true;
}

// ==================================================
// VARIABLES DEL SISTEMA
// ==================================================

float turbidez = 0;
float limite = 60;
float temperatura = NAN;

bool temperaturaDisponible = false;

bool aireador = false;
bool alimentando = false;
bool manualOn = false;

uint32_t intervalo = 15000;
uint32_t ultimoAlimento = 0;
uint32_t inicioServo = 0;

uint32_t ultimoMuestreo = 0;
uint32_t ultimoDHT = 0;
uint32_t ultimaTelemetria = 0;

// ==================================================
// RECONEXION
// ==================================================

uint32_t intentoWifi = 0;
uint32_t intentoMqtt = 0;

uint32_t esperaWifi = 1000;
uint32_t esperaMqtt = 1000;

bool wifiPrev = false;
bool mqttPrev = false;

// ==================================================
// WATCHDOG
// ==================================================

bool watchdogActivo = false;

void iniciarWatchdog() {

  esp_err_t resultado;

#if ESP_IDF_VERSION_MAJOR >= 5

  esp_task_wdt_config_t config = {};

  config.timeout_ms = 30000;
  config.idle_core_mask = 0;
  config.trigger_panic = true;

  resultado = esp_task_wdt_init(&config);

  if (resultado == ESP_ERR_INVALID_STATE) {
    resultado = esp_task_wdt_reconfigure(&config);
  }

#else

  resultado = esp_task_wdt_init(30, true);
  // En IDF 4 el watchdog puede estar inicializado por el core.
  if (resultado == ESP_ERR_INVALID_STATE) resultado = ESP_OK;

#endif

  if (
    resultado != ESP_OK &&
    esp_task_wdt_status(NULL) != ESP_OK
  ) {
    Serial.printf("[WDT] Error: %d\n", resultado);
    return;
  }

  if (esp_task_wdt_status(NULL) != ESP_OK) {
    resultado = esp_task_wdt_add(NULL);
  } else {
    resultado = ESP_OK;
  }

  watchdogActivo = resultado == ESP_OK;

  Serial.println(
    watchdogActivo
      ? "[WDT] Watchdog activado: 30 segundos"
      : "[WDT] Error de inicializacion"
  );
}

// ==================================================
// ALMACENAMIENTO LITTLEFS
// ==================================================

struct PendingRecord {
  uint32_t seq;
  uint32_t lastAttempt;
  bool attempted;
  bool historical;
};

PendingRecord pending[MAX_PENDING];

uint32_t countPending = 0;
uint32_t nextSeq = 1;
uint32_t cursor = 0;
uint32_t lastSend = 0;
uint32_t notPersisted = 0;
uint32_t lostReadings = 0;

bool fsReady = false;

// Las lecturas online esperan ACK en RAM; si no llega, pasan a flash.
// Las lecturas offline van directamente a LittleFS.
struct RamRecord {
  bool active;
  uint32_t seq;
  uint32_t created;
  char id[80];
  char json[RECORD_BUFFER];
  size_t length;
};
RamRecord ramQueue[RAM_SLOTS] = {};


String recordPath(uint32_t seq) {
  return "/q/" + String(seq) + ".json";
}

// ==================================================
// INICIALIZAR MEMORIA FLASH
// ==================================================

void initQueue() {

  Serial.println("[FLASH] Inicializando LittleFS...");

  fsReady = LittleFS.begin(false);

  if (!fsReady && FORMAT_IF_MOUNT_FAILED) {

    Serial.println("[FLASH] Formateo autorizado");

    fsReady = LittleFS.begin(true);
  }

  if (!fsReady) {

    Serial.println("[FLASH] ERROR: No se pudo montar LittleFS");

    return;
  }

  Serial.println("[FLASH] LittleFS montado correctamente");

  Serial.printf(
    "[FLASH] Capacidad total: %lu bytes\n",
    (unsigned long)LittleFS.totalBytes()
  );

  Serial.printf(
    "[FLASH] Espacio utilizado: %lu bytes\n",
    (unsigned long)LittleFS.usedBytes()
  );

  // Un temporal interrumpido no es una lectura confirmada en disco.
  if (LittleFS.exists("/q.tmp")) LittleFS.remove("/q.tmp");

  if (!LittleFS.exists("/q")) {

    if (!LittleFS.mkdir("/q")) {

      Serial.println("[FLASH] Error creando directorio");

      fsReady = false;
      return;
    }
  }

  File dir = LittleFS.open("/q");

  if (!dir || !dir.isDirectory()) {

    Serial.println("[FLASH] Directorio invalido");

    fsReady = false;
    return;
  }

  File f = dir.openNextFile();

  while (f) {

    String name = f.name();

    f.close();

    int slash = name.lastIndexOf('/');

    if (slash >= 0) {
      name = name.substring(slash + 1);
    }

    if (name.endsWith(".json")) {

      String stem = name.substring(
        0,
        name.length() - 5
      );

      char* end = nullptr;

      unsigned long seq = strtoul(
        stem.c_str(),
        &end,
        10
      );

      if (seq > 0 && end && *end == '\0') {

        if (countPending >= MAX_PENDING) {

          Serial.println("[FLASH] Cola supera capacidad");

          fsReady = false;
          break;
        }

        pending[countPending++] = {
          (uint32_t)seq,
          0,
          false,
          true
        };

        if (seq >= nextSeq) {
          nextSeq = (uint32_t)seq + 1;
        }
      }
    }

    f = dir.openNextFile();
  }

  if (f) f.close();

  dir.close();

  std::sort(
    pending,
    pending + countPending,
    [](const PendingRecord& a, const PendingRecord& b) {
      return a.seq < b.seq;
    }
  );

  Serial.printf(
    "[FLASH] Lecturas recuperadas: %lu\n",
    (unsigned long)countPending
  );

  Serial.printf(
    "[FLASH] Siguiente secuencia: %lu\n",
    (unsigned long)nextSeq
  );
}

// ==================================================
// GUARDAR LECTURAS
// ==================================================

bool saveReading(
  uint32_t seq,
  const char* buffer,
  size_t length,
  bool historical
) {

  if (!fsReady) {

    Serial.println("[FLASH] Memoria no disponible");

    return false;
  }

  if (countPending >= MAX_PENDING) {

    Serial.println("[FLASH] Cola llena");

    return false;
  }

  String path = recordPath(seq);

  if (LittleFS.exists(path.c_str())) {

    Serial.println("[FLASH] Secuencia existente");

    return false;
  }

  File file = LittleFS.open("/q.tmp", "w");

  if (!file) {

    Serial.println("[FLASH] Error abriendo temporal");

    return false;
  }

  size_t written = file.write(
    (const uint8_t*)buffer,
    length
  );

  file.flush();
  file.close();

  if (written != length) {

    LittleFS.remove("/q.tmp");

    Serial.println("[FLASH] Escritura incompleta");

    return false;
  }

  if (!LittleFS.rename("/q.tmp", path.c_str())) {

    LittleFS.remove("/q.tmp");

    Serial.println("[FLASH] Error guardando archivo");

    return false;
  }

  pending[countPending++] = {
    seq,
    0,
    false,
    historical
  };

  Serial.printf(
    "[FLASH] Guardada seq=%lu | pendientes=%lu\n",
    (unsigned long)seq,
    (unsigned long)countPending
  );

  return true;
}

// ==================================================
// COLA RAM Y PUBLICACION
// ==================================================

bool publishReading(const char* json, size_t length, bool historical) {
  if (!mqtt.connected()) return false;
  JsonDocument doc;
  if (deserializeJson(doc, json, length)) return false;
  doc["historica"] = historical;
  doc["boot_session"] = bootSession;
  char buffer[768];
  if (measureJson(doc) >= sizeof(buffer)) return false;
  serializeJson(doc, buffer, sizeof(buffer));
  return publishSigned(TOP_TEL, buffer);
}

void spillRam(bool force) {
  uint32_t now = millis();
  static uint32_t lastSpill = 0;
  if (now - lastSpill < 1000) return;
  lastSpill = now;
  for (size_t i = 0; i < RAM_SLOTS; i++) {
    RamRecord& r = ramQueue[i];
    if (!r.active || (!force && now - r.created < RAM_ACK_MS)) continue;
    if (saveReading(r.seq, r.json, r.length, true)) {
      r.active = false;
    } else {
      // Conserva en RAM mientras haya espacio; reintenta sin saturar flash.
      r.created = now;
      if (mqtt.connected()) publishReading(r.json, r.length, true);
    }
  }
}

bool stageOnline(uint32_t seq, const char* id, const char* json, size_t length) {
  if (STRICT_PERSISTENCE || !mqtt.connected() || length >= RECORD_BUFFER) return false;
  for (size_t i = 0; i < RAM_SLOTS; i++) {
    RamRecord& r = ramQueue[i];
    if (r.active) continue;
    r.active = true;
    r.seq = seq;
    r.created = millis();
    snprintf(r.id, sizeof(r.id), "%s", id);
    memcpy(r.json, json, length);
    r.json[length] = '\0';
    r.length = length;
    if (publishReading(r.json, r.length, false)) return true;
    r.active = false;
    return false;
  }
  return false;
}

// ==================================================
// CONFIRMACION DE ANDROID
// ==================================================

void syncAck(byte* payload, unsigned int length) {

  if (!length || length > MAX_COMMAND) {
    return;
  }

  JsonDocument ack;

  if (deserializeJson(ack, payload, length)) {
    return;
  }

  if (
    !ack["seq"].is<uint32_t>() ||
    !ack["reading_id"].is<const char*>()
  ) {
    return;
  }

  uint32_t seq = ack["seq"].as<uint32_t>();

  const char* readingId = ack["reading_id"];

  for (size_t i = 0; i < RAM_SLOTS; i++) {
    RamRecord& r = ramQueue[i];
    if (r.active && r.seq == seq && strcmp(r.id, readingId) == 0) {
      r.active = false;
      Serial.printf("[SYNC] ACK RAM seq=%lu\n", (unsigned long)seq);
      return;
    }
  }
  if (!fsReady) return;

  uint32_t index = 0;

  while (
    index < countPending &&
    pending[index].seq != seq
  ) {
    index++;
  }

  if (index == countPending) {
    return;
  }

  String path = recordPath(seq);

  File file = LittleFS.open(path.c_str(), "r");

  if (!file) {
    return;
  }

  JsonDocument original;

  DeserializationError error = deserializeJson(
    original,
    file
  );

  file.close();

  if (error) {
    return;
  }

  const char* storedId = original["reading_id"] | "";

  if (strcmp(storedId, readingId) != 0) {

    Serial.println("[SYNC] ACK no coincide");

    return;
  }

  if (!LittleFS.remove(path.c_str())) {

    Serial.println("[SYNC] Error eliminando lectura");

    return;
  }

  for (uint32_t i = index + 1; i < countPending; i++) {

    pending[i - 1] = pending[i];
  }

  countPending--;

  if (index < cursor && cursor > 0) {
    cursor--;
  }

  if (cursor >= countPending) {
    cursor = 0;
  }

  Serial.printf(
    "[SYNC] ACK seq=%lu | pendientes=%lu\n",
    (unsigned long)seq,
    (unsigned long)countPending
  );
}

// ==================================================
// SINCRONIZAR LECTURAS PENDIENTES
// ==================================================

void sendQueue(uint32_t now) {

  if (!fsReady) return;
  if (!mqtt.connected()) return;
  if (countPending == 0) return;

  if (now - lastSend < SEND_GAP_MS) {
    return;
  }

  for (uint32_t i = 0; i < countPending; i++) {

    if (cursor >= countPending) {
      cursor = 0;
    }

    uint32_t index = cursor++;

    PendingRecord& record = pending[index];

    if (
      record.attempted &&
      now - record.lastAttempt < RETRY_MS
    ) {
      continue;
    }

    record.attempted = true;
    record.lastAttempt = now;

    lastSend = now;

    String path = recordPath(record.seq);

    File file = LittleFS.open(path.c_str(), "r");

    if (!file) {

      Serial.println("[SYNC] Error abriendo lectura");

      return;
    }

    size_t length = file.size();

    if (length == 0 || length >= 512) {

      file.close();

      Serial.println("[SYNC] Archivo invalido");

      return;
    }

    char buffer[512];

    size_t read = file.readBytes(buffer, length);

    file.close();

    if (read != length) {

      Serial.println("[SYNC] Lectura incompleta");

      return;
    }

    buffer[read] = '\0';

    bool sent = publishReading(buffer, read, record.historical);
    record.historical = true; // los reintentos son recuperaciones, no lecturas nuevas

    if (sent) {

      Serial.printf(
        "[SYNC] Enviada seq=%lu | esperando ACK\n",
        (unsigned long)record.seq
      );

    } else {

      Serial.println("[SYNC] Error publicando lectura");
    }

    return;
  }
}

// ==================================================
// CONTROL DE ACTUADORES
// ==================================================

void cerrarAlimentador() {

  feeder.write(0);

  alimentando = false;
}

bool temperaturaFueraDeRango() {

  return temperaturaDisponible &&
         (
           temperatura < TEMP_MIN ||
           temperatura > TEMP_MAX
         );
}

bool condicionDesfavorable() {

  return turbidez > limite ||
         temperaturaFueraDeRango();
}

void actualizarAireador() {

  aireador = manualOn || condicionDesfavorable();

  digitalWrite(
    PIN_LED,
    aireador ? HIGH : LOW
  );

  if (aireador && alimentando) {

    cerrarAlimentador();
  }
}

bool alimentar(uint32_t ahora) {

  if (aireador || alimentando) {
    return false;
  }

  feeder.write(90);

  alimentando = true;

  inicioServo = ahora;
  ultimoAlimento = ahora;

  Serial.println("[ACTUADOR] Alimentador activado");

  return true;
}

// ==================================================
// SENSOR DHT11
// ==================================================

void leerTemperatura() {

  float nuevaTemperatura = dht.readTemperature();

  if (
    isnan(nuevaTemperatura) ||
    nuevaTemperatura < 0 ||
    nuevaTemperatura > 50
  ) {

    temperaturaDisponible = false;

    temperatura = NAN;

    Serial.println("[DHT11] Sensor sin lectura valida");

  } else {

    temperatura = nuevaTemperatura;

    temperaturaDisponible = true;

    Serial.printf(
      "[DHT11] Temperatura: %.1f C\n",
      temperatura
    );
  }

  actualizarAireador();
}

// ==================================================
// RESPUESTAS MQTT
// ==================================================

void respuesta(
  const char* id,
  bool ok,
  const char* codigo
) {

  JsonDocument doc;

  doc["id"] = id;
  doc["tipo"] = ok ? "ACK" : "ERR";
  doc["codigo"] = codigo;
  doc["uptime_ms"] = millis();
  doc["boot_session"] = bootSession;
  doc["timestamp_ms"] = (uint64_t)time(nullptr)*1000ULL;

  char buffer[256];

  size_t length = serializeJson(
    doc,
    buffer,
    sizeof(buffer)
  );

  if (mqtt.connected()) {

    publishSigned(TOP_REPLY, buffer);
  }

  Serial.println(buffer);
}

// ==================================================
// GENERAR TELEMETRIA
// ==================================================

void telemetria() {

  JsonDocument doc;

  uint32_t ahora = millis();

  uint32_t seq = nextSeq++;

  char readingId[80];

  snprintf(
    readingId,
    sizeof(readingId),
    "%s-%08lX-%lu-%lu",
    clientId,
    (unsigned long)bootNonce,
    (unsigned long)seq,
    (unsigned long)ahora
  );

  // Temperatura real del DHT11.

  if (temperaturaDisponible) {

    doc["temperatura"] =
      roundf(temperatura * 10) / 10;

  } else {

    doc["temperatura"] = nullptr;
  }

  doc["temperatura_disponible"] =
    temperaturaDisponible;

  doc["turbidez"] =
    roundf(turbidez * 10) / 10;

  doc["aireador"] = aireador;
  doc["alimentador"] = alimentando;

  doc["estado"] = condicionDesfavorable()
    ? "alerta"
    : "normal";

  doc["modo_aireador"] = manualOn
    ? "ON"
    : "AUTO";

  doc["limite_turbidez"] = limite;

  doc["intervalo_ms"] = intervalo;

  doc["uptime_ms"] = ahora;

  doc["reading_id"] = readingId;
  doc["seq"] = seq;

  // Campos adicionales del sensor.

  doc["sensor_temperatura"] = "DHT11";

  doc["sensor_estado"] =
    temperaturaDisponible ? "ok" : "error";

  doc["temperatura_min"] = TEMP_MIN;
  doc["temperatura_max"] = TEMP_MAX;

  // Fecha original de la lectura.

  time_t timestamp = time(nullptr);

  if (timestamp >= 1700000000) {

    doc["timestamp_ms"] =
      (uint64_t)timestamp * 1000ULL;

  } else {

    doc["timestamp_ms"] = nullptr;
  }

  char buffer[512];

  if (measureJson(doc) >= sizeof(buffer)) {

    Serial.println("[ERROR] Telemetria demasiado grande");

    return;
  }

  size_t length = serializeJson(
    doc,
    buffer,
    sizeof(buffer)
  );

  bool saved = stageOnline(seq, readingId, buffer, length);
  if (!saved) saved = saveReading(seq, buffer, length, !mqtt.connected());

  if (!saved) {

    notPersisted++;
    bool fallbackSent = publishReading(buffer, length, false);
    if (!fallbackSent) lostReadings++;
    Serial.printf("[FLASH] Sin persistir: %lu | descartadas sin envio: %lu\n",
      (unsigned long)notPersisted, (unsigned long)lostReadings);
    // Si el envio QoS 0 funciona pero no llega ACK, no hay garantia de entrega.

  }

  Serial.printf(
    "[ESTADO] WiFi=%d | MQTT=%d | Pendientes=%lu\n",
    (int)WiFi.status(),
    mqtt.state(),
    (unsigned long)countPending
  );

  Serial.println(buffer);
  static uint32_t lastUsage = 0;
  if (fsReady && ahora - lastUsage >= 60000) {
    lastUsage = ahora;
    Serial.printf("[FLASH] Uso: %lu/%lu bytes\n",
      (unsigned long)LittleFS.usedBytes(), (unsigned long)LittleFS.totalBytes());
  }
}

// ==================================================
// VALIDAR TRAMA JSON
// ==================================================

bool validarTrama(
  byte* payload,
  unsigned int length
) {

  if (!length || length > MAX_WIRE) {
    return false;
  }

  size_t a = 0;
  size_t b = length;

  while (
    a < b &&
    isspace((unsigned char)payload[a])
  ) {
    a++;
  }

  while (
    b > a &&
    isspace((unsigned char)payload[b - 1])
  ) {
    b--;
  }

  if (
    a == b ||
    payload[a] != '{' ||
    payload[b - 1] != '}'
  ) {
    return false;
  }

  int depth = 0;

  bool quoted = false;
  bool escaped = false;

  for (size_t i = a; i < b; i++) {

    char c = payload[i];

    if (quoted) {

      if (escaped) {
        escaped = false;
      } else if (c == '\\') {
        escaped = true;
      } else if (c == '"') {
        quoted = false;
      }

    } else if (c == '"') {

      quoted = true;

    } else if (c == '{' || c == '[') {

      depth++;

    } else if (c == '}' || c == ']') {

      depth--;

      if (depth < 0) return false;

      if (depth == 0 && i != b - 1) {
        return false;
      }
    }
  }

  return depth == 0 && !quoted && !escaped;
}

// ==================================================
// RECIBIR COMANDOS MQTT
// ==================================================

void mensaje(
  char* topic,
  byte* payload,
  unsigned int length
) {

  bool isAck = strcmp(topic, TOP_SYNC) == 0;
  if (!isAck && strcmp(topic, TOP_CMD) != 0) return;
  // No ejecutar ni borrar flash si no hay firma valida.
  String inner;
  if (length > MAX_WIRE || !validarTrama(payload, length) || !verifyEnvelope(topic, payload, length, inner)) {
    Serial.println("[SEC] Mensaje sin firma valida descartado");
    return;
  }
  payload = (byte*)inner.c_str();
  length = inner.length();
  if (isAck) {
    if (validarTrama(payload, length)) syncAck(payload, length);
    return;
  }

  if (!length || length > MAX_COMMAND) {

    respuesta("", false, "INVALID_LENGTH");

    return;
  }

  if (!validarTrama(payload, length)) {

    respuesta("", false, "INVALID_JSON");

    return;
  }

  JsonDocument doc;

  if (
    deserializeJson(doc, payload, length) ||
    !doc.is<JsonObject>()
  ) {

    respuesta("", false, "INVALID_JSON");

    return;
  }

  if (
    !doc["id"].is<const char*>() ||
    !doc["cmd"].is<const char*>()
  ) {

    respuesta("", false, "INVALID_FIELDS");

    return;
  }

  const char* id = doc["id"];
  const char* cmd = doc["cmd"];

  if (!strlen(id) || strlen(id) > 48) {

    respuesta("", false, "INVALID_ID");

    return;
  }

  if (!doc["boot_session"].is<const char*>() || strcmp(doc["boot_session"].as<const char*>(), bootSession) || !doc["counter"].is<uint64_t>()) {
    respuesta(id, false, "INVALID_SESSION");
    return;
  }
  uint64_t counter = doc["counter"].as<uint64_t>();
  uint64_t nowMs = (uint64_t)time(nullptr)*1000ULL;
  if (counter <= lastCommandCounter || counter < nowMs - 60000ULL || counter > nowMs + 60000ULL) {
    respuesta(id, false, "REPLAY_OR_EXPIRED");
    return;
  }
  lastCommandCounter = counter; // consume incluso comandos invalidos firmados
  Serial.printf("[CMD] Recibido: %s | ID: %s\n", cmd, id);

  // ACTIVAR ALIMENTADOR.

  if (!strcmp(cmd, "FEED")) {

    if (!alimentar(millis())) {

      respuesta(id, false, "FEED_BLOCKED");

      return;
    }

  // CONTROL DEL AIREADOR.

  } else if (!strcmp(cmd, "AIREADOR")) {

    if (!doc["valor"].is<bool>()) {

      respuesta(id, false, "INVALID_VALUE");

      return;
    }

    bool valor = doc["valor"].as<bool>();

    if (!valor && condicionDesfavorable()) {

      respuesta(id, false, "SAFETY_BLOCK");

      return;
    }

    manualOn = valor;

    actualizarAireador();

  // CAMBIAR INTERVALO.

  } else if (!strcmp(cmd, "SET_INTERVAL")) {

    if (!doc["valor"].is<int>()) {

      respuesta(id, false, "INVALID_VALUE");

      return;
    }

    int valor = doc["valor"].as<int>();

    if (valor < 5 || valor > 300) {

      respuesta(id, false, "OUT_OF_RANGE");

      return;
    }

    uint32_t nuevo = (uint32_t)valor * 1000;
    if (nuevo != intervalo) {
      if (!preferencesReady || preferences.putUInt("interval_ms", nuevo) != sizeof(uint32_t)) {
        respuesta(id, false, "STORAGE_ERROR");
        return;
      }
      intervalo = nuevo;
    }

  } else {

    respuesta(id, false, "UNKNOWN_CMD");

    return;
  }

  respuesta(id, true, "OK");

  immediateTelemetry = true;
}

// ==================================================
// CONFIGURACION INICIAL
// ==================================================

void setup() {

  Serial.begin(115200);

  Serial.println();
  Serial.println("==============================");
  Serial.println("PISCICULTURA IoT - ES3");
  Serial.println("MQTT + DHT11 + LITTLEFS + WDT");
  Serial.println("==============================");

  Serial.printf(
    "[SISTEMA] Motivo de reinicio: %d\n",
    (int)esp_reset_reason()
  );

  // LED.

  pinMode(PIN_LED, OUTPUT);

  digitalWrite(PIN_LED, LOW);

  // POTENCIOMETRO.

  analogReadResolution(12);

  // SENSOR DHT11.

  dht.begin();

  // SERVOMOTOR.

  feeder.setPeriodHertz(50);

  feeder.attach(
    PIN_SERVO,
    500,
    2400
  );

  feeder.write(0);

  turbidez =
    analogRead(PIN_POT) * 100.0f / 4095.0f;

  actualizarAireador();

  ultimoAlimento = millis();

  // IDENTIFICADOR DEL ESP32.

  snprintf(
    clientId,
    sizeof(clientId),
    "piscicultura-%012llX",
    (unsigned long long)ESP.getEfuseMac()
  );

  bootNonce = esp_random();
  snprintf(bootSession, sizeof(bootSession), "%08lX%08lX", (unsigned long)bootNonce, (unsigned long)esp_random());

  // MEMORIA FLASH Y CONFIGURACION PERSISTENTE.
  initQueue();
  preferencesReady = preferences.begin("piscicultura", false);
  if (preferencesReady) {
    uint32_t stored = preferences.getUInt("interval_ms", 15000);
    if (stored >= 5000 && stored <= 300000) intervalo = stored;
  } else {
    Serial.println("[NVS] No disponible; intervalo por defecto");
  }

  // WIFI.

  WiFi.mode(WIFI_STA);

  WiFi.setAutoReconnect(false);

  Serial.println("[WiFi] Conectando a la red configurada");

  WiFi.begin(
    WIFI_SSID,
    WIFI_PASSWORD
  );

  intentoWifi = millis();

  // Dar tiempo a la primera conexion WiFi.

  esperaWifi = 15000;

  // MQTT.

  brokerConfigured = strlen(HMAC_KEY) == 64;
  for (size_t i=0; brokerConfigured && i<64; ++i) brokerConfigured = isxdigit((unsigned char)HMAC_KEY[i]);
  net.setInsecure();
  net.setHandshakeTimeout(8);
  if (!brokerConfigured) Serial.println("[TLS] Configura secrets.h; MQTT deshabilitado");

  mqtt.setServer(
    MQTT_HOST,
    MQTT_PORT
  );

  mqtt.setCallback(mensaje);

  if (!mqtt.setBufferSize(2048)) { brokerConfigured = false; Serial.println("[MQTT] Error de buffer"); }

  mqtt.setSocketTimeout(2);

  mqtt.setKeepAlive(15);

  Serial.printf(
    "[MQTT] Broker: %s:%d\n",
    MQTT_HOST,
    MQTT_PORT
  );

  Serial.printf(
    "[MQTT] Telemetria: %s\n",
    TOP_TEL
  );

  Serial.printf(
    "[MQTT] Comandos: %s\n",
    TOP_CMD
  );

  Serial.printf(
    "[MQTT] Confirmaciones: %s\n",
    TOP_SYNC
  );

  // WATCHDOG.

  iniciarWatchdog();
  if (TEST_WATCHDOG && watchdogActivo) {
    Serial.println("[WDT] Prueba: bloqueo intencional; desactivar despues");
    Serial.flush();
    while (true) delay(100);
  }
}

// ==================================================
// BUCLE PRINCIPAL
// ==================================================

void loop() {

  uint32_t ahora = millis();

  // LEER POTENCIOMETRO.

  if (ahora - ultimoMuestreo >= SAMPLE_MS) {

    ultimoMuestreo = ahora;

    turbidez =
      analogRead(PIN_POT) * 100.0f / 4095.0f;

    actualizarAireador();
  }

  // LEER TEMPERATURA CADA 3 SEGUNDOS.

  if (ahora - ultimoDHT >= DHT_SAMPLE_MS) {

    ultimoDHT = ahora;

    leerTemperatura();
  }

  // CERRAR SERVO SIN DELAY.

  if (
    alimentando &&
    ahora - inicioServo >= SERVO_MS
  ) {

    cerrarAlimentador();
  }

  // ALIMENTACION AUTOMATICA.

  if (
    !alimentando &&
    ahora - ultimoAlimento >= intervalo
  ) {

    alimentar(ahora);
  }

  // Evitar operaciones de red/flash potencialmente lentas con servo abierto.
  if (alimentando) {
    if (watchdogActivo) esp_task_wdt_reset();
    delay(1);
    return;
  }

  // GENERAR Y GUARDAR TELEMETRIA.

  if (immediateTelemetry || ahora - ultimaTelemetria >= TELEMETRY_MS) {
    immediateTelemetry = false;

    ultimaTelemetria = ahora;

    telemetria();
  }

  // COMPROBAR WIFI.

  bool wifi =
    WiFi.status() == WL_CONNECTED;

  if (!wifi) {

    if (wifiPrev) {

      Serial.println("[WiFi] Conexion perdida");

      net.stop();

      manualOn = false;

      actualizarAireador();

      esperaWifi = 1000;

      intentoWifi = ahora;
    }

    if (ahora - intentoWifi >= esperaWifi) {

      intentoWifi = ahora;

      Serial.printf(
        "[WiFi] Reintentando | espera=%lu ms\n",
        (unsigned long)esperaWifi
      );

      WiFi.reconnect();

      esperaWifi = min(
        esperaWifi * 2,
        uint32_t(30000)
      );
    }

  } else {

    // WIFI RECUPERADO.

    if (!wifiPrev) {

      esperaWifi = 1000;
      esperaMqtt = 1000;

      intentoMqtt = ahora - 1000;

      Serial.print("[WiFi] Conectado. IP: ");

      Serial.println(WiFi.localIP());

      configTime(
        0,
        0,
        "time.cloudflare.com",
        "time.google.com",
        "pool.ntp.org"
      );
    }

    // RECONEXION MQTT. No se omite la validacion TLS si falta hora.
    static uint32_t lastNtpLog = 0;
    if (brokerConfigured && time(nullptr) < 1700000000 && ahora - lastNtpLog >= 10000) {
      lastNtpLog = ahora;
      Serial.println("[TLS] Esperando hora NTP valida");
    }

    if (
      brokerConfigured &&
      time(nullptr) >= 1700000000 &&
      !mqtt.connected() &&
      !alimentando &&
      ahora - intentoMqtt >= esperaMqtt
    ) {

      intentoMqtt = ahora;

      Serial.println("[MQTT] Intentando conectar...");

      if (
        mqtt.connect(
          clientId,
          TOP_STATUS,
          0,
          true,
          "offline"
        )
      ) {

        bool cmdSubscribed =
          mqtt.subscribe(TOP_CMD, 0);

        bool syncSubscribed =
          mqtt.subscribe(TOP_SYNC, 1);

        if (!cmdSubscribed || !syncSubscribed) {

          Serial.println("[MQTT] Error de suscripcion");

          net.stop();
          intentoMqtt = millis();

          esperaMqtt = min(
            esperaMqtt * 2,
            uint32_t(30000)
          );

        } else {

          mqtt.publish(
            TOP_STATUS,
            "online",
            true
          );

          esperaMqtt = 1000;

          cursor = 0;

          for (
            uint32_t i = 0;
            i < countPending;
            i++
          ) {

            pending[i].attempted = false;
            pending[i].historical = true;
          }

          Serial.println("[MQTT] Conectado");

          Serial.printf(
            "[SYNC] Lecturas pendientes: %lu\n",
            (unsigned long)countPending
          );
        }

      } else {

        Serial.printf(
          "[MQTT] Error: %d\n",
          mqtt.state()
        );
        char errorTLS[256] = {0};
        int codigoTLS = net.lastError(errorTLS, sizeof(errorTLS));
        Serial.printf("[TLS] Error %d: %s\n", codigoTLS, errorTLS);
        Serial.printf("[NTP] Timestamp: %lld\n", (long long)time(nullptr));

        intentoMqtt = millis();
        esperaMqtt = min(
          esperaMqtt * 2,
          uint32_t(30000)
        );
      }
    }

    if (mqtt.connected()) {

      mqtt.loop();
    }
  }

  wifiPrev = wifi;

  bool conectado = mqtt.connected();

  if (mqttPrev && !conectado) {

    Serial.println("[MQTT] Conexion perdida");

    manualOn = false;

    actualizarAireador();
  }

  mqttPrev = conectado;

  // SINCRONIZAR LECTURAS PENDIENTES.

  // Un comando FEED recibido por mqtt.loop puede abrir el servo.
  if (!alimentando) {
    spillRam(!conectado);
    sendQueue(millis());
  }

  // ALIMENTAR WATCHDOG.

  if (watchdogActivo) {

    esp_task_wdt_reset();
  }

  delay(1);
}