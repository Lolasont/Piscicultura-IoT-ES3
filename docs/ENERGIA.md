# Consumo energético — Piscicultura IoT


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

