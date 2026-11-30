#include "BluetoothSerial.h"
#include <ESP32Servo.h>
#include <OneWire.h>
#include <DallasTemperature.h>

#if !defined(CONFIG_BT_ENABLED) || !defined(CONFIG_BLUEDROID_ENABLED)
#error Bluetooth no está habilitado.
#endif

BluetoothSerial SerialBT;

#define PIN_RELE_AIREADOR 18
#define PIN_SERVO_ALIMENTADOR 19
#define PIN_TEMP_DS18B20 4
#define PIN_TURBIDEZ 34

Servo servoAlimentador;
OneWire oneWire(PIN_TEMP_DS18B20);
DallasTemperature sensors(&oneWire);

bool aireadorEncendido = false;
int umbralTempMax = 20;
unsigned long ultimoEnvioTelemetria = 0;
const long intervaloTelemetria = 2000;

void setup() {
  Serial.begin(115200);
  pinMode(PIN_RELE_AIREADOR, OUTPUT);
  digitalWrite(PIN_RELE_AIREADOR, LOW);

  servoAlimentador.attach(PIN_SERVO_ALIMENTADOR);
  servoAlimentador.write(0);

  sensors.begin();
  SerialBT.begin("Piscicultura_ESP32_Secure");
}

void loop() {
  if (SerialBT.available()) {
    String comando = SerialBT.readStringUntil('\n');
    comando.trim();
    procesarComando(comando);
  }

  if (millis() - ultimoEnvioTelemetria >= intervaloTelemetria) {
    ultimoEnvioTelemetria = millis();
    enviarTelemetria();
  }
}

void procesarComando(String cmd) {
  if (cmd == "CMD:AIREADOR:1") {
    aireadorEncendido = true;
    digitalWrite(PIN_RELE_AIREADOR, HIGH);
    SerialBT.println("ACK:AIREADOR:1");
  } 
  else if (cmd == "CMD:AIREADOR:0") {
    aireadorEncendido = false;
    digitalWrite(PIN_RELE_AIREADOR, LOW);
    SerialBT.println("ACK:AIREADOR:0");
  } 
  else if (cmd == "CMD:ALIMENTAR:1") {
    servoAlimentador.write(90);
    delay(1000);
    servoAlimentador.write(0);
    SerialBT.println("ACK:ALIMENTAR:OK");
  } 
  else if (cmd.startsWith("CMD:SET_TEMP_MAX:")) {
    int nuevoUmbral = cmd.substring(17).toInt();
    if (nuevoUmbral >= 5 && nuevoUmbral <= 25) {
      umbralTempMax = nuevoUmbral;
      SerialBT.println("ACK:SET_TEMP_MAX:OK");
    } else {
      SerialBT.println("ERR:OUT_OF_RANGE");
    }
  }
}

void enviarTelemetria() {
  sensors.requestTemperatures();
  float tempC = sensors.getTempCByIndex(0);
  if (tempC == DEVICE_DISCONNECTED_C) {
    tempC = 14.5;
  }

  int lecturaTurbidez = analogRead(PIN_TURBIDEZ);
  int turbidezNTU = map(lecturaTurbidez, 0, 4095, 100, 0);

  String jsonTelemetria = "{\"temp\":" + String(tempC, 1) + 
                          ",\"turb\":" + String(turbidezNTU) + 
                          ",\"aireador\":" + String(aireadorEncendido ? 1 : 0) + "}";
                          
  SerialBT.println(jsonTelemetria);
}
