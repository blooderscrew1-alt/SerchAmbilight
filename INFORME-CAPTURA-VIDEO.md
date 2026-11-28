# Captura de vídeo en apps que no usan TextureView (proyector Fengmi/Peppa)

Fecha: 2026-11-16 · Equipo: `192.168.1.18:5555` · Xiaomi Peppa Series Projector · Android 9 (SDK 28) · Amlogic

## Resumen

1. **No se pueden conceder privilegios de sistema en esta unidad.** Es un build `user`
   de producción: bootloader bloqueado (`ro.boot.flash.locked=1`), verified boot `green`,
   `ro.secure=1`, `ro.debuggable=0`, SELinux `Enforcing`, `/system` y `/vendor` de solo
   lectura, sin `su` y con `adb root` rechazado. Las apps privilegiadas se instalan en
   `/system/priv-app` o se firman con la clave del fabricante; ninguna de las dos cosas
   está al alcance sin root o sin la clave privada de Fengmi.

2. **Aunque se pudiera, no arreglaría el problema.** La causa no son superficies
   protegidas ni permisos que falten: en este proyector el vídeo decodificado por
   hardware se compone en el **plano de vídeo de Amlogic**, fuera de SurfaceFlinger.
   La captura (MediaProjection y `screencap`) lee el plano OSD, donde el vídeo
   simplemente no está: sale negro. No hay nada "seguro" que desbloquear.

3. **Lo que sí funciona (verificado):** reproductores que componen el vídeo por GPU,
   como **VLC**. La solución práctica es forzar **decodificación por software** en el
   reproductor que uses. Si la app no ofrece esa opción, no se puede capturar en este
   firmware.

---

## 1. Estado del equipo (evidencia)

```
ro.build.fingerprint = Fengmi/peppa/peppa:9/PPR1.180610.011/3.0.2.3627:user/release-keys
ro.build.type        = user
ro.secure            = 1
ro.debuggable        = 0
ro.boot.flash.locked = 1
ro.boot.verifiedbootstate = green
getenforce           = Enforcing
mount /system        = ro
adb root             -> "adbd cannot run as root in production builds"
```

- No hay binarios `su` ni gestor de root instalado.
- `/system` y `/vendor` son de solo lectura y no se pueden remontar sin root.
- `com.spocky.projengmenu` (menú de ingeniería) menciona root/Magisk pero **no** lo
  proporciona: solo muestra avisos de "[Root required]".

## 2. Por qué los permisos no se pueden conceder

```
android.permission.CAPTURE_VIDEO_OUTPUT:        prot=signature|privileged, INSTALLED
android.permission.CAPTURE_SECURE_VIDEO_OUTPUT: prot=signature|privileged, INSTALLED
android.permission.CAPTURE_AUDIO_OUTPUT:        prot=signature|privileged, INSTALLED
```

- `pm grant` solo funciona con permisos `dangerous`/`development`; estos son
  `signature|privileged`, así que `pm grant` falla siempre.
- Instalar como privilegiada exige escribir en `/system/priv-app` (necesita root).
- Firmar con la clave de plataforma exige la clave privada del fabricante. La clave
  pública de AOSP **no** sirve:

  | Certificado | SHA-256 |
  |---|---|
  | `platform.x509.pem` público de AOSP | `c8a2e9bccf597c2fb6dc66bee293fc13f2fc47ec77bc6b2b0d52c11f51192ab8` |
  | Certificado de plataforma del proyector | `f8f9cb296d17ebf36eb49c36fb3b49a7484bffccaeace9bd1b11762ef884b6a8` |

  Son distintos, así que una APK firmada con la clave pública de AOSP no obtiene
  permisos `signature` en este equipo.

- Se revisó `dumpsys package` completo: **ninguna app instalada** solicita
  `CAPTURE_SECURE_VIDEO_OUTPUT`. Solo lo tiene el uid 1000 (`android.uid.system`).
  `com.fengmi.testsuite` corre como `android.uid.system` (uid 1000) y por tanto sí
  tendría el permiso, pero solo expone `LunchActivity`; no hay servicio, receptor ni
  proveedor exportado que permita usarlo como puente.

## 3. La causa real: plano de vídeo hardware de Amlogic

Pruebas con el mismo fichero (`/system/media/test.mp4`, servido por HTTP local) y
captura con `screencap` (misma ruta que usa MediaProjection):

| App | Decodificación | Captura (RGB medio) |
|---|---|---|
| VLC | GL / software | `96,119,136` — **se ve el vídeo** |
| Reproductor del sistema (`cn.formovie.fengos.videoplayer`) | hardware | `2,0,2` — negro |
| SmartTube (`org.smarttube.stable`) en reproducción | hardware (ExoPlayer) | `2,0,2` — negro |

Y en `dumpsys SurfaceFlinger`, durante la reproducción:

```
PrimaryHotplug: N    SecureLayer: N      <- no hay capas seguras
VideoProcessor: Y
PipelineConfig: 2
```

- `SecureLayer: N` demuestra que **no hay capas protegidas** en juego. El flag
  `isSecure=1` que aparece en `dumpsys display` es el flag estático del display
  ("admite búferes protegidos"), no contenido seguro activo.
- El volcado de capas de SurfaceFlinger solo lista capas OSD (la interfaz). El vídeo
  no aparece como capa porque el decodificador Amlogic escribe directamente en el
  plano de vídeo (nodos `/dev/amvideo`, `/dev/video_composer.*`, `/dev/videotunnel`).
- Por eso la captura devuelve negro justo donde está el vídeo y sí devuelve la
  interfaz (controles, menús, subtítulos): los LEDs "solo ven la interfaz".

**Consecuencia:** `CAPTURE_SECURE_VIDEO_OUTPUT` no cambiaría nada aquí. El problema no
es un permiso, es que los píxeles del vídeo nunca llegan al framebuffer que se captura.

## 4. Qué funciona y qué no

### Funciona
- **VLC** (vout OpenGL): capturable, verificado.
- Reproductores que decodifican en software y suben el frame a una textura GL.
- Kodi con aceleración de vídeo desactivada (misma razón).

### No funciona
- Cualquier app que use decodificación hardware con salida directa al plano de vídeo:
  reproductor del sistema, SmartTube, la mayoría de apps IPTV con ExoPlayer/SurfaceView.
- Forzar composición GPU con una ventana superpuesta (lo que ya hace la opción
  "forzar superposición" de SerchAmbilight): el plano de vídeo es independiente del
  OSD, así que la ventana no lo trae a la captura.

### Única vía con privilegios (teórica, requiere root)
Con root se podría escribir un helper nativo que abra `/dev/video_composer.*` (VFM),
lea el frame actual del plano de vídeo y lo mezcle con la captura del OSD. Es código
específico de Amlogic, frágil y **este equipo no tiene root**, así que no es una opción
realista hoy.

## 5. Cambios aplicados en SerchAmbilight

- `AmbilightEngine.kt` → `watchForBlackFrame()`: el aviso de imagen negra ahora explica
  la causa real y la solución (decodificación por software / VLC) en lugar de sugerir
  permisos o superficies protegidas. Se mantiene el aviso cada 90 s mientras la captura
  siga negra y se limpia al recuperar imagen.

## 6. Comandos reproducibles

```bash
# Comprobar que no hay root
adb shell getprop ro.build.type          # user
adb shell getprop ro.boot.flash.locked   # 1
adb shell adb root                       # falla en builds user

# Nivel de protección de los permisos
adb shell dumpsys package | grep -A3 CAPTURE_SECURE_VIDEO_OUTPUT

# Capas seguras / plano de vídeo durante la reproducción
adb shell dumpsys SurfaceFlinger | grep -E "SecureLayer|VideoProcessor|Display 0 HWC layers"

# Comparar capturas (VLC vs reproductor hardware)
adb shell screencap -p /sdcard/shot.png && adb pull /sdcard/shot.png
ffmpeg -i shot.png -vf "crop=600:400:660:340,scale=1:1" -f rawvideo -pix_fmt rgb24 -
```

## 7. Recomendación

1. Para ver los LEDs reaccionar al vídeo, usa **VLC** o activa **decodificación por
   software** en el reproductor (VLC: *Preferencias → Vídeo → Aceleración por hardware:
   desactivada*; SmartTube y apps basadas en ExoPlayer/mpv suelen tener una opción
   equivalente).
2. Si la app no permite desactivar la decodificación hardware, no hay forma de
   capturarla en este firmware: ni permisos de sistema ni MediaProjection lo cambian.
3. Los privilegios de sistema solo serían alcanzables con una imagen firmada por Fengmi
   o desbloqueando el bootloader e instalando root; ambas cosas están bloqueadas en
   esta unidad y, además, no resolverían el plano de vídeo.
