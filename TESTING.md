# Verificación en el TV Box

Plan de pruebas para validar la app en hardware real. El APK compila y pasa lint,
pero nada de esto se ha podido probar sin un dispositivo conectado.

- APK: `app\build\outputs\apk\debug\SerchAmbilight-v<versionName>.apk`
- Paquete: `com.serch.ambilight`
- Actividad principal: `com.serch.ambilight/.MainActivity`
- Puertos: UDP `4210` (vídeo), `4142` (descubrimiento), web `8080`

## 0. Preparación

```powershell
$adb = "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"
& $adb devices
& $adb install -r "D:\descargas\code AI\SerchAmbilight\app\build\outputs\apk\debug\SerchAmbilight-v<versionName>.apk"
& $adb shell am start -n com.serch.ambilight/.MainActivity
& $adb logcat -c
& $adb logcat | Select-String "ambilight|Ambilight|FATAL|AndroidRuntime"
```

Requisitos previos:

- [ ] ESP32 con `PruebaWiFi.ino` flasheado y tira conectada (WS2812B/WS2811/SK6812).
- [ ] TV Box y ESP32 en la misma red Wi-Fi (2.4 GHz).
- [ ] Total de LEDs por lado conocido y coherente con la tira física.

## 1. Primer arranque y permisos

- [ ] La app abre en horizontal, sin barra de acción, navegable sólo con el mando.
- [ ] **Configuración → Permitir inicio en segundo plano**: se concede "Mostrar sobre otras apps".
- [ ] **Configuración → Accesibilidad**: `SerchAmbilight · auto-permiso` aparece y se activa.
- [ ] **Configuración → Batería**: la app queda como "Sin restricciones".
- [ ] **Configuración → Autoarranque**: activado (por defecto).
- [ ] El foco del mando recorre pestañas y botones; no hay controles inalcanzables.

## 2. Color y calibración (prueba crítica)

Entra en **Calibrar LEDs**. Cada patrón debe encender la tira (la app manda
`SET_POWER true`) y repetirse cada ~1 s.

| Patrón | Resultado esperado |
|---|---|
| **Rojo** | Toda la tira en rojo puro |
| **Verde** | Toda la tira en verde puro |
| **Azul** | Toda la tira en azul puro |
| **Blanco** | Blanco sin dominante de color |
| **Instalación** | Izquierda roja, derecha azul, arriba y abajo verde |
| **LED N** | Sólo el LED N encendido en blanco |

- [ ] Con **Corrección: RGB** (por defecto), rojo/verde/azul son correctos.
- [ ] Si rojo y verde salen intercambiados, **Corrección: GRB** lo arregla.
- [ ] El patrón de instalación respeta esquina inicial y sentido horario.
- [ ] Los LEDs de cada lado coinciden con los contadores configurados (sin huecos ni solapes).
- [ ] El total mostrado (`Total: N LEDs`) coincide con la tira física.
- [ ] Al salir con **GUARDAR Y VOLVER** se restaura el efecto y el estado de energía previos.

## 3. Captura de pantalla

- [ ] **INICIAR** pide permiso de captura y, con accesibilidad activa, se confirma solo.
- [ ] La vista previa muestra el perímetro con colores reales y FPS > 0.
- [ ] Baja **Calidad** a LOW/MEDIUM/HIGH: cambia el detalle (la resolución se fija al iniciar sesión; el resto se aplica al siguiente inicio).
- [ ] **FPS** 15/30/60: el contador de FPS se acerca al valor elegido sin caídas constantes.
- [ ] **Barras negras**: con una película 2.35:1 se recorta el letterbox; con una escena oscura normal no se recorta nada.
- [ ] **SINCRONIZAR / DETENER** detiene la captura pero el servicio y el mando web siguen vivos.
- [ ] Tras **DETENER**, **INICIAR** vuelve a capturar (con o sin diálogo, según el token).

## 4. Pantalla apagada / encendida

- [ ] Con captura activa, apagar la pantalla del TV Box apaga la tira en ~1 s.
- [ ] Al encender, la captura se reanuda **sin** volver a pedir permiso.
- [ ] Desbloquear el equipo también reanuda y lanza el arcoíris de bienvenida.
- [ ] Si se desactiva "apagado con la pantalla", la tira sigue encendida con la pantalla apagada.

## 5. Efectos

- [ ] **Pantalla** exige captura.
- [ ] **Color fijo, Arcoíris, Fuego, Océano, Aurora, Respiración, Gradiente, Flash** se dibujan en el ESP32 y arrancan **sin** pedir permiso de captura.
- [ ] **Audio** usa el micrófono y responde a la sensibilidad configurada.
- [ ] Presets **Cine / Deportes / Música / Noche** cambian efecto, FPS y suavizado de forma visible.
- [ ] Brillo y velocidad se aplican al instante desde la app y desde el mando web.

## 6. Persistencia y vigilante

- [ ] `adb shell am kill com.serch.ambilight` → el servicio vuelve solo en pocos segundos (reintento a los 4 s).
- [ ] `adb shell dumpsys activity services com.serch.ambilight` muestra el servicio vivo.
- [ ] `adb shell dumpsys alarm | Select-String 4214` lista las alarmas del vigilante.
- [ ] `adb shell dumpsys jobscheduler | Select-String -Context 0,2 4213` muestra el job persistente (cada 15 min).
- [ ] Reiniciar el TV Box: con autoarranque activo, el servicio vuelve y (si el efecto es **Pantalla**) aparece el diálogo de captura o se confirma solo.
- [ ] Pulsar **Detener** en la notificación apaga las luces y **desarma** el vigilante: `am kill` ya no lo reinicia.
- [ ] Volver a abrir la app o pulsar **INICIAR** lo rearma.

## 7. Mando web

Con el móvil en la misma Wi-Fi, abre `http://<IP-del-TVBox>:8080` (o escanea el QR de **Mando QR**).

- [ ] La página carga y muestra estado en vivo (IP, LEDs, FPS, modo).
- [ ] Encender/apagar, brillo, velocidad y cambio de efecto funcionan desde el móvil.
- [ ] Los botones de prueba encienden la tira y luego restauran el efecto anterior.

Comprobaciones por HTTP:

```powershell
Invoke-RestMethod "http://<IP>:8080/api/state"
Invoke-RestMethod "http://<IP>:8080/api/cmd?a=test&v=RED"
Invoke-RestMethod "http://<IP>:8080/api/cmd?a=test&v=INSTALL"
Invoke-RestMethod "http://<IP>:8080/api/cmd?a=brightness&v=120"
Invoke-RestMethod "http://<IP>:8080/api/cmd?a=effect&v=RAINBOW"
Invoke-RestMethod "http://<IP>:8080/api/cmd?a=power&v=toggle"
```

- [ ] `/api/state` devuelve JSON y `/api/cmd` responde `{"ok":true}`.
- [ ] Cambiar el puerto en Configuración mueve el mando web al nuevo puerto.

## 8. Wi-Fi del ESP32

- [ ] **Wi-Fi ESP32** detecta el AP `Ambilight_ESP32` en `192.168.4.1`.
- [ ] **Escanear redes** lista redes 2.4 GHz (las de 5 GHz no aparecen).
- [ ] **Guardar y conectar** envía credenciales y el ESP32 se reinicia en la red nueva.
- [ ] Al volver a la Wi-Fi normal, **Buscar ESP32** encuentra la IP y la guarda.
- [ ] Con IP incorrecta, el estado muestra error y no se queda "conectado" en falso.

## 9. Casos límite y errores esperados

- [ ] Contenido **DRM** (Netflix/Disney+): la captura sale negra; es limitación del sistema, no un fallo de la app.
- [ ] Algunos reproductores con overlay protegido pueden no capturarse; probar **modo compatibilidad** en Configuración (requiere reiniciar la captura).
- [ ] Si se corta la Wi-Fi, la tira se apaga a los 3 s (watchdog del firmware) y la app reconecta al volver la red.
- [ ] Cambiar contadores de LEDs por encima de 1500 se recorta al máximo permitido.
- [ ] Con el ESP32 apagado, la app no se bloquea y sigue reintentando.

## 10. Registro de resultados

| # | Prueba | Resultado | Notas |
|---|---|---|---|
| 1 | Permisos e inicio | | |
| 2 | Patrones y corrección de color | | |
| 3 | Captura y calidad | | |
| 4 | Pantalla apagada/encendida | | |
| 5 | Efectos | | |
| 6 | Persistencia (am kill / reinicio) | | |
| 7 | Mando web | | |
| 8 | Wi-Fi ESP32 | | |
| 9 | Casos límite | | |

Guarda el `logcat` de cualquier fallo:

```powershell
& $adb logcat -d | Select-String "ambilight|Ambilight|FATAL|AndroidRuntime" > "D:\descargas\code AI\SerchAmbilight\logcat.txt"
```
