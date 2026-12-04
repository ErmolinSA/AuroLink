# AuroLink — Android Auto por USB para pantallas con CarbitLink

<p align="center">
  <a href="README.md">🇷🇺 Русский</a> ·
  <a href="README.en.md">🇬🇧 English</a> ·
  <b>🇪🇸 Español</b> ·
  <a href="README.pt.md">🇧🇷 Português</a> ·
  <a href="README.ar.md">🇸🇦 العربية</a>
</p>

<p align="center">
  <img src="docs/readme/aurolink-banner.svg" alt="AuroLink" width="100%" />
</p>

**AuroLink** es una aplicación Android gratuita y de código abierto que sustituye a los adaptadores USB externos de CarbitLink / EasyConnection. Solo conecta tu teléfono con un cable USB normal a la pantalla original de tu vehículo y disfruta de **Android Auto real a pantalla completa** (Google Maps, Waze, Spotify, YouTube Music, llamadas y asistente de voz).

Compatible con vehículos equipados con pantallas CarbitLink / EasyConnection (**Jetour, Chery, Omoda, Jaecoo, Geely, Changan, Exeed, Kaiyi** y otros).

---

## Descargar

👉 **[Descargar la última versión de AuroLink (APK) desde Releases](https://github.com/ErmolinSA/AuroLink/releases)**

> Selecciona el archivo **`AuroLink-0.0.2-beta-release.apk`** (compilación firmada de lanzamiento, paquete `dev.aurolink.app`).  
> Requiere **Android 10 o superior** y tener **Android Auto** instalado (normalmente ya viene integrado en Android).

---

## Configuración en 3 minutos (guía paso a paso)

### Paso 1. Instalar el APK
1. Descarga `AuroLink-0.0.2-beta-release.apk` en tu teléfono y ábrelo.
2. Si Android solicita permiso para instalar desde el navegador o Telegram, activa **"Permitir desde esta fuente"**.
3. **¿Por qué puede aparecer un aviso de Google Play Protect?**  
   La app se distribuye directamente en GitHub (fuera de Google Play), por lo que Android muestra un aviso estándar para cualquier APK externo. Todo el código fuente de AuroLink es público en este repositorio.  
   Toca **"Más detalles" → "Instalar de todos modos"**.

---

### Paso 2. Permisos en AuroLink
Abre **AuroLink** — al iniciarlo por primera vez verás una lista breve de permisos. Complétala de arriba hacia abajo:

1. **Servicio de accesibilidad** — permite que AuroLink inicie automáticamente Android Auto al conectar el cable USB.
   - Toca **"Abrir AuroLink en Accesibilidad"** → selecciona **AuroLink** → actívalo.
   - **Si en Android 13+ (Samsung One UI, etc.) el interruptor está gris ("Ajuste restringido"):**
     1. Toca una vez el interruptor gris de AuroLink y pulsa **Aceptar** en el aviso.
     2. Vuelve a AuroLink y toca **"¿Interruptor bloqueado? Abrir info de la app"**.
     3. Toca **⋮ (tres puntos)** arriba a la derecha → **"Permitir ajustes restringidos"** y confirma con PIN o huella.
     4. Abre de nuevo **Accesibilidad → Aplicaciones instaladas → AuroLink** y activa el interruptor.
2. **Optimización de batería** — toca **"Solicitar exención"** para que Android no corte la conexión USB con la pantalla apagada.
3. **Micrófono**, **Bluetooth del vehículo** y **Notificaciones** — toca **"Permitir"**.

---

### Paso 3. Activar una sola vez el modo desarrollador en Android Auto
Sin este paso, Android Auto no permite conexiones al servidor de unidad principal:

1. Abre los **Ajustes del teléfono** y busca **"Android Auto"**.
2. Baja hasta el final y busca **"Versión"** (o *"Información de versión y permisos"*).
3. Toca **"Versión" 10 veces seguidas** → pulsa **Aceptar** cuando pregunte *"¿Permitir ajustes de desarrollador?"*.

*(Solo se hace una vez. A partir de ahí, AuroLink iniciará el servidor de Android Auto automáticamente en segundo plano.)*

---

### Paso 4. Conectar al vehículo
1. **Conecta el Bluetooth del vehículo** a tu teléfono (una vez; después se conectará solo).
2. **Conecta el teléfono al puerto USB del auto** usando un buen cable de datos.
3. Si aparece el selector de aplicación para el accesorio USB, elige **AuroLink** y toca **"Siempre"**.
4. En pocos segundos se abrirá **Android Auto a pantalla completa** en tu auto — ya puedes apagar la pantalla del teléfono y guardarlo.

---

## Preguntas frecuentes (FAQ)

### ¿Es obligatorio conectar el Bluetooth? ¿El audio no va por USB?
Sí, el Bluetooth es necesario. La mayoría de las pantallas CarbitLink no abren canales de audio por USB y transmiten música y micrófono por el Bluetooth original del auto. Así todo el ancho de banda USB queda libre para video fluido `1920×1080 @ 60 fps`. Si el Bluetooth está desconectado, el audio saldrá por el altavoz del teléfono.

### La música se entrecorta cuando uso el navegador y música a la vez
1. En **Ajustes del teléfono → Aplicaciones**, pon **Batería → Sin restricciones** tanto en tu app de navegación (Waze / Maps) como en tu app de música.
2. En **Ajustes de AuroLink → Android Auto → Micrófono / altavoz**, puedes cambiar al modo **"El teléfono reproduce música e indicaciones directamente por Bluetooth"**.

### La pantalla se queda en «AA: iniciando servidor…» y no avanza
Casi siempre falta completar el **Paso 3** (modo desarrollador en Android Auto). Toca 10 veces en "Versión" dentro de los ajustes de Android Auto y acepta. Para comprobarlo, toca `⋮` arriba a la derecha y verifica que aparezca **"Iniciar servidor de unidad principal"**.

### ¿Cómo salir de Android Auto a pantalla completa?
- Toca el icono estándar **Salir** en la lista de aplicaciones de Android Auto, **o**
- **Mantén pulsada durante 2 segundos** la esquina superior izquierda de la pantalla del auto.

### ¿Cómo enviar un registro (log) si algo falla?
1. En la pantalla principal de AuroLink toca el botón circular de **Registros** (junto al engranaje de Ajustes) o entra en **Ajustes → Depuración → Registros y diagnóstico**.
2. Activa **"Modo de depuración y registros"** (no reduce la calidad de video ni los 60 fps).
3. Tras el fallo, toca **"Guardar informe en Descargas"** o compártelo por **Telegram** y adjúntalo a un Issue en este repositorio.

---

## Características principales

- **Configuración automática:** resolución, FPS (hasta 60 fps), bitrate y escala DPI se ajustan automáticamente a la pantalla de tu vehículo.
- **Transmisión directa H.264 (60 fps sin recodificación)** en pantallas 16:9 (`1920×1080` / `1280×720`) con cambio automático seguro al codificador cuando aparecen barras de clima o cámara de reversa.
- **Reconexión USB inteligente:** se reconecta automáticamente tras cortes de USB o apagar y volver a encender el motor sin desconectar el cable.
- **Audio estable:** mezclador de software unificado para música, indicaciones de navegación, sonidos del sistema y micrófono.
- **Multitáctil directo** (zoom con dos dedos en mapas) y controles Atrás / Inicio.
- **Privacidad y permisos mínimos:** **sin** acceso a notificaciones/SMS, **sin** permiso `CAMERA` (el escáner QR usa Google Code Scanner), **sin** rastreo GPS (en Android 13+ usa `NEARBY_WIFI_DEVICES` con `neverForLocation`; en Android 10–12 el sistema exige `ACCESS_FINE_LOCATION` solo para buscar dispositivos Wi-Fi Direct), **sin** captura de pantalla (`MediaProjection`) y **sin** instalación silenciosa de APK; la accesibilidad está limitada exclusivamente a `com.google.android.projection.gearhead`.

---

## Compilar desde el código fuente

Requiere **JDK 17** y **Android SDK 34**:

```bash
./gradlew clean testDebugUnitTest lintDebug assembleDebug
```

---

## Créditos y licencia

Basado y ampliado a partir de [JObersi10/CarAALink](https://github.com/JObersi10/CarAALink) (con mejoras adicionales estudiadas de `alimorgaan/AA-Bridge`).

Distribuido bajo licencia **GPL-3.0** — consulta [LICENSE](LICENSE).
