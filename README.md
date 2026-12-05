# TD-H3 SDR — Android App + Firmware Patcher v2

Aplicación Android (Kotlin + Jetpack Compose) y herramientas de ingeniería inversa/parcheo para usar una radio **TIDRADIO TD-H3 (1ª generación, MCU 8051 + BK4819)** como analizador de espectro, *waterfall* y consola de telemetría en vivo por **USB-C OTG**.

---

## Contenido del repositorio

* `app/` — Aplicación Android nativa (**Kotlin + Jetpack Compose + Material 3 + `usb-serial-for-android`**):
  * **Espectro + Waterfall en vivo:** barrido por lotes (`0x06`/`0x07`) acelerado con `Bitmap` + LUT de 256 colores, *Peak Hold* (con botón limpiar), cursor táctil para sintonizar, línea de *squelch*, pasos configurables (`5 / 12.5 / 25 / 50 kHz`), ajuste de retardo PLL y modo **horizontal (landscape)**.
  * **Modo Escucha / Restauración VFO:** pausa el barrido y llama a `RESTORE_RX` (`0x08`) al pausar, pasar a segundo plano o desconectar.
  * **Protección RF en app y firmware:** bloquea escritura de `Reg 0x36` (PA bias) y bits TX/PA (`0x400E`) en `Reg 0x30`, con diálogo de confirmación y aviso en vivo si se activa TX.
  * **USB-C OTG robusto:** compatible con Android 14/15 (`targetSdk 35`), detección de desconexión (`ACTION_USB_DEVICE_DETACHED`), drenado de buffer + resincronización de tramas `0x53` y reintentos automáticos.
  * **Memorias persistentes:** canales guardados en `SharedPreferences` + presets de bandas (`18 MHz` a `462 MHz`, solo RX fuera de VHF/UHF).
  * **Visor BK4819 y Simulador RF integrado:** permite probar toda la app usando el mismo protocolo binario `'S'` sin necesidad de conectar la radio.
* `firmware_re/` — Ingeniería inversa del firmware oficial `H3_250317.BIN`:
  * `RE_H3_250317.md` — Mapa de direcciones del 8051, driver BK4819, máquina de estados RX/TX, UART0 y especificación del protocolo binario SDR v2.
  * `dis8051.py` — Desensamblador y buscador de referencias cruzadas 8051 (MCS-51).
  * `patch_h3_sdr.py` — Parcheador simbólico 8051 de 2 pasadas que genera `H3_250317_SDR.BIN` a partir de tu `H3_250317.BIN` oficial *(los binarios propietarios de TIDRADIO no se redistribuyen en este repo)*.

---

## Cómo parchear tu firmware oficial (`H3_250317.BIN`)

1. Descargá el firmware oficial `H3_250317.BIN` desde el portal de TIDRADIO.
2. Ejecutá el parcheador:
   ```bash
   python3 firmware_re/patch_h3_sdr.py --src /ruta/a/H3_250317.BIN --dst H3_250317_SDR.BIN
   ```
3. Flasheá `H3_250317_SDR.BIN` en tu TD-H3 (1ª gen) con la herramienta IAP oficial.

> **Advertencia de seguridad RF:** El parche desbloquea únicamente la **recepción (RX)** desde 18 MHz y bloquea en hardware cualquier comando SDR mientras la radio esté transmitiendo (`bit 0x33 | bit 0x92 | bit 0xB1`). **No transmitas fuera de las bandas VHF/UHF para las que está diseñado el hardware del TD-H3.**

---

## Cómo compilar la App Android

Requisitos: **JDK 17** y **Android SDK 35**.

```bash
export JAVA_HOME=/ruta/a/jdk-17
export ANDROID_HOME=/ruta/a/android-sdk
gradle testDebugUnitTest assembleDebug
```

El APK generado queda en `app/build/outputs/apk/debug/app-debug.apk`.
