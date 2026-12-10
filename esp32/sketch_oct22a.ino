#include <WiFi.h>
#include <WiFiUdp.h>
#include <WebServer.h>
#include <DNSServer.h>
#include <Preferences.h>
#include <FastLED.h>
#include <esp_task_wdt.h>

// ---- Alexa (opcional) ------------------------------------------------
// 1 = la tira aparece en Alexa como una luz Philips Hue (encendido, brillo
// y color). Requiere la librería Espalexa de Aircoookie y un Echo real en la
// misma red Wi-Fi de 2.4 GHz. Ponlo a 0 si no lo usas.
#define ENABLE_ALEXA 1
#if ENABLE_ALEXA
#define ESPALEXA_MAXDEVICES 1
#include <Espalexa.h>
#endif

// ================= CONFIGURACIÓN DE HARDWARE =================
// FastLED Nativo: WS2811 / WS2812B / SK6812 en GPIO 21 con renderizado ultra-rápido (< 1ms).
#define LED_PIN       21        // Pin de datos para ESP32 (GPIO 21)
#define MAX_LEDS      1500     // Capacidad máxima de LEDs (Soporte extendido para tiras largas)
#define LED_TYPE      WS2811   // O WS2812B (Para tiras de 12V WS2811: 1 CI/chip controla 3 LEDs físicos)
#define COLOR_ORDER   GRB      // Orden de color de la tira (GRB / RGB)
#define PRIMARY_PORT  4210     // Puerto UDP principal Serch LED
#define SECONDARY_PORT 4142    // Puerto UDP secundario
#define WDT_TIMEOUT_S  30      // Watchdog timeout en segundos
#define HEAP_MIN_FREE  20000   // Reiniciar si heap libre cae por debajo de 20 KB
#define WIFI_RECONNECT_INTERVAL 5000 // Reintentar WiFi cada 5s si está desconectado

CRGB leds[MAX_LEDS];
WiFiUDP udp1;
WiFiUDP udp2;
WebServer server(80);
DNSServer dnsServer;
Preferences prefs;

#if ENABLE_ALEXA
// Espalexa comparte el WebServer del portal: sólo puede haber un servidor en
// el puerto 80. Se arranca cuando hay IP de la red (no en modo AP).
Espalexa espalexa;
bool alexaStarted = false;
uint32_t lastAlexaAttempt = 0;
#endif

const byte DNS_PORT = 53;
IPAddress apIP(192, 168, 4, 1);
IPAddress netMsk(255, 255, 255, 0);

// ================= VARIABLES =================
String wifi_ssid = "";
String wifi_pass = "";
bool isPowerOn = true;
uint8_t masterBrightness = 255;
uint8_t animationSpeed = 50;   // 1 a 100

// Modos:
// 0: SCREEN (Captura de pantalla en tiempo real)
// 1: STATIC_COLOR (Color sólido)
// 2: RAINBOW (Arcoíris dinámico)
// 3: FIRE (Efecto fuego reactivo)
// 4: OCEAN (Océano)
// 5: AURORA (Aurora boreal)
// 6: BREATHING (Respiración)
// 7: GRADIENT (Gradiente móvil)
// 8: FLASH (Estroboscópico)
uint8_t currentEffect = 0; 

CRGB solidColor = CRGB::White;
uint32_t lastPacketTime = 0;
// Marca del último apagado: evita que un APP_SYNC rezagado vuelva a encender
// la tira justo después de recibir SET_POWER false / SCREEN_STOP.
uint32_t lastPowerOffAt = 0;
uint32_t bootCount = 0;
uint32_t lastFpsCalc = 0;
uint32_t lastBeaconTime = 0;
uint16_t fpsCounter = 0;
uint16_t currentFps = 0;
int activeTotalLeds = 96;

// Identidad del dispositivo. Se genera del ID de silicio y se guarda en
// Preferences para que la app pueda distinguir dos ESP32 en la misma red.
String deviceIdStr = "";
String deviceNameStr = "";

uint8_t packetBuffer[2049]; // +1 byte para poder cerrar la cadena con '\0' sin desbordar

// Variables de recuperación WiFi
uint32_t lastWifiReconnectAttempt = 0;
uint32_t lastHeapCheck = 0;
bool wifiWasConnected = false;

// Búfer para efecto fuego
byte heat[MAX_LEDS];

// ================= ESTADO DEL ESCANEO WI-FI =================
// El escaneo se hace de forma ASÍNCRONA para no bloquear el servidor web
// ni tumbar el punto de acceso mientras el móvil/PC está conectado.
enum ScanState { SCAN_IDLE, SCAN_RUNNING, SCAN_READY };
ScanState scanState = SCAN_IDLE;
uint32_t scanStartedAt = 0;
uint8_t scanStartAttempts = 0;

// ================= PROTOTIPOS =================
void setupWiFi();
void handleRoot();
void handleScan();
void handleConnect();
void handleForget();
void handleStatus();
void handleNotFound();
#if ENABLE_ALEXA
void alexaChanged(EspalexaDevice* d);
#endif
void processUdpSocket(WiFiUDP &socket, int portNum);
void sendBeacon();
void renderEffects();
void updateLedCount(int newCount);
void parseModeString(String modeStr);
String jsonEscape(const String &s);
String makeDeviceId();
String sanitizeDeviceName(const String &raw);

void setup() {
  bootCount++;
  Serial.begin(115200);
  delay(400);
  Serial.println("\n==========================================");
  Serial.println("  AMBILIGHT ESP32 (FastLED Serch LED)");
  Serial.println("==========================================");

  // 1. Cargar preferencias guardadas
  prefs.begin("ambilight", false);
  wifi_ssid = prefs.getString("ssid", "");
  wifi_pass = prefs.getString("pass", "");
  activeTotalLeds = prefs.getInt("leds", 96);
  if (activeTotalLeds > MAX_LEDS || activeTotalLeds <= 0) activeTotalLeds = 96;

  deviceIdStr = prefs.getString("id", "");
  if (deviceIdStr.length() == 0) {
    deviceIdStr = makeDeviceId();
    prefs.putString("id", deviceIdStr);
  }
  deviceNameStr = sanitizeDeviceName(prefs.getString("name", ""));
  prefs.putString("name", deviceNameStr);

  Serial.printf("[Config] LEDs activos: %d\n", activeTotalLeds);
  Serial.printf("[Config] ID ESP32: %s · Nombre: %s\n", deviceIdStr.c_str(), deviceNameStr.c_str());

  // 2. Inicializar FastLED
  FastLED.addLeds<LED_TYPE, LED_PIN, COLOR_ORDER>(leds, MAX_LEDS);
  FastLED.setBrightness(masterBrightness);

  // Señal visual de inicio: Azul -> Verde
  fill_solid(leds, min(30, activeTotalLeds), CRGB::Blue);
  FastLED.show();

  // 2.5. Watchdog timer: auto-reinicio si el ESP32 se cuelga
#if ESP_ARDUINO_VERSION_MAJOR >= 3
  esp_task_wdt_config_t wdt_config = {
    .timeout_ms = WDT_TIMEOUT_S * 1000,
    .idle_core_mask = 0,
    .trigger_panic = true
  };
  esp_task_wdt_init(&wdt_config);
#else
  esp_task_wdt_init(WDT_TIMEOUT_S, true);  // panic = true → reinicia el chip
#endif
  esp_task_wdt_add(NULL);                  // alimenta la tarea principal (loop)

  // 3. Wi-Fi
  setupWiFi();

  // 4. Servidor Web y Portal Cautivo
  server.on("/", handleRoot);
  server.on("/scan", handleScan);
  server.on("/connect", handleConnect);
  server.on("/save", handleConnect);
  server.on("/forget", handleForget);
  server.on("/status", handleStatus);
  server.on("/generate_204", handleRoot);
  server.on("/gen_204", handleRoot);
  server.on("/ncsi.txt", handleRoot);
  server.on("/hotspot-detect.html", handleRoot);
  server.onNotFound(handleNotFound);
  server.begin();

#if ENABLE_ALEXA
  // Se registra aquí; Espalexa arranca en loop() cuando haya IP de la red.
  // El nombre se puede cambiar después desde la app de Alexa.
  espalexa.addDevice("Tira TV", alexaChanged, EspalexaDeviceType::color,
                     isPowerOn ? masterBrightness : 0);
#endif

  // 5. Iniciar puertos UDP (FastLED 4210 / 4142)
  udp1.begin(PRIMARY_PORT);
  udp2.begin(SECONDARY_PORT);
  Serial.printf("Sockets UDP listos: %d (FastLED Principal), %d (Aux)\n", PRIMARY_PORT, SECONDARY_PORT);

  fill_solid(leds, 30, CRGB::Green);
  FastLED.show();
  delay(300);
  fill_solid(leds, activeTotalLeds, CRGB::Black);
  FastLED.show();
}

void loop() {
  // Alimenta el watchdog cada iteración
  esp_task_wdt_reset();

  // Monitoreo de heap: reiniciar si queda muy poca memoria libre
  if (millis() - lastHeapCheck > 10000) {
    lastHeapCheck = millis();
    uint32_t freeHeap = ESP.getFreeHeap();
    Serial.printf("[Heap] Libre: %u bytes\n", freeHeap);
    if (freeHeap < HEAP_MIN_FREE) {
      Serial.println("[Heap] Memoria crítica. Reiniciando...");
      delay(100);
      ESP.restart();
    }
  }

  // Reconexión WiFi activa si se perdió la conexión
  if (wifi_ssid.length() > 0 && WiFi.status() != WL_CONNECTED) {
    if (millis() - lastWifiReconnectAttempt > WIFI_RECONNECT_INTERVAL) {
      lastWifiReconnectAttempt = millis();
      Serial.println("[WiFi] Intentando reconectar...");
      WiFi.disconnect(false);
      delay(100);
      WiFi.begin(wifi_ssid.c_str(), wifi_pass.c_str());
    }
  }

  dnsServer.processNextRequest();
#if ENABLE_ALEXA
  // Espalexa necesita una IP de la red local para unirse al multicast SSDP.
  // Hasta que el portal esté conectado, el servidor del portal se atiende solo.
  if (!alexaStarted && WiFi.status() == WL_CONNECTED &&
      (lastAlexaAttempt == 0 || millis() - lastAlexaAttempt > 3000)) {
    lastAlexaAttempt = millis();
    alexaStarted = espalexa.begin(&server);
    // Espalexa reemplaza onNotFound con su propio 404. Recuperamos el del
    // portal, que reenvía las llamadas /api/... de Alexa a Espalexa.
    server.onNotFound(handleNotFound);
    Serial.printf("[Alexa] Espalexa %s\n", alexaStarted ? "listo" : "no pudo iniciar");
  }
  if (alexaStarted) espalexa.loop();
  else server.handleClient();
#else
  server.handleClient();
#endif

  // Vigila el escaneo asíncrono sin bloquear el portal
  if (scanState == SCAN_RUNNING) {
    int16_t scanResult = WiFi.scanComplete();
    if (scanResult == WIFI_SCAN_RUNNING) {
      if (millis() - scanStartedAt > 15000) {
        Serial.println("[WiFi] Escaneo agotado (timeout)");
        WiFi.scanDelete();
        WiFi.setAutoReconnect(true);
        scanState = SCAN_IDLE;
      }
    } else {
      // Escaneo terminado (o fallido): la lista queda lista para /scan
      WiFi.setAutoReconnect(true);
      scanState = SCAN_READY;
      Serial.printf("[WiFi] Escaneo terminado: %d redes\n", (int)scanResult);

      // Reanuda el intento de conexión con la red guardada que cancelamos al escanear
      if (scanResult >= 0 && wifi_ssid.length() > 0 && WiFi.status() != WL_CONNECTED) {
        WiFi.begin(wifi_ssid.c_str(), wifi_pass.c_str());
      }
    }
  }

  // Procesar paquetes UDP: Protocolo Nativo FastLED (4210 / 4142)
  processUdpSocket(udp1, PRIMARY_PORT);
  processUdpSocket(udp2, SECONDARY_PORT);

  // Beacon cada 1.5 segundos
  if (millis() - lastBeaconTime > 1500) {
    lastBeaconTime = millis();
    sendBeacon();
  }

  // Renderizado de efectos dinámicos (cuando NO esté en captura de pantalla)
  if (isPowerOn && currentEffect != 0) {
    renderEffects();
  }

  // Medidor de FPS
  if (millis() - lastFpsCalc >= 1000) {
    currentFps = fpsCounter;
    fpsCounter = 0;
    lastFpsCalc = millis();
  }

  // Timeout de seguridad: si la TV deja de enviar tramas, apagar la tira y
  // marcar el apagado para que no se reactive con un paquete atrasado.
  if (currentEffect == 0 && isPowerOn && lastPacketTime != 0 && (millis() - lastPacketTime > 5000)) {
    isPowerOn = false;
    lastPowerOffAt = millis();
    lastPacketTime = 0;
    fill_solid(leds, MAX_LEDS, CRGB::Black);
    FastLED.show();
  }
}

#if ENABLE_ALEXA
// Alexa emula una luz Philips Hue.
// - Encendido/apagado y brillo se aplican siempre, incluso en modo pantalla.
// - El color pasa a modo color sólido. Si el TV Box sigue enviando fotogramas,
//   el siguiente frame vuelve al modo pantalla: para usar colores por voz,
//   pausa el ambilight en la app.
void alexaChanged(EspalexaDevice* d) {
  if (d == nullptr) return;
  const uint8_t value = d->getValue();   // 0 = apagado, 1..255 = brillo
  const EspalexaDeviceProperty prop = d->getLastChangedProperty();
  Serial.printf("[Alexa] value=%u prop=%u rgb=%u,%u,%u\n",
                value, (unsigned)prop, d->getR(), d->getG(), d->getB());

  if (value == 0) {
    isPowerOn = false;
    lastPowerOffAt = millis();
    if (currentEffect == 0) lastPacketTime = 0;
    fill_solid(leds, MAX_LEDS, CRGB::Black);
    FastLED.show();
    return;
  }

  masterBrightness = value;
  FastLED.setBrightness(masterBrightness);

  if (prop == EspalexaDeviceProperty::hs || prop == EspalexaDeviceProperty::xy) {
    solidColor = CRGB(d->getR(), d->getG(), d->getB());
    currentEffect = 1;
    lastPacketTime = 0;
  }

  // Si la TV no está enviando imagen (o hay un efecto local), muestra algo.
  const bool framesActive = (currentEffect == 0) && lastPacketTime != 0 &&
                            (millis() - lastPacketTime < 5000);
  if (!framesActive) {
    if (currentEffect == 0) currentEffect = 1;
    fill_solid(leds, activeTotalLeds, solidColor);
  }

  isPowerOn = true;
  lastPowerOffAt = 0;
  FastLED.show();
}
#endif

// ================= ENVÍO DE TELEMETRÍA (BEACON) =================
void sendBeacon() {
  if (WiFi.status() == WL_CONNECTED) {
    String modeName = "SCREEN";
    switch (currentEffect) {
      case 1: modeName = "STATIC_COLOR"; break;
      case 2: modeName = "RAINBOW"; break;
      case 3: modeName = "FIRE"; break;
      case 4: modeName = "OCEAN"; break;
      case 5: modeName = "AURORA"; break;
      case 6: modeName = "BREATHING"; break;
      case 7: modeName = "GRADIENT"; break;
      case 8: modeName = "FLASH"; break;
    }

    String beacon = "BEACON isConnected=true ip=" + WiFi.localIP().toString() +
                    " power=" + String(isPowerOn ? "true" : "false") +
                    " brightness=" + String(map(masterBrightness, 0, 255, 0, 100)) +
                    " speed=" + String(animationSpeed) +
                    " mode=" + modeName +
                    " leds=" + String(activeTotalLeds) +
                    " fps=" + String(currentFps) +
                    " id=" + deviceIdStr +
                    " name=" + deviceNameStr;

    IPAddress bcastIp(255, 255, 255, 255);
    udp1.beginPacket(bcastIp, PRIMARY_PORT);
    udp1.write((const uint8_t*)beacon.c_str(), beacon.length());
    udp1.endPacket();
  }
}

// ================= MANEJADOR DE EVENTOS WI-FI =================
void WiFiEvent(WiFiEvent_t event) {
  switch (event) {
    case ARDUINO_EVENT_WIFI_STA_GOT_IP:
      Serial.printf("[WiFi] Conectado. IP: %s\n", WiFi.localIP().toString().c_str());
      wifiWasConnected = true;
      break;
    case ARDUINO_EVENT_WIFI_STA_DISCONNECTED:
      Serial.println("[WiFi] Desconectado. Se reintentará automáticamente.");
      wifiWasConnected = false;
      break;
    default:
      break;
  }
}

// ================= CONFIGURACIÓN WI-FI =================
void setupWiFi() {
  WiFi.onEvent(WiFiEvent);
  WiFi.mode(WIFI_AP_STA);
  WiFi.setAutoReconnect(true);
  WiFi.setSleep(false);   // Más estable para el AP + escaneo + UDP

  WiFi.softAPConfig(apIP, apIP, netMsk);
  WiFi.softAP("Ambilight_ESP32");

  dnsServer.start(DNS_PORT, "*", apIP);

  if (wifi_ssid.length() > 0) {
    Serial.printf("Conectando a Wi-Fi '%s'...\n", wifi_ssid.c_str());
    WiFi.begin(wifi_ssid.c_str(), wifi_pass.c_str());

    uint32_t start = millis();
    while (WiFi.status() != WL_CONNECTED && millis() - start < 8000) {
      delay(250);
      Serial.print(".");
    }

    if (WiFi.status() == WL_CONNECTED) {
      Serial.print("\n¡CONECTADO AL ROUTER! IP Asignada: ");
      Serial.println(WiFi.localIP());
      sendBeacon();
    } else {
      Serial.println("\nNo se pudo conectar a la red guardada.");
      // Detiene el intento de conexión: mientras el STA está "connecting",
      // el escaneo del portal falla con -2 y el AP pierde estabilidad.
      WiFi.setAutoReconnect(false);
      WiFi.disconnect(false);
      Serial.println("Modo configuración: escanea y elige otra red en el portal.");
    }
  }
}

// ================= PARSER DE MODOS =================
void parseModeString(String modeStr) {
  modeStr.toUpperCase();
  lastPacketTime = 0;
  if (modeStr.indexOf("SCREEN") != -1 || modeStr == "0") {
    currentEffect = 0;
    lastPacketTime = millis();
  } else if (modeStr.indexOf("STATIC_COLOR") != -1 || modeStr.indexOf("COLOR") != -1 || modeStr == "1") {
    currentEffect = 1;
    if (isPowerOn) {
      fill_solid(leds, activeTotalLeds, solidColor);
      FastLED.show();
    }
  } else if (modeStr.indexOf("RAINBOW") != -1 || modeStr == "2") {
    currentEffect = 2;
  } else if (modeStr.indexOf("FIRE") != -1 || modeStr == "3") {
    currentEffect = 3;
  } else if (modeStr.indexOf("OCEAN") != -1 || modeStr == "4") {
    currentEffect = 4;
  } else if (modeStr.indexOf("AURORA") != -1 || modeStr == "5") {
    currentEffect = 5;
  } else if (modeStr.indexOf("BREATHING") != -1 || modeStr == "6") {
    currentEffect = 6;
  } else if (modeStr.indexOf("GRADIENT") != -1 || modeStr == "7") {
    currentEffect = 7;
  } else if (modeStr.indexOf("FLASH") != -1 || modeStr == "8") {
    currentEffect = 8;
  } else if (modeStr.indexOf("AUDIO") != -1 || modeStr.indexOf("MUSIC") != -1 || modeStr == "9") {
    currentEffect = 9;
  }
  Serial.printf("[Modo] Cambio a: %d\n", currentEffect);
}

void updateLedCount(int newCount) {
  if (newCount > 0 && newCount <= MAX_LEDS) {
    if (newCount == activeTotalLeds) return;

    if (newCount < activeTotalLeds) {
      fill_solid(leds + newCount, activeTotalLeds - newCount, CRGB::Black);
    }
    activeTotalLeds = newCount;
    prefs.putInt("leds", activeTotalLeds);
    Serial.printf("[Config] Total LEDs actualizado a: %d\n", activeTotalLeds);

    if (isPowerOn) {
      if (currentEffect == 1) {
        fill_solid(leds, activeTotalLeds, solidColor);
        FastLED.show();
      } else if (currentEffect > 1) {
        renderEffects();
      }
    }
  }
}

// ================= GESTOR UNIVERSAL UDP (SERCH LED PROTOCOL) =================
void processUdpSocket(WiFiUDP &socket, int portNum) {
  int packetsProcessed = 0;
  while (packetsProcessed < 32) {
    int packetSize = socket.parsePacket();
    if (packetSize <= 0) break;
    packetsProcessed++;

    if (packetSize >= sizeof(packetBuffer)) {
      socket.flush();
      continue;
    }

    int len = socket.read(packetBuffer, sizeof(packetBuffer));
    if (len <= 0) continue;

    IPAddress remoteIp = socket.remoteIP();
    uint16_t remotePort = socket.remotePort();

    // 1. CAPTURA DE PANTALLA EN TIEMPO REAL (Cabecera Ambilight 0xAA 0x55)
    if (len >= 6 && packetBuffer[0] == 0xAA && packetBuffer[1] == 0x55) {
      currentEffect = 0; // Cambiar inmediatamente a modo pantalla (TV Ambilight)
      if (!isPowerOn) continue;

      uint8_t protoVer = packetBuffer[2];

      // Protocolo V2: Fragmentado para tiras largas (Chunked Multi-packet)
      if (protoVer == 2 && len >= 11) {
        uint16_t totalLeds = (packetBuffer[4] << 8) | packetBuffer[5];
        uint16_t offset    = (packetBuffer[6] << 8) | packetBuffer[7];
        uint16_t chunkCount= (packetBuffer[8] << 8) | packetBuffer[9];
        bool isLastChunk   = (packetBuffer[10] == 1);

        // Usar el mismo camino que los comandos SET_TOTAL_LEDS para que el
        // total aprendido de la trama también se guarde en Preferences.
        updateLedCount(totalLeds);

        int dataOffset = 11;
        for (int i = 0; i < chunkCount; i++) {
          int idx = offset + i;
          if (idx < MAX_LEDS && (dataOffset + 2) < len) {
            leds[idx].r = packetBuffer[dataOffset];
            leds[idx].g = packetBuffer[dataOffset + 1];
            leds[idx].b = packetBuffer[dataOffset + 2];
            dataOffset += 3;
          }
        }

        if (isLastChunk || (offset + chunkCount >= activeTotalLeds)) {
          // Solo mostrar si han pasado al menos 12ms desde el último show (max ~80 FPS)
          // para evitar saturar FastLED.show() con 1500 LEDs
          static uint32_t lastShowTime = 0;
          if (millis() - lastShowTime >= 12) {
            FastLED.show();
            lastShowTime = millis();
            fpsCounter++;
          }
          lastPacketTime = millis();
        }
      }
      // Protocolo V1: Paquete único
      else {
        uint16_t count = (packetBuffer[4] << 8) | packetBuffer[5];
        updateLedCount(count);
        if (count > MAX_LEDS) count = MAX_LEDS;

        int dataOffset = 6;
        for (int i = 0; i < count; i++) {
          if ((dataOffset + 2) < len) {
            leds[i].r = packetBuffer[dataOffset];
            leds[i].g = packetBuffer[dataOffset + 1];
            leds[i].b = packetBuffer[dataOffset + 2];
            dataOffset += 3;
          }
        }

        FastLED.show();
        fpsCounter++;
        lastPacketTime = millis();
      }
      continue;
    }

    // 2. COMANDOS DE TEXTO (Control de efectos, colores, potencia y sincronización)
    packetBuffer[len] = '\0';
    String cmd = String((char*)packetBuffer);
    cmd.trim();

    // A) Telemetría, Ping y Descubrimiento
    if (cmd == "DISCOVER" || cmd.startsWith("GET_STATE") || cmd.startsWith("PING") || cmd.startsWith("BEACON") || cmd.startsWith("SERCH_LED_DISCOVER_REQ") || cmd == "STATUS") {
      String modeName = "SCREEN";
      switch (currentEffect) {
        case 1: modeName = "STATIC_COLOR"; break;
        case 2: modeName = "RAINBOW"; break;
        case 3: modeName = "FIRE"; break;
        case 4: modeName = "OCEAN"; break;
        case 5: modeName = "AURORA"; break;
        case 6: modeName = "BREATHING"; break;
        case 7: modeName = "GRADIENT"; break;
        case 8: modeName = "FLASH"; break;
        case 9: modeName = "AUDIO_REACTIVE"; break;
      }

      String resp = "STATE isConnected=true ip=" + WiFi.localIP().toString() +
                    " power=" + String(isPowerOn ? "true" : "false") +
                    " brightness=" + String(map(masterBrightness, 0, 255, 0, 100)) +
                    " speed=" + String(animationSpeed) +
                    " mode=" + modeName +
                    " fps=" + String(currentFps) +
                    " leds=" + String(activeTotalLeds) +
                    " heap=" + String(ESP.getFreeHeap()) +
                    " id=" + deviceIdStr +
                    " name=" + deviceNameStr +
                    " client=TVBOX";

      socket.beginPacket(remoteIp, remotePort);
      socket.write((const uint8_t*)resp.c_str(), resp.length());
      socket.endPacket();
    }
    // B) Encendido / Apagado
    else if (cmd.startsWith("SET_POWER") || cmd.startsWith("POWER")) {
      if (cmd.indexOf("false") != -1 || cmd.indexOf("on=false") != -1 || cmd.indexOf(" 0") != -1 || cmd.indexOf("off") != -1) {
        isPowerOn = false;
        lastPowerOffAt = millis();
        fill_solid(leds, MAX_LEDS, CRGB::Black);
        FastLED.show();
      } else {
        isPowerOn = true;
        lastPowerOffAt = 0;
        if (currentEffect == 1) fill_solid(leds, activeTotalLeds, solidColor);
        FastLED.show();
      }
    }
    // C) Control de Brillo (0 - 100)
    else if (cmd.startsWith("SET_BRIGHTNESS") || cmd.startsWith("BRIGHTNESS")) {
      int val = 100;
      if (cmd.indexOf("val=") != -1) val = cmd.substring(cmd.indexOf("val=") + 4).toInt();
      else if (cmd.indexOf(' ') != -1) val = cmd.substring(cmd.indexOf(' ') + 1).toInt();
      masterBrightness = map(constrain(val, 0, 100), 0, 100, 0, 255);
      FastLED.setBrightness(masterBrightness);
      if (isPowerOn) {
        if (currentEffect == 1) fill_solid(leds, activeTotalLeds, solidColor);
        FastLED.show();
      }
    }
    // D) Control de Velocidad de Efectos (1 - 100)
    else if (cmd.startsWith("SET_SPEED") || cmd.startsWith("SPEED")) {
      int val = 50;
      if (cmd.indexOf("val=") != -1) val = cmd.substring(cmd.indexOf("val=") + 4).toInt();
      else if (cmd.indexOf(' ') != -1) val = cmd.substring(cmd.indexOf(' ') + 1).toInt();
      animationSpeed = constrain(val, 1, 100);
    }
    // E) Control de Color Fijo / Sólido
    else if (cmd.startsWith("SET_COLOR") || cmd.startsWith("COLOR")) {
      int r = 255, g = 255, b = 255;
      if (cmd.indexOf("r=") != -1 && cmd.indexOf("g=") != -1 && cmd.indexOf("b=") != -1) {
        r = cmd.substring(cmd.indexOf("r=") + 2).toInt();
        g = cmd.substring(cmd.indexOf("g=") + 2).toInt();
        b = cmd.substring(cmd.indexOf("b=") + 2).toInt();
      } else if (cmd.indexOf("color=") != -1) {
        long cVal = cmd.substring(cmd.indexOf("color=") + 6).toInt();
        r = (cVal >> 16) & 0xFF;
        g = (cVal >> 8) & 0xFF;
        b = cVal & 0xFF;
      } else {
        int firstSpace = cmd.indexOf(' ');
        if (firstSpace != -1) {
          sscanf(cmd.c_str() + firstSpace + 1, "%d %d %d", &r, &g, &b);
        }
      }
      solidColor = CRGB(constrain(r, 0, 255), constrain(g, 0, 255), constrain(b, 0, 255));
      currentEffect = 1;
      lastPacketTime = 0;
      // Un color no debe encender la tira por sí solo: si estaba apagada,
      // sólo se guarda el color para cuando llegue un SET_POWER true.
      if (isPowerOn) {
        fill_solid(leds, activeTotalLeds, solidColor);
        FastLED.show();
      }
    }
    // F) Cambio de Modo o Inicio de Efecto Dinámico
    else if (cmd.startsWith("SET_MODE") || cmd.startsWith("EFFECT_START") || cmd.startsWith("MODE")) {
      String effName = "";
      if (cmd.indexOf("name=") != -1) {
        effName = cmd.substring(cmd.indexOf("name=") + 5);
      } else if (cmd.indexOf("mode=") != -1) {
        effName = cmd.substring(cmd.indexOf("mode=") + 5);
      } else {
        int firstSpace = cmd.indexOf(' ');
        if (firstSpace != -1) effName = cmd.substring(firstSpace + 1);
      }
      int spaceIdx = effName.indexOf(' ');
      if (spaceIdx != -1) effName = effName.substring(0, spaceIdx);
      parseModeString(effName);

      if (cmd.indexOf("speed=") != -1) {
        animationSpeed = constrain(cmd.substring(cmd.indexOf("speed=") + 6).toInt(), 1, 100);
      }
      if (cmd.indexOf("color=") != -1) {
        long cVal = cmd.substring(cmd.indexOf("color=") + 6).toInt();
        if (cVal != 0) {
          solidColor = CRGB((cVal >> 16) & 0xFF, (cVal >> 8) & 0xFF, cVal & 0xFF);
        }
      }
      if (isPowerOn && currentEffect == 1) {
        fill_solid(leds, activeTotalLeds, solidColor);
        FastLED.show();
      }
    }
    // G) Sincronización Completa de Estado (APP_SYNC)
    else if (cmd.startsWith("APP_SYNC")) {
      if (cmd.indexOf("power=false") != -1 || cmd.indexOf("power=0") != -1) {
        isPowerOn = false;
        lastPowerOffAt = millis();
        fill_solid(leds, MAX_LEDS, CRGB::Black);
        FastLED.show();
      } else if (cmd.indexOf("power=true") != -1 || cmd.indexOf("power=1") != -1) {
        // Si acabamos de recibir un apagado, ignoramos un APP_SYNC rezagado:
        // el encendido real debe venir con SET_POWER true / SCREEN_START.
        if (lastPowerOffAt == 0 || (millis() - lastPowerOffAt) > 3000) {
          isPowerOn = true;
          lastPowerOffAt = 0;
        }
      }

      if (cmd.indexOf("bright=") != -1) {
        int b = cmd.substring(cmd.indexOf("bright=") + 7).toInt();
        masterBrightness = map(constrain(b, 0, 100), 0, 100, 0, 255);
        FastLED.setBrightness(masterBrightness);
      }

      if (cmd.indexOf("speed=") != -1) {
        int s = cmd.substring(cmd.indexOf("speed=") + 6).toInt();
        animationSpeed = constrain(s, 1, 100);
      }

      if (cmd.indexOf("color=") != -1) {
        long cVal = cmd.substring(cmd.indexOf("color=") + 6).toInt();
        solidColor = CRGB((cVal >> 16) & 0xFF, (cVal >> 8) & 0xFF, cVal & 0xFF);
      }

      if (cmd.indexOf("leds=") != -1) {
        int l = cmd.substring(cmd.indexOf("leds=") + 5).toInt();
        if (l > 0) updateLedCount(l);
      }

      if (cmd.indexOf("mode=") != -1) {
        String m = cmd.substring(cmd.indexOf("mode=") + 5);
        int sp = m.indexOf(' ');
        if (sp != -1) m = m.substring(0, sp);
        parseModeString(m);
      }

      if (isPowerOn) {
        if (currentEffect == 1) {
          fill_solid(leds, activeTotalLeds, solidColor);
          FastLED.show();
        }
      }
    }
    // H) Configuración de LEDs
    else if (cmd.startsWith("SET_TOTAL_LEDS") || cmd.startsWith("SET_LEDS") || cmd.startsWith("LEDS")) {
      int newLeds = 0;
      if (cmd.indexOf("count=") != -1) {
        newLeds = cmd.substring(cmd.indexOf("count=") + 6).toInt();
      } else if (cmd.indexOf("total=") != -1) {
        newLeds = cmd.substring(cmd.indexOf("total=") + 6).toInt();
      } else {
        int spaceIdx = cmd.indexOf(' ');
        if (spaceIdx != -1) newLeds = cmd.substring(spaceIdx + 1).toInt();
      }
      if (newLeds > 0) {
        updateLedCount(newLeds);
        String resp = "STATE isConnected=true ip=" + WiFi.localIP().toString() +
                      " power=" + String(isPowerOn ? "true" : "false") +
                      " brightness=" + String(map(masterBrightness, 0, 255, 0, 100)) +
                      " speed=" + String(animationSpeed) +
                      " mode=SCREEN" +
                      " fps=" + String(currentFps) +
                      " leds=" + String(activeTotalLeds) +
                      " id=" + deviceIdStr +
                      " name=" + deviceNameStr;
        socket.beginPacket(remoteIp, remotePort);
        socket.write((const uint8_t*)resp.c_str(), resp.length());
        socket.endPacket();
      }
    }
    else if (cmd.startsWith("SET_LED_COUNT")) {
      int t = 0, r = 0, b = 0, l = 0;
      int matched = sscanf(cmd.c_str(), "SET_LED_COUNT top=%d right=%d bottom=%d left=%d", &t, &r, &b, &l);
      if (matched < 4) {
        if (cmd.indexOf("top=") != -1) t = cmd.substring(cmd.indexOf("top=") + 4).toInt();
        if (cmd.indexOf("right=") != -1) r = cmd.substring(cmd.indexOf("right=") + 6).toInt();
        if (cmd.indexOf("bottom=") != -1) b = cmd.substring(cmd.indexOf("bottom=") + 7).toInt();
        if (cmd.indexOf("left=") != -1) l = cmd.substring(cmd.indexOf("left=") + 5).toInt();
      }
      int total = t + r + b + l;
      if (total > 0) {
        updateLedCount(total);
        String resp = "STATE isConnected=true ip=" + WiFi.localIP().toString() +
                      " power=" + String(isPowerOn ? "true" : "false") +
                      " brightness=" + String(map(masterBrightness, 0, 255, 0, 100)) +
                      " speed=" + String(animationSpeed) +
                      " mode=SCREEN" +
                      " fps=" + String(currentFps) +
                      " leds=" + String(activeTotalLeds) +
                      " id=" + deviceIdStr +
                      " name=" + deviceNameStr;
        socket.beginPacket(remoteIp, remotePort);
        socket.write((const uint8_t*)resp.c_str(), resp.length());
        socket.endPacket();
      }
    }
    // I) Patrones de Prueba de Hardware
    else if (cmd.startsWith("TEST_PATTERN")) {
      if (cmd.indexOf("ALL_WHITE") != -1 || cmd.indexOf("WHITE") != -1) {
        fill_solid(leds, activeTotalLeds, CRGB::White);
        FastLED.show();
      } else if (cmd.indexOf("RED") != -1) {
        fill_solid(leds, activeTotalLeds, CRGB::Red);
        FastLED.show();
      } else if (cmd.indexOf("GREEN") != -1) {
        fill_solid(leds, activeTotalLeds, CRGB::Green);
        FastLED.show();
      } else if (cmd.indexOf("BLUE") != -1) {
        fill_solid(leds, activeTotalLeds, CRGB::Blue);
        FastLED.show();
      } else if (cmd.indexOf("SINGLE_LED") != -1) {
        int idx = 0;
        if (cmd.indexOf("idx=") != -1) idx = cmd.substring(cmd.indexOf("idx=") + 4).toInt();
        fill_solid(leds, activeTotalLeds, CRGB::Black);
        if (idx >= 0 && idx < activeTotalLeds) leds[idx] = CRGB::White;
        FastLED.show();
      }
    }
    // J) Arranque y Parada de Pantalla
    else if (cmd.startsWith("SCREEN_START")) {
      currentEffect = 0;
      lastPacketTime = millis();
    }
    else if (cmd.startsWith("SCREEN_STOP") || cmd.startsWith("EFFECT_STOP")) {
      // Apagado real: no basta con poner los LEDs en negro, hay que marcar
      // la potencia apagada para que una trama rezagada no los reencienda.
      isPowerOn = false;
      lastPowerOffAt = millis();
      lastPacketTime = 0;
      fill_solid(leds, MAX_LEDS, CRGB::Black);
      FastLED.show();
    }
    else if (cmd.startsWith("REBOOT") || cmd.startsWith("RESTART")) {
      Serial.println("[CMD] Reinicio solicitado por la app");
      fill_solid(leds, activeTotalLeds, CRGB::Black);
      FastLED.show();
      delay(100);
      ESP.restart();
    }
    else if (cmd.startsWith("REFRESH")) {
      if (isPowerOn) {
        if (currentEffect == 1) {
          fill_solid(leds, activeTotalLeds, solidColor);
          FastLED.show();
        } else if (currentEffect > 1) {
          renderEffects();
        }
      }
    }
  }
}

// ================= RENDERIZADOR DE EFECTOS VISUALES (ACELERADO) =================
void renderEffects() {
  static uint8_t hue = 0;
  static uint8_t breath = 0;
  static uint32_t lastAnimTime = 0;
  static uint32_t lastFlashToggle = 0;
  static bool flashState = false;

  uint8_t step = map(constrain(animationSpeed, 1, 100), 1, 100, 1, 12);
  uint32_t interval = map(constrain(animationSpeed, 1, 100), 1, 100, 60, 10);
  if (millis() - lastAnimTime < interval) return;
  lastAnimTime = millis();

  switch (currentEffect) {
    case 1: // Color sólido
      fill_solid(leds, activeTotalLeds, solidColor);
      break;

    case 2: // Arcoíris continuo (Acelerado con step dinámico)
      hue += step;
      fill_rainbow(leds, activeTotalLeds, hue, 7);
      break;

    case 3: { // Fuego dinámico (reactivo a animationSpeed)
      for (int i = 0; i < activeTotalLeds; i++) {
        heat[i] = qsub8(heat[i], random8(0, ((55 * 10) / activeTotalLeds) + 2));
      }
      for (int k = activeTotalLeds - 1; k >= 2; k--) {
        heat[k] = (heat[k - 1] + heat[k - 2] + heat[k - 2]) / 3;
      }
      int sparkChance = map(constrain(animationSpeed, 1, 100), 1, 100, 50, 245);
      if (random8() < sparkChance) {
        int y = random8(min(7, activeTotalLeds));
        heat[y] = qadd8(heat[y], random8(160, 255));
      }
      for (int j = 0; j < activeTotalLeds; j++) {
        CRGB color = HeatColor(heat[j]);
        leds[j] = color;
      }
      break;
    }

    case 4: { // Océano (Acelerado con step)
      hue += step;
      for (int i = 0; i < activeTotalLeds; i++) {
        uint8_t wave = sin8(hue + (i * 10));
        leds[i] = CRGB(0, wave / 3, wave);
      }
      break;
    }

    case 5: { // Aurora boreal (Acelerada con step)
      hue += step;
      for (int i = 0; i < activeTotalLeds; i++) {
        uint8_t wave = sin8(hue + (i * 8));
        leds[i] = CHSV(map(wave, 0, 255, 80, 160), 220, wave);
      }
      break;
    }

    case 6: { // Respiración (Acelerada con step)
      breath += step;
      uint8_t b = sin8(breath);
      CRGB c = solidColor;
      c.nscale8_video(b);
      fill_solid(leds, activeTotalLeds, c);
      break;
    }

    case 7: { // Gradiente móvil (Acelerado con step)
      hue += step;
      for (int i = 0; i < activeTotalLeds; i++) {
        leds[i] = CHSV(hue + (i * (255 / activeTotalLeds)), 255, 255);
      }
      break;
    }

    case 8: { // Flash / Estroboscópico de alta velocidad
      uint32_t flashPeriod = map(constrain(animationSpeed, 1, 100), 1, 100, 600, 25);
      if (millis() - lastFlashToggle >= flashPeriod) {
        lastFlashToggle = millis();
        flashState = !flashState;
        fill_solid(leds, activeTotalLeds, flashState ? solidColor : CRGB::Black);
      }
      break;
    }

    case 9: { // Audio reactivo / Visualizador musical rítmico
      uint8_t beat = beatsin8(animationSpeed * 1.8, 20, 255);
      CRGB c1 = solidColor;
      CRGB c2 = CHSV(hue, 220, 255);
      hue += step;
      int mid = activeTotalLeds / 2;
      int span = map(beat, 20, 255, 2, mid);
      fill_solid(leds, activeTotalLeds, CRGB::Black);
      for (int i = 0; i < span; i++) {
        CRGB c = blend(c1, c2, map(i, 0, span, 0, 255));
        if (mid + i < activeTotalLeds) leds[mid + i] = c;
        if (mid - i >= 0) leds[mid - i] = c;
      }
      break;
    }
  }

  FastLED.show();
}

// ================= PORTAL HTML =================
void handleRoot() {
  String html = R"rawliteral(
<!DOCTYPE html>
<html lang="es">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width, initial-scale=1.0">
<title>Ambilight ESP32 Config</title>
<style>
  * { box-sizing: border-box; margin: 0; padding: 0; }
  body { font-family: system-ui, -apple-system, sans-serif; background: #090d16; color: #e2e8f0; padding: 18px; display: flex; justify-content: center; }
  .card { width: 100%; max-width: 420px; background: #131b2e; border: 1px solid #1e293b; border-radius: 18px; padding: 22px; box-shadow: 0 10px 30px rgba(0,0,0,0.5); }
  h2 { color: #6366f1; font-size: 22px; text-align: center; margin-bottom: 6px; }
  p.subtitle { text-align: center; color: #94a3b8; font-size: 13px; margin-bottom: 20px; }
  label { font-size: 13px; font-weight: 600; color: #cbd5e1; margin-top: 14px; display: block; }
  input[type="text"], input[type="number"] { width: 100%; background: #090d16; border: 1px solid #334155; color: #fff; padding: 12px 14px; border-radius: 10px; font-size: 15px; margin-top: 6px; }
  input:focus { border-color: #6366f1; outline: none; }
  .btn { width: 100%; background: linear-gradient(135deg, #6366f1, #38bdf8); color: #fff; border: none; padding: 14px; border-radius: 12px; font-weight: bold; font-size: 16px; margin-top: 20px; cursor: pointer; }
  .btn-forget { width: 100%; background: #1a1016; color: #f87171; border: 1px solid #7f1d1d; padding: 11px; border-radius: 10px; font-weight: 600; font-size: 13px; margin-top: 10px; cursor: pointer; }
  .btn-forget:hover { background: #2a141b; }
  .forget-msg { display: none; margin-top: 8px; font-size: 12px; text-align: center; }
  .btn-scan { background: #1e293b; color: #38bdf8; border: 1px solid #334155; padding: 8px 12px; border-radius: 8px; font-size: 12px; cursor: pointer; float: right; margin-top: -2px; }
  .network-list { max-height: 160px; overflow-y: auto; border: 1px solid #1e293b; border-radius: 10px; margin-top: 8px; background: #090d16; padding: 4px; }
  .net-item { display: flex; justify-content: space-between; align-items: center; padding: 10px 12px; border-radius: 8px; cursor: pointer; font-size: 14px; border-bottom: 1px solid #1e293b; }
  .net-item:hover { background: #1e293b; }
  .badge-ip { background: #064e3b; border: 1px solid #059669; color: #34d399; padding: 16px; border-radius: 12px; margin-top: 20px; text-align: center; }
  .ip-text { font-size: 22px; font-weight: 800; color: #a7f3d0; margin: 8px 0; letter-spacing: 1px; }
  .spinner { border: 3px solid #1e293b; border-top: 3px solid #6366f1; border-radius: 50%; width: 34px; height: 34px; animation: spin 0.8s linear infinite; margin: 16px auto; }
  @keyframes spin { 0% { transform: rotate(0deg); } 100% { transform: rotate(360deg); } }
</style>
</head>
<body>

<div class="card">
  <h2>Ambilight ESP32</h2>
  <p class="subtitle">Configuración Wi-Fi (GPIO 8)</p>

  <div id="configForm">
    <div style="overflow:hidden;">
      <label style="float:left;">Redes Wi-Fi Disponibles:</label>
      <button type="button" class="btn-scan" onclick="scanNetworks()">🔄 Escanear</button>
    </div>
    
    <div class="network-list" id="netList">
      <div style="padding:12px;text-align:center;color:#64748b;font-size:13px;">Buscando redes...</div>
    </div>

    <label>Nombre de Red (SSID):</label>
    <input type="text" id="ssid" placeholder="Selecciona o escribe tu Wi-Fi">

    <label>Contraseña Wi-Fi (Texto Visible):</label>
    <input type="text" id="pass" placeholder="Ingresa la contraseña">

    <label>Cantidad de LEDs:</label>
    <input type="number" id="leds" value=")rawliteral" + String(activeTotalLeds) + R"rawliteral(" min="1" max="1500">

    <label>Nombre del ESP32 (para identificarlo en la app):</label>
    <input type="text" id="devname" value=")rawliteral" + deviceNameStr + R"rawliteral(" maxlength="24" placeholder="TV_Salon">

    <button type="button" class="btn" onclick="saveAndConnect()">Guardar y Conectar</button>
    <button type="button" class="btn-forget" onclick="forgetNetwork()">🗑️ Olvidar red guardada</button>
    <p class="forget-msg" id="forgetMsg"></p>
  </div>

  <div id="loadingBox" style="display:none; text-align:center; padding:20px 0;">
    <div class="spinner"></div>
    <p style="font-weight:600; color:#cbd5e1; margin-top:8px;">Conectando al Router...</p>
    <p style="font-size:12px; color:#64748b; margin-top:4px;">Obteniendo dirección IP asignada...</p>
  </div>

  <div id="resultBox" style="display:none;">
    <div class="badge-ip">
      <div style="font-size:13px; text-transform:uppercase; font-weight:700;">¡Conectado al Wi-Fi!</div>
      <div class="ip-text" id="assignedIp">0.0.0.0</div>
      <p style="font-size:12px; color:#a7f3d0;">Usa esta IP en la aplicación de tu Teléfono o TV Box.</p>
    </div>
  </div>
</div>

<script>
  let scanTimer = null;

  window.onload = function() { scanNetworks(); };

  function netMessage(msg, color) {
    document.getElementById('netList').innerHTML =
      '<div style="padding:12px;text-align:center;color:' + (color || '#64748b') + ';font-size:13px;">' + msg + '</div>';
  }

  function scanNetworks() {
    clearTimeout(scanTimer);
    netMessage('Escaneando redes 2.4GHz...');
    let tries = 0;

    const tick = () => {
      fetch('/scan', { cache: 'no-store' })
        .then(r => r.json())
        .then(res => {
          if (res && res.running) {
            if (++tries > 20) { netMessage('El escaneo tardó demasiado. Pulsa Escanear de nuevo.', '#ef4444'); return; }
            scanTimer = setTimeout(tick, 700);
            return;
          }
          if (!res || res.error !== undefined) {
            netMessage('Error de escaneo (código ' + (res ? res.error : '?') + ')', '#ef4444');
            return;
          }
          renderNetworks(res);
        })
        .catch(() => {
          // Durante el escaneo el AP puede parpadear: reintentamos
          if (++tries > 20) { netMessage('Error al escanear', '#ef4444'); return; }
          scanTimer = setTimeout(tick, 900);
        });
    };
    tick();
  }

  function renderNetworks(nets) {
    const list = document.getElementById('netList');
    list.innerHTML = '';
    if (!nets || nets.length === 0) {
      netMessage('No se encontraron redes', '#ef4444');
      return;
    }
    nets.forEach(n => {
      const item = document.createElement('div');
      item.className = 'net-item';
      const name = document.createElement('span');
      name.textContent = '📶 ' + n.ssid;
      const info = document.createElement('span');
      info.style.cssText = 'font-size:11px;color:#38bdf8;font-weight:bold;';
      info.textContent = n.rssi + ' dBm';
      item.appendChild(name);
      item.appendChild(info);
      item.addEventListener('click', () => selectNet(n.ssid));
      list.appendChild(item);
    });
  }

  function selectNet(s) {
    document.getElementById('ssid').value = s;
  }

  function forgetNetwork() {
    if (!confirm('¿Borrar la red Wi-Fi guardada?\n\nEl dispositivo se desconectará del router y quedará solo en modo configuración (Ambilight_ESP32).')) return;

    const msg = document.getElementById('forgetMsg');
    msg.style.display = 'block';
    msg.style.color = '#f87171';
    msg.textContent = 'Borrando red guardada...';

    fetch('/forget', { cache: 'no-store' })
      .then(r => r.json())
      .then(res => {
        if (res && res.status === 'FORGOTTEN') {
          msg.style.color = '#34d399';
          msg.textContent = 'Red olvidada. El dispositivo quedó en modo configuración.';
          document.getElementById('ssid').value = '';
          document.getElementById('pass').value = '';
          document.getElementById('resultBox').style.display = 'none';
        } else {
          msg.style.color = '#f87171';
          msg.textContent = 'No se pudo borrar la red guardada.';
        }
      })
      .catch(() => {
        msg.style.color = '#f87171';
        msg.textContent = 'No se pudo contactar al dispositivo.';
      });
  }

  function saveAndConnect() {
    const ssid = document.getElementById('ssid').value.trim();
    const pass = document.getElementById('pass').value;
    const leds = document.getElementById('leds').value;
    const devname = document.getElementById('devname').value.trim();

    if (!ssid) {
      alert("Por favor selecciona o ingresa el nombre de tu Wi-Fi");
      return;
    }

    document.getElementById('configForm').style.display = 'none';
    document.getElementById('loadingBox').style.display = 'block';

    fetch(`/connect?ssid=${encodeURIComponent(ssid)}&pass=${encodeURIComponent(pass)}&leds=${leds}&name=${encodeURIComponent(devname)}`)
      .then(r => r.json())
      .then(() => pollStatus())
      .catch(() => pollStatus());
  }

  function pollStatus() {
    let attempts = 0;
    const interval = setInterval(() => {
      attempts++;
      fetch('/status')
        .then(r => r.json())
        .then(res => {
          if (res.ip && res.ip !== "0.0.0.0") {
            clearInterval(interval);
            document.getElementById('loadingBox').style.display = 'none';
            document.getElementById('resultBox').style.display = 'block';
            document.getElementById('assignedIp').innerText = res.ip;
          }
        })
        .catch(() => {});

      if (attempts > 25) {
        clearInterval(interval);
        document.getElementById('loadingBox').innerHTML = '<p style="color:#ef4444;font-weight:bold;">Tiempo agotado</p>';
      }
    }, 1000);
  }
</script>
</body>
</html>
)rawliteral";

  server.send(200, "text/html", html);
}

String makeDeviceId() {
  uint64_t mac = ESP.getEfuseMac();
  uint32_t hi = (uint32_t)(mac >> 32);
  uint32_t lo = (uint32_t)(mac & 0xFFFFFFFFULL);
  char buf[17];
  snprintf(buf, sizeof(buf), "%08X%08X", hi, lo);
  return String(buf);
}

String sanitizeDeviceName(const String &raw) {
  String out;
  out.reserve(raw.length() + 4);
  for (size_t i = 0; i < raw.length(); i++) {
    unsigned char c = (unsigned char)raw[i];
    if (isalnum(c) || c == '-' || c == '_') {
      out += (char)c;
    } else {
      out += '_';
    }
  }
  out.trim();
  if (out.length() == 0) out = "ESP-" + deviceIdStr.substring(0, 6);
  if (out.length() > 24) out = out.substring(0, 24);
  return out;
}

String jsonEscape(const String &s) {
  String out;
  out.reserve(s.length() + 8);
  for (size_t i = 0; i < s.length(); i++) {
    char c = s[i];
    if (c == '"' || c == '\\') {
      out += '\\';
      out += c;
    } else if ((uint8_t)c < 0x20) {
      char buf[7];
      snprintf(buf, sizeof(buf), "\\u%04x", (uint8_t)c);
      out += buf;
    } else {
      out += c;
    }
  }
  return out;
}

void handleScan() {
  // 1) Arranca un escaneo asíncrono (NO bloquea el portal ni el AP)
  if (scanState == SCAN_IDLE) {
    WiFi.scanDelete();
    // Evita que el auto-reconnect interfiera mientras el radio escanea
    WiFi.setAutoReconnect(false);

    // IMPORTANTE: si el STA está intentando conectar, esp_wifi_scan_start()
    // falla de inmediato con ESP_ERR_WIFI_STATE y WiFi.scanNetworks() devuelve
    // -2 (WIFI_SCAN_FAILED). Cancelamos el intento para liberar la radio.
    if (WiFi.status() != WL_CONNECTED) {
      WiFi.disconnect(false);
      delay(80);
    }

    // Reintenta arrancar el escaneo por si el driver aún está liberando el radio
    int16_t started = WIFI_SCAN_FAILED;
    for (int attempt = 0; attempt < 2; attempt++) {
      started = WiFi.scanNetworks(true, true); // async = true, incluir redes ocultas
      if (started == WIFI_SCAN_RUNNING) break;
      Serial.printf("[WiFi] Escaneo no arrancó (intento %d): %d\n", attempt + 1, (int)started);
      delay(120);
    }

    if (started == WIFI_SCAN_RUNNING) {
      scanStartAttempts = 0;
      scanStartedAt = millis();
      scanState = SCAN_RUNNING;
      server.send(200, "application/json", "{\"running\":true}");
    } else if (++scanStartAttempts < 8) {
      // El driver puede tardar unos cientos de ms en soltar la radio:
      // pedimos al navegador que vuelva a intentarlo
      Serial.printf("[WiFi] Reintentando escaneo (%u/8): %d\n", scanStartAttempts, (int)started);
      server.send(200, "application/json", "{\"running\":true}");
    } else {
      scanStartAttempts = 0;
      WiFi.setAutoReconnect(true);
      Serial.printf("[WiFi] No se pudo iniciar el escaneo: %d (status=%d)\n", (int)started, (int)WiFi.status());
      server.send(200, "application/json", "{\"error\":" + String((int)started) + "}");
    }
    return;
  }

  // 2) El escaneo sigue en curso: el navegador vuelve a preguntar
  if (scanState == SCAN_RUNNING) {
    server.send(200, "application/json", "{\"running\":true}");
    return;
  }

  // 3) Escaneo terminado: devuelve la lista
  int16_t n = WiFi.scanComplete();
  scanState = SCAN_IDLE;
  WiFi.setAutoReconnect(true);

  if (n < 0) {
    Serial.printf("[WiFi] Escaneo fallido: %d\n", (int)n);
    WiFi.scanDelete();
    server.send(200, "application/json", "{\"error\":" + String((int)n) + "}");
    return;
  }

  String json = "[";
  bool first = true;
  for (int i = 0; i < n; ++i) {
    String ssid = WiFi.SSID(i);
    if (ssid.length() == 0) continue; // red oculta sin nombre
    if (!first) json += ",";
    first = false;
    json += "{\"ssid\":\"" + jsonEscape(ssid) + "\",\"rssi\":" + String(WiFi.RSSI(i)) +
            ",\"ch\":" + String(WiFi.channel(i)) + "}";
  }
  json += "]";
  WiFi.scanDelete();
  server.send(200, "application/json", json);
}

void handleConnect() {
  if (server.hasArg("ssid")) {
    wifi_ssid = server.arg("ssid");
    wifi_pass = server.hasArg("pass") ? server.arg("pass") : "";
    prefs.putString("ssid", wifi_ssid);
    prefs.putString("pass", wifi_pass);
  }
  if (server.hasArg("leds")) {
    int newLeds = server.arg("leds").toInt();
    updateLedCount(newLeds);
  }
  if (server.hasArg("name")) {
    deviceNameStr = sanitizeDeviceName(server.arg("name"));
    prefs.putString("name", deviceNameStr);
  }

  Serial.printf("Conectando a SSID: '%s'\n", wifi_ssid.c_str());
  // Cancela cualquier escaneo pendiente antes de conectar
  WiFi.scanDelete();
  scanState = SCAN_IDLE;
  WiFi.setAutoReconnect(true);
  WiFi.disconnect(false);
  delay(100);
  WiFi.begin(wifi_ssid.c_str(), wifi_pass.c_str());

  server.send(200, "application/json", "{\"status\":\"CONNECTING\"}");
}

void handleForget() {
  // Borra las credenciales guardadas en Preferences
  prefs.remove("ssid");
  prefs.remove("pass");
  wifi_ssid = "";
  wifi_pass = "";

  // Cancela cualquier escaneo pendiente
  WiFi.scanDelete();
  scanState = SCAN_IDLE;

  // Sale del router y borra las credenciales del driver.
  // El punto de acceso "Ambilight_ESP32" se mantiene activo.
  WiFi.setAutoReconnect(false);
  WiFi.disconnect(false, true);

  Serial.println("[WiFi] Red guardada borrada. Equipo en modo configuración (AP).");
  server.send(200, "application/json", "{\"status\":\"FORGOTTEN\"}");
}

void handleStatus() {
  String ip = WiFi.localIP().toString();
  String json = "{\"status\":\"" + String(WiFi.status() == WL_CONNECTED ? "CONNECTED" : "CONNECTING") +
                "\",\"ip\":\"" + ip +
                "\",\"ap_ip\":\"" + WiFi.softAPIP().toString() +
                "\",\"fps\":" + String(currentFps) +
                ",\"leds\":" + String(activeTotalLeds) +
                ",\"id\":\"" + deviceIdStr +
                "\",\"name\":\"" + jsonEscape(deviceNameStr) +
                "\",\"heap\":" + String(ESP.getFreeHeap()) +
                ",\"power\":" + String(isPowerOn ? "true" : "false") +
                ",\"mode\":" + String(currentEffect) +
                ",\"last_packet_ms\":" + String(lastPacketTime == 0 ? 0 : (millis() - lastPacketTime)) +
                ",\"power_off_ms\":" + String(lastPowerOffAt == 0 ? 0 : (millis() - lastPowerOffAt)) +
                ",\"boots\":" + String(bootCount) + "}";
  server.send(200, "application/json", json);
}

void handleNotFound() {
#if ENABLE_ALEXA
  // Las llamadas /api/... de Alexa llegan aquí porque Espalexa comparte este
  // servidor. Hay que dárselas antes de redirigir al portal cautivo.
  if (alexaStarted) {
    String body = server.hasArg("plain") ? server.arg("plain") : server.arg(0);
    if (espalexa.handleAlexaApiCall(server.uri(), body)) return;
  }
#endif
  server.sendHeader("Location", "http://192.168.4.1/", true);
  server.send(302, "text/plain", "");
}