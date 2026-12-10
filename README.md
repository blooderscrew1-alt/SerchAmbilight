# SerchAmbilight

Ambilight ligero para **Android TV Box** que captura el perímetro de la pantalla y lo envía por **UDP** a una tira **WS2812B / SK6812** controlada por un **ESP32-C3** con FastLED. Incluye mando web por QR, calibración en vivo, perfiles, efectos y configuración Wi-Fi del ESP32.

El proyecto vive completo en `D:\descargas\code AI\SerchAmbilight`. Sólo el SDK/JDK de compilación pueden estar fuera de esa carpeta.

---

## 1. Características

- **Tres pestañas**: Principal, Efectos y Configuración, navegables con el mando a distancia.
- **Servicio en primer plano** con captura de pantalla, envío UDP y mando web.
- **Autoarranque** al encender el TV Box y reanudación al encender la pantalla.
- **Inicio silencioso** mediante una actividad transparente que pide el permiso de captura; el diálogo se confirma solo con el servicio de accesibilidad.
- **Captura del perímetro** adaptada a cualquier relación de aspecto (16:9, 21:9, 4:3…), con detección opcional de barras negras.
- **15–60 FPS** y tres calidades de muestreo: Bajo, Medio y Alto.
- **Calibración en vivo**: punto que recorre la tira, contadores por lado, esquina inicial, sentido y corrección de orden de color.
- **Color**: gamma, saturación, suavizado, ganancias RGB, refuerzo de escenas oscuras y compensación de retardo.
- **Efectos**: Pantalla, Color fijo, Arcoíris, Fuego, Océano, Aurora, Respiración, Gradiente, Audio y Flash.
- **Perfiles rápidos**: Cine, Deportes, Música y Noche.
- **Audio reactivo** con 8 bandas calculadas en el TV Box (micrófono).
- **Descubrimiento UDP** del ESP32 y **configuración Wi-Fi** desde el propio TV Box o desde el móvil.
- **Mando web** servido por el TV Box y accesible con un QR.
- **Alexa (opcional)**: la tira aparece como una luz Philips Hue con Espalexa (encendido, brillo y color por voz).

---

## 2. Compilación

### Requisitos

| Herramienta | Versión usada |
|---|---|
| JDK | 17 o superior (probado con 25) |
| Gradle | 9.8.0 (wrapper incluido) |
| Android Gradle Plugin | 9.1.1 (Kotlin integrado) |
| Android SDK | Platform 36.1, Build-Tools 36.0.0 |
| Java target | 17 |

`local.properties` debe apuntar al SDK instalado:

```properties
sdk.dir=C\:\\Users\\<usuario>\\AppData\\Local\\Android\\Sdk
```

### Compilar el APK de depuración

```bat
cd /d "D:\descargas\code AI\SerchAmbilight"
gradlew.bat exportApk
```

`exportApk` compila el APK y deja una copia versionada en `apk/`. Salida:

```
app\build\outputs\apk\debug\SerchAmbilight-v<versionName>.apk
apk\SerchAmbilight-v<versionName>.apk
```

### Instalar en el TV Box

```bat
adb connect <IP_DEL_TV_BOX>:5555
adb install -r "app\build\outputs\apk\debug\SerchAmbilight-v<versionName>.apk"
```

Si el TV Box no tiene depuración ADB, copia el APK por USB y ábrelo con un explorador de archivos.

### Compilar release

```bat
gradlew.bat assembleRelease
```

El APK de release no está firmado con una clave de producción. Añade tu `signingConfig` en `app/build.gradle.kts` antes de distribuirlo.

---

## 3. Primer arranque

1. **Conecta el ESP32** a la tira y enciéndelo. Crea el AP `Ambilight_ESP32` (sin contraseña) en `192.168.4.1`.
2. Abre **SerchAmbilight → Wi-Fi ESP32**:
   - Conecta el TV Box (o el móvil) a la red `Ambilight_ESP32`; el QR del panel izquierdo lo hace automáticamente en el teléfono.
   - Pulsa **Escanear redes**, elige tu red de **2.4 GHz**, escribe la contraseña y el total de LEDs.
   - Pulsa **Guardar y conectar**. Cuando el estado pase a **Conectado**, vuelve a conectar el TV Box a tu Wi-Fi normal.
3. En **Principal**, pulsa **Buscar ESP32** si no aparece solo. La IP se guarda al descubrirlo.
4. Pulsa **INICIAR CAPTURA** y acepta el diálogo de captura de pantalla.
5. Opcional pero recomendado:
   - **Configuración → Accesibilidad**: activa `SerchAmbilight · auto-permiso` para que el diálogo se confirme solo.
   - **Configuración → Permitir inicio en segundo plano**: concede “Mostrar sobre otras apps” (necesario en Android 10+ para arrancar sin mando).
   - **Configuración → Batería**: elige “Sin restricciones”.

> El TV Box debe estar en la **misma red Wi-Fi** que el ESP32 para enviar UDP al puerto `4210`.

---

## 4. Uso

### Pestaña Principal

- Vista previa del perímetro con los colores reales.
- Estado del ESP32, LEDs, FPS y modo.
- **INICIAR CAPTURA** (pide permiso o reanuda la captura) y **APAGAR / ENCENDER LUCES** una vez sincronizando. Si el efecto activo no es **Pantalla**, el botón enciende el efecto sin pedir permiso de captura.
- **SINCRONIZAR / DETENER** controla sólo la captura; el servicio y el mando web siguen vivos.
- La notificación fija incluye **Detener**: apaga las luces, cierra el servicio y desarma el vigilante de autoarranque hasta que vuelvas a abrir la app.
- Accesos rápidos a calibración, Wi-Fi del ESP32, mando QR y búsqueda del ESP32.

### Pestaña Efectos

- Perfiles Cine, Deportes, Música y Noche.
- Rejilla de efectos. Los efectos de color los dibuja el ESP32; **Audio** se calcula en el TV Box y se envía por UDP.
- Brillo, velocidad, sensibilidad de audio y color.

### Pestaña Configuración

- IP y puerto UDP del ESP32.
- Contadores de LEDs por lado, **Inicio** (esquina del primer LED), **Dirección** (hacia dónde sale la tira) y corrección de orden de color. Un resumen en texto indica el recorrido, por ejemplo «La tira empieza en Inf. der. y sigue ↑ arriba (por derecha)».
- Gamma, saturación, suavizado, FPS, calidad, barras negras, ganancias RGB, refuerzo de escenas oscuras y retardo. La calidad de muestreo se aplica al iniciar la próxima captura. La detección de barras sólo recorta bandas realmente negras, para no confundir escenas oscuras con letterbox.
- Autoarranque, inicio silencioso, apagado con la pantalla, mando web y su puerto. El autoarranque sólo pide captura si el efecto guardado es **Pantalla**; con un efecto del ESP32 arranca directamente en ese efecto.
- Accesos a accesibilidad, batería y superposición.

### Calibración en vivo

Abre **Calibrar LEDs**. El punto blanco recorre la tira en el mismo orden en que la app envía los LEDs.

- Ajusta **Arriba / Derecha / Abajo / Izquierda** hasta que el punto coincida con la instalación física. Si el total supera 1500 LEDs, el control se detiene en el máximo permitido.
- Cambia **Inicio** y **Dirección** si el recorrido empieza en otro sitio. La vista previa marca el LED 0 con un aro y dibuja una flecha con el sentido real, y el patrón de instalación se muestra al abrir la calibración.
- Usa **Patrón de instalación**: rojo = izquierda, verde = arriba/abajo, azul = derecha; el LED 0 va en blanco y el degradado avanza en el orden físico. El patrón se reenvía cada segundo para que el ESP32 no lo apague por inactividad.
- Si el rojo y el verde salen intercambiados, cambia la **corrección de color**. Déjala en `RGB` para una WS2812B estándar: el firmware ya aplica `COLOR_ORDER GRB`.

### Mando web

En **Principal → Mando QR**, escanea el código con el móvil. El móvil debe estar en la misma Wi-Fi que el TV Box. Desde la página puedes encender/apagar, cambiar brillo, velocidad, efecto, color, perfiles, calibrar contadores y lanzar pruebas. Las pruebas se muestran 1,5 s y después vuelve el efecto activo.

Si el puerto `8080` está ocupado, cámbialo en **Configuración → Puerto del mando web**.

### Alexa (opcional)

El firmware puede anunciarse en Alexa como una luz Philips Hue usando [Espalexa](https://github.com/Aircoookie/Espalexa). Viene activado con `#define ENABLE_ALEXA 1` al principio de `esp32/sketch_oct22a.ino` y funciona a la vez que el modo Pantalla y el portal del ESP32.

1. Instala la librería en Arduino IDE: **Herramientas → Administrar bibliotecas**, busca **Espalexa** (Christian Schwinne) e instálala. También sirve `arduino-cli lib install Espalexa`.
2. Placa **ESP32C3 Dev Module**, Flash 4 MB, partición por defecto y **USB CDC On Boot: Enabled** (para el monitor serie del Super Mini). Los datos de la tira van en **GPIO 21**.
3. Flashea y conecta el ESP32 a la Wi-Fi de **2,4 GHz** (el C3 no tiene 5 GHz). El portal del ESP32 sigue en el puerto **80**; Espalexa comparte ese servidor y añade `/description.xml`, `/espalexa` y la API `/api/...`. El mando web de la app es otro servidor, en el puerto 8080 del TV Box.
4. En la app de Alexa: **Dispositivos → + → Añadir dispositivo → Otro → Detectar dispositivo**. Debe aparecer **Tira TV**; puedes renombrarla.
5. Prueba: «Alexa, enciende la tira», «Alexa, pon la tira al 30 %», «Alexa, pon la tira en rojo».

Comportamiento:

- Encendido, apagado y brillo se aplican siempre, también mientras la TV envía imagen.
- El color por voz cambia a **color fijo**. Si el TV Box sigue enviando fotogramas, el siguiente vuelve al modo Pantalla; para que el color se quede, detén la captura en la app.
- El apagado por Alexa se mantiene aunque sigan llegando fotogramas, porque el firmware los ignora con `isPowerOn = false`. Un `SET_POWER true` de la app (por ejemplo al desbloquear el móvil) puede volver a encenderla.
- Si no quieres Alexa, pon `#define ENABLE_ALEXA 0`: compila sin la librería y libera unos 26 KB de flash.
- Si el Echo no la descubre, comprueba que esté en la misma red y banda de 2,4 GHz, que el router no tenga **aislamiento de clientes** y que no bloquee **multicast/SSDP** (puerto 1900).
- El nombre anunciado se cambia en `espalexa.addDevice("Tira TV", ...)` antes de flashear.

---

## 5. Protocolo UDP (firmware `PruebaWiFi.ino`)

### Trama de vídeo V2

```
AA 55 02 00 | total BE16 | offset BE16 | count BE16 | last u8 | R G B ...
```

- `total`: número total de LEDs de la tira.
- `offset`: primer LED de este fragmento.
- `count`: LEDs incluidos en este paquete.
- `last`: `1` en el último fragmento.
- La app usa fragmentos de **480 LEDs** (máximo UDP seguro).

### Comandos de texto

| Comando | Uso |
|---|---|
| `DISCOVER` | El ESP32 responde `STATE ip=… power=… brightness=… speed=… mode=… fps=… leds=…` |
| `APP_SYNC power=… bright=… speed=… leds=… mode=… color=…` | Sincroniza el estado completo |
| `SET_POWER true/false` | Enciende o apaga la tira |
| `SET_BRIGHTNESS val=0..100` | Brillo maestro |
| `SET_SPEED val=1..100` | Velocidad de efectos |
| `SET_COLOR r=… g=… b=…` | Color fijo |
| `SET_MODE name=… speed=… color=…` | Efecto del firmware |
| `SET_LED_COUNT top=… right=… bottom=… left=…` | Contadores por lado |
| `SCREEN_START` / `SCREEN_STOP` | Inicio/parada del modo pantalla |
| `TEST_PATTERN …` | Patrones de hardware (la app usa tramas directas) |

Puertos del firmware: **4210** (principal) y **4142** (secundario). La app usa `4210` por defecto.

---

## 6. Estructura del proyecto

```
SerchAmbilight/
├─ app/src/main/
│  ├─ AndroidManifest.xml
│  ├─ java/com/serch/ambilight/
│  │  ├─ AmbilightApp.kt              Application + ConfigStore.init
│  │  ├─ AmbilightConfig.kt           Config, ConfigBus, ConfigStore, Effects, Presets
│  │  ├─ RuntimeState.kt              Estado compartido + RemoteBridge
│  │  ├─ LedMapper.kt                 Mapa del perímetro (esquina/sentido/orden)
│  │  ├─ LedController.kt             UDP V2, LUT de gamma/ganancias, orden de color
│  │  ├─ ScreenSampler.kt             MediaProjection + ImageReader + barras negras
│  │  ├─ AmbilightEngine.kt           Orquestación captura/efectos/UDP
│  │  ├─ EffectRenderer.kt            Efectos locales y audio
│  │  ├─ AudioReactiveSource.kt       Micrófono, 8 bandas Goertzel
│  │  ├─ DeviceDiscovery.kt           Descubrimiento UDP
│  │  ├─ WifiProvisioner.kt           Portal HTTP del ESP32
│  │  ├─ WebRemoteServer.kt           Servidor HTTP ligero
│  │  ├─ RemotePage.kt                HTML/CSS/JS embebido del mando
│  │  ├─ AmbilightService.kt          Servicio en primer plano
│  │  ├─ BootReceiver.kt              Autoarranque
│  │  ├─ CaptureAccessibilityService.kt  Auto-confirmación del permiso
│  │  ├─ CaptureRequestActivity.kt    Petición silenciosa de captura
│  │  ├─ MainActivity.kt              UI de tres pestañas
│  │  ├─ CalibrationActivity.kt       Calibración en vivo
│  │  ├─ ProvisionActivity.kt         Asistente Wi-Fi del ESP32
│  │  ├─ AmbilightPreviewView.kt      Vista del perímetro
│  │  ├─ Ui.kt                        Paleta y componentes
│  │  └─ QrUtil.kt                    QR con ZXing
│  └─ res/
│     ├─ drawable/                    Iconos y fondo
│     ├─ values/                      strings, colors, themes
│     └─ xml/                         accesibilidad y backup
├─ build.gradle.kts
├─ settings.gradle.kts
├─ gradle.properties
├─ gradlew / gradlew.bat
└─ gradle/wrapper/
```

---

## 7. Permisos

| Permiso | Motivo |
|---|---|
| `INTERNET`, `ACCESS_NETWORK_STATE`, `ACCESS_WIFI_STATE`, `CHANGE_WIFI_STATE` | UDP, descubrimiento y portal |
| `NEARBY_WIFI_DEVICES` | Wi-Fi en Android 13+ |
| `RECORD_AUDIO` | Efecto Audio |
| `POST_NOTIFICATIONS` | Notificación del servicio |
| `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_MEDIA_PROJECTION`, `FOREGROUND_SERVICE_DATA_SYNC`, `FOREGROUND_SERVICE_SPECIAL_USE` | Servicio en primer plano |
| `RECEIVE_BOOT_COMPLETED` | Autoarranque |
| `WAKE_LOCK` | Mantener la captura activa |
| `SYSTEM_ALERT_WINDOW` | Permite lanzar la petición de captura desde segundo plano en Android 10+ |
| `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` | Evitar que el sistema mate el servicio |

El servicio de accesibilidad **sólo** pulsa el botón de confirmación del diálogo de MediaProjection. No lee, envía ni modifica ningún otro contenido.

---

## 8. Solución de problemas

### El ESP32 no aparece

- Comprueba que el TV Box y el ESP32 están en la misma red.
- Usa `ping` o el portal `http://192.168.4.1/` para verificar.
- Pulsa **Buscar ESP32**; la app prueba broadcast global, `192.168.4.1` y los broadcast de cada interfaz.
- Si el router aísla clientes (AP isolation), desactívalo.

### La pantalla se ve negra o con DRM

- Algunas apps (Netflix, Disney+, etc.) bloquean la captura por DRM. Es una limitación de Android, no de la app: la imagen protegida se verá en negro.
- **Modo compatible (superposiciones)** sólo ayuda con superposiciones y menús; no evita el DRM.
- Baja la calidad o los FPS si el TV Box va justo.

### La captura se detiene al apagar la pantalla

- Es el comportamiento normal: la app apaga los LEDs y suspende el muestreo.
- Al encender de nuevo, reanuda con el mismo permiso de captura sin volver a preguntar (el `VirtualDisplay` no se destruye).
- Si Android revocó el permiso, abre la app y pulsa **INICIAR CAPTURA**.

### No arranca solo al encender el TV Box

Android 10+ bloquea abrir el diálogo de captura desde segundo plano. Para que el
ambilight arranque solo al encender o desbloquear hace falta **una** de estas dos
exenciones (Android 15 exige además que la ventana de superposición esté visible
en el instante del intento):

- **Mostrar sobre otras apps** (superposición). La app muestra una capa mínima
  justo antes de pedir la captura y otra de 2 % mientras captura. Compruébala con
  **Configuración → Probar superposición**.
- **Servicio de accesibilidad** de SerchAmbilight. Además de permitir el inicio
  en segundo plano, pulsa solo "Iniciar ahora" en el diálogo del sistema.

Comprobaciones:

- Activa **Autoarranque**.
- Desactiva la optimización de batería para SerchAmbilight.
- Si el fabricante bloquea el arranque en segundo plano y no hay ninguna de las
  dos exenciones, abre la app una vez tras encender: la notificación también
  ofrece **Activar captura** para concederla con un toque.
- El vigilante reintenta a los 8 s / 25 s / 75 s tras el arranque, cada 5 minutos
  y a los 4 s / 30 s / 2 min si el sistema mató el proceso. Si pulsaste
  **Detener** en la notificación queda desarmado: abre la app y pulsa **INICIAR**.

### Un reproductor IPTV (Xuper TV, etc.) se ve negro o la tira no reacciona al vídeo

Muchos TV Box reproducen el vídeo en un **plano de vídeo hardware** (decodificador
o *tunneled playback*) que MediaProjection no compone: la captura entrega negro
aunque la app no use DRM y la superposición no basta.

1. Ve a **Configuración → Imagen y color → Fuente de captura**.
2. Elige **Accesibilidad**. Usa la API de captura del servicio de accesibilidad
   (otro camino del sistema que sí suele incluir el plano de vídeo) a ~3 FPS,
   sin diálogo de permiso. Requiere el servicio de accesibilidad activo.
3. Si sigue negro, en el reproductor cambia el decodificador a **software** o
   desactiva la **decodificación por hardware / tunneled playback**.
4. El aviso **"Imagen negra…"** aparece en la app y en la notificación cuando la
   captura lleva 15 s completamente negra.

La fuente Accesibilidad también sirve para que el servicio arranque solo al
encender sin conceder el diálogo de MediaProjection.

### El mando web no abre

- El móvil debe estar en la misma Wi-Fi.
- Comprueba la IP y el puerto que muestra el QR.
- Si el puerto está ocupado, cámbialo en Configuración.

### Colores incorrectos

- Ajusta la **corrección de color** sólo si el rojo y el verde salen intercambiados; el valor por defecto `RGB` es el correcto para tiras WS2812B con el firmware de referencia (`COLOR_ORDER GRB`).
- Usa el **patrón de instalación** en calibración.
- Corrige con las ganancias R/G/B y la gamma.

---

## 9. Notas técnicas

- La app no usa AndroidX ni Compose: sólo el framework Android y `com.google.zxing:core:3.5.3` para los QR. El APK de depuración ronda **1,4 MB**.
- La configuración se publica en memoria (`ConfigBus`) para no leer `SharedPreferences` en cada fotograma.
- El motor corre en su propio `HandlerThread`; la captura usa otro hilo; la UI sólo consulta estado volátil.
- Los efectos de color los renderiza el ESP32. La app sólo renderiza **Audio** y la vista previa.
- La captura usa `ImageReader` a 480/640/800 px de ancho según la calidad elegida al iniciar la sesión; el muestreo del perímetro se hace sobre esa imagen reducida. Cambiar la calidad a mitad de sesión ajusta el muestreo, pero la resolución se fija al crear el `VirtualDisplay` (Android 14+ sólo permite crearlo una vez por permiso).
- El `VirtualDisplay` se conserva al apagar la pantalla o cambiar de efecto: se pausa la entrega de fotogramas en lugar de recrearlo. Así el permiso de captura sigue siendo válido.
- El envío UDP fragmenta en paquetes de 480 LEDs y aplica gamma, ganancias y orden de color antes de enviar.
- Persistencia en tres capas: `START_REDELIVER_INTENT` más `onTaskRemoved` para reabrir el servicio, un `JobScheduler` persistente cada 15 minutos (sobrevive reinicios) y alarmas `setExactAndAllowWhileIdle` que atraviesan Doze. Cada alarma usa su propio `PendingIntent`: con un `requestCode` compartido, `FLAG_UPDATE_CURRENT` anularía las anteriores y sólo quedaría la última programada.

---

## 10. Licencia

Uso personal. Ajusta y comparte libremente; el firmware `esp32/sketch_oct22a.ino` es la referencia del protocolo.

---

## 11. GitHub y actualizaciones desde la app

Repositorio público: `https://github.com/blooderscrew1-alt/SerchAmbilight`

- `apk/SerchAmbilight-v<versionName>.apk`: APK de depuración listo para instalar, con nombre y versión (también se publica como asset de cada release).
- `esp32/sketch_oct22a.ino`: firmware del ESP32-C3. Si lo editas en tu PC, ejecuta `scripts/sync-esp32.ps1` antes de hacer commit.
- `update.json`: versión actual y enlace directo al APK. La app lo consulta al iniciar, al abrir la pestaña principal y como máximo cada 6 horas.

Cuando hay una versión nueva, la app muestra una notificación y una franja naranja arriba: **tócala para abrir la descarga directa desde GitHub**. En Configuración también están los botones **Buscar actualización** y **Versión**. La app no instala sola: el navegador abre el APK y el sistema pide confirmación (hay que permitir "instalar apps desconocidas" una vez).

### Publicar una actualización

1. Subir `versionCode` y `versionName` en `app/build.gradle.kts`. El nombre del APK se deriva solo (`SerchAmbilight-v<versionName>.apk`).
2. `gradlew.bat exportApk --no-daemon --console=plain` (compila y copia a `apk/`).
3. Verificar `apk\SerchAmbilight-vX.Y.Z.apk`.
4. Actualizar `update.json` (mismo `versionCode` y `versionName`; `url` apunta al asset de esa versión: `.../releases/download/vX.Y.Z/SerchAmbilight-vX.Y.Z.apk`).
5. `git add -A && git commit -m "vX.Y.Z" && git push`
6. Crear el release con el APK versionado:

```bat
gh release create vX.Y.Z apk\SerchAmbilight-vX.Y.Z.apk --title "vX.Y.Z" --notes "Cambios..."
```

Cada release publica el APK con la versión en el nombre; `update.json` apunta al archivo exacto de esa versión.
