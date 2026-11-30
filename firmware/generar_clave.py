# Ejecutar localmente: python generar_clave.py
# Copiar salida a secrets.h y a Configuración MQTT Android. No guardar en Git.
import secrets
print(secrets.token_hex(32))
