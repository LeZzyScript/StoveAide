#include <WiFi.h>
#include <WiFiMulti.h>
#include <WiFiManager.h>       // Install "WiFiManager" by tzapu in Library Manager
#include <Preferences.h>       // Built-in ESP32 NVS flash storage
#include <Wire.h>
#include <Adafruit_MLX90614.h>
#include <FirebaseESP32.h>
#include <esp_system.h>
#include <time.h>

// ============================================================================
// Default Seed Wi-Fi & Captive Portal Configuration
// ============================================================================
// Seeded once into NVS flash so it works out-of-the-box; additional Wi-Fi /
// hotspot credentials added from the StoveAide app or Captive Portal are saved
// alongside this in flash for automatic multi-network failover.
#define SEED_WIFI_SSID      "Mego Wifi"
#define SEED_WIFI_PASSWORD  "kyth119904"
#define SETUP_AP_NAME       "StoveAide-Setup"
#define MAX_SAVED_NETWORKS  5

// ============================================================================
// Firebase Configuration (Demo)
// ============================================================================
#define FIREBASE_HOST    "stoveaide-default-rtdb.asia-southeast1.firebasedatabase.app"
#define FIREBASE_AUTH    "DclUeNzyDz230Y1H651f1TNQfydO81gdYFDoaFjc"

#define STOVE_ID         "STOVE-PH-8842"
#define DEVICE_PATH      "/devices/STOVE-PH-8842"
#define STOVE_PATH       "/stoves/STOVE-PH-8842"

// ============================================================================
// Pin Definitions
// ============================================================================
#define MQ2_AO_PIN       34   // MQ-2 Gas Sensor (Analog Out)
#define FLAME_DO_PIN     19   // HW-072 Flame Sensor (Digital Out, active LOW)
#define LED_PIN          23   // External LED (GPIO 23)

// ============================================================================
// Sensor & Demo Tuning
// ============================================================================
#define USE_SIMULATED_TEMP_FALLBACK true
#define SIMULATED_TEMP_STANDBY      28.0f
#define SIMULATED_TEMP_FLAME_ON     165.0f
#define MQ2_MAX_PPM                 1000

// ============================================================================
// Timers
// ============================================================================
const unsigned long POLL_INTERVAL_MS      = 500;    // Poll LED command every 0.5s
const unsigned long TELEMETRY_INTERVAL_MS = 2000;   // Push sensor data every 2s
const unsigned long HEARTBEAT_INTERVAL_MS = 5000;   // Push device heartbeat every 5s
const unsigned long WIFI_SYNC_INTERVAL_MS = 10000;  // Sync saved Wi-Fi list from RTDB every 10s

// ============================================================================
// Globals
// ============================================================================
Adafruit_MLX90614 mlx = Adafruit_MLX90614();
bool mlxAvailable = false;

WiFiMulti wifiMulti;
Preferences wifiPrefs;

struct WifiCred {
  String ssid;
  String pass;
};
WifiCred savedNetworks[MAX_SAVED_NETWORKS];
int savedNetworkCount = 0;

FirebaseData fbdo;
FirebaseAuth auth;
FirebaseConfig config;

bool currentActualState = false;
bool ntpSynced = false;

unsigned long lastPollTime      = 0;
unsigned long lastTelemetryTime = 0;
unsigned long lastHeartbeatTime = 0;
unsigned long lastWifiSyncTime  = 0;
unsigned long wifiLostSince     = 0;

// ============================================================================
// NVS Flash Multi-WiFi Storage Helpers
// ============================================================================
void rebuildWifiMulti() {
  for (int i = 0; i < savedNetworkCount; i++) {
    if (savedNetworks[i].ssid.length() > 0) {
      wifiMulti.addAP(savedNetworks[i].ssid.c_str(), savedNetworks[i].pass.c_str());
    }
  }
}

void persistNetworksToFlash() {
  wifiPrefs.begin("stove_wifi", false);
  wifiPrefs.putInt("count", savedNetworkCount);
  for (int i = 0; i < savedNetworkCount; i++) {
    wifiPrefs.putString(("s" + String(i)).c_str(), savedNetworks[i].ssid);
    wifiPrefs.putString(("p" + String(i)).c_str(), savedNetworks[i].pass);
  }
  wifiPrefs.end();
}

bool addOrUpdateNetwork(const String &ssid, const String &pass, bool persist = true) {
  if (ssid.length() == 0) return false;

  // Update existing entry if SSID already saved
  for (int i = 0; i < savedNetworkCount; i++) {
    if (savedNetworks[i].ssid == ssid) {
      if (savedNetworks[i].pass == pass) return false; // No change
      savedNetworks[i].pass = pass;
      wifiMulti.addAP(ssid.c_str(), pass.c_str());
      if (persist) persistNetworksToFlash();
      Serial.println("[Wi-Fi Store] Updated password for: " + ssid);
      return true;
    }
  }

  // Append new entry (or overwrite oldest non-seed slot if full)
  int slot = savedNetworkCount;
  if (savedNetworkCount < MAX_SAVED_NETWORKS) {
    savedNetworkCount++;
  } else {
    slot = MAX_SAVED_NETWORKS - 1;
  }
  savedNetworks[slot].ssid = ssid;
  savedNetworks[slot].pass = pass;
  wifiMulti.addAP(ssid.c_str(), pass.c_str());
  if (persist) persistNetworksToFlash();
  Serial.println("[Wi-Fi Store] Added interchangeable network: " + ssid);
  return true;
}

void loadNetworksFromFlash() {
  wifiPrefs.begin("stove_wifi", true);
  int count = wifiPrefs.getInt("count", 0);
  if (count > MAX_SAVED_NETWORKS) count = MAX_SAVED_NETWORKS;
  savedNetworkCount = 0;
  for (int i = 0; i < count; i++) {
    String s = wifiPrefs.getString(("s" + String(i)).c_str(), "");
    String p = wifiPrefs.getString(("p" + String(i)).c_str(), "");
    if (s.length() > 0) {
      savedNetworks[savedNetworkCount].ssid = s;
      savedNetworks[savedNetworkCount].pass = p;
      savedNetworkCount++;
    }
  }
  wifiPrefs.end();

  // Always ensure seed network is available as a fallback
  addOrUpdateNetwork(SEED_WIFI_SSID, SEED_WIFI_PASSWORD, savedNetworkCount == 0);
  rebuildWifiMulti();

  Serial.println("[Wi-Fi Store] Loaded " + String(savedNetworkCount) + " saved network(s).");
}

// ============================================================================
// Multi-Network Failover + WiFiManager Captive Portal Fallback
// ============================================================================
bool connectViaSavedNetworks(unsigned long timeoutMs = 15000) {
  if (WiFi.status() == WL_CONNECTED) return true;

  WiFi.mode(WIFI_STA);
  WiFi.setAutoReconnect(true);

  Serial.print("[Wi-Fi] Scanning & trying saved networks");
  unsigned long start = millis();
  while (millis() - start < timeoutMs) {
    if (wifiMulti.run() == WL_CONNECTED) {
      Serial.println();
      Serial.println("✔ Wi-Fi Connected: " + String(WiFi.SSID()));
      Serial.println("  IP: " + WiFi.localIP().toString());
      Serial.println("  Signal: " + String(WiFi.RSSI()) + " dBm");
      return true;
    }
    Serial.print(".");
    delay(500);
  }
  Serial.println("\n✘ None of the saved Wi-Fi/hotspots responded.");
  return false;
}

void launchCaptivePortal() {
  Serial.println("[WiFiManager] Launching Captive Portal AP: " + String(SETUP_AP_NAME));
  Serial.println("  Connect your phone to '" + String(SETUP_AP_NAME) + "' and open http://192.168.4.1");

  WiFiManager wm;
  wm.setConfigPortalTimeout(180); // Auto-exit after 3 mins to retry saved networks
  wm.setConnectTimeout(15);

  if (wm.startConfigPortal(SETUP_AP_NAME)) {
    String newSsid = WiFi.SSID();
    String newPass = WiFi.psk();
    Serial.println("✔ Portal connected to: " + newSsid);
    addOrUpdateNetwork(newSsid, newPass, true);
  } else {
    Serial.println("[WiFiManager] Portal timed out — will retry saved networks.");
  }
}

void syncNtpTime() {
  if (WiFi.status() != WL_CONNECTED) return;

  configTime(0, 0, "pool.ntp.org", "time.nist.gov");
  Serial.print("[NTP] Syncing time");
  struct tm timeinfo;
  int attempts = 0;
  while (!getLocalTime(&timeinfo) && attempts < 20) {
    delay(500);
    Serial.print(".");
    attempts++;
  }

  if (getLocalTime(&timeinfo)) {
    ntpSynced = true;
    Serial.println("\n✔ NTP synced: " + String((long)time(nullptr)));
  } else {
    Serial.println("\n✘ NTP sync failed. Heartbeat will use millis() fallback.");
  }
}

// ============================================================================
// Sync Interchangeable Wi-Fi List From Firebase RTDB (Added via StoveAide App)
// ============================================================================
void syncWifiConfigFromFirebase() {
  if (!Firebase.ready()) return;

  String wifiPath = String(DEVICE_PATH) + "/wifi_config/networks";
  if (Firebase.getJSON(fbdo, wifiPath)) {
    FirebaseJson &json = fbdo.jsonObject();
    size_t len = json.iteratorBegin();
    String key, value;
    int type = 0;

    for (size_t i = 0; i < len; i++) {
      json.iteratorGet(i, type, key, value);
      if (type == FirebaseJson::JSON_OBJECT) {
        FirebaseJson entry;
        entry.setJsonData(value);
        FirebaseJsonData ssidData, passData;
        if (entry.get(ssidData, "ssid") && ssidData.stringValue.length() > 0) {
          String p = "";
          if (entry.get(passData, "password")) {
            p = passData.stringValue;
          }
          addOrUpdateNetwork(ssidData.stringValue, p, true);
        }
      }
    }
    json.iteratorEnd();
  }
}

// ============================================================================
// Sensor Helpers
// ============================================================================
int readGasPpm(int &rawOut) {
  rawOut = analogRead(MQ2_AO_PIN);
  int ppm = map(rawOut, 0, 4095, 0, MQ2_MAX_PPM);
  return constrain(ppm, 0, MQ2_MAX_PPM);
}

bool readTemperatureCelsius(bool flameDetected, float &tempOut) {
  if (mlxAvailable) {
    double reading = mlx.readObjectTempC();
    if (!isnan(reading) && reading > -40.0 && reading < 380.0) {
      tempOut = (float)reading;
      return true;
    }
  }

  if (USE_SIMULATED_TEMP_FALLBACK) {
    tempOut = flameDetected ? SIMULATED_TEMP_FLAME_ON : SIMULATED_TEMP_STANDBY;
    return true;
  }

  return false;
}

void sendDeviceStatus(bool actualState) {
  if (!Firebase.ready()) return;

  long epochSeconds = ntpSynced ? (long)time(nullptr) : (long)(millis() / 1000);

  FirebaseJson statusJson;
  statusJson.set("product", "StoveAide");
  statusJson.set("actualState", actualState);
  statusJson.set("deviceStatus", "ONLINE");
  statusJson.set("gpioPin", LED_PIN);
  statusJson.set("ipAddress", WiFi.localIP().toString());
  statusJson.set("wifiSsid", WiFi.SSID());
  statusJson.set("lastHeartbeat", (int)epochSeconds);

  String statusPath = String(DEVICE_PATH) + "/status";
  if (Firebase.updateNode(fbdo, statusPath, statusJson)) {
    Serial.println("[Heartbeat] LED: " + String(actualState ? "ON" : "OFF") +
                   " | Wi-Fi: " + WiFi.SSID() +
                   " | IP: " + WiFi.localIP().toString());
  } else {
    Serial.println("[Heartbeat] Error: " + fbdo.errorReason());
  }
}

void sendSensorTelemetry() {
  if (!Firebase.ready()) return;

  int rawGas = 0;
  int gasPpm = readGasPpm(rawGas);
  bool flameDetected = (digitalRead(FLAME_DO_PIN) == LOW);

  float tempC = 0.0f;
  bool hasTemp = readTemperatureCelsius(flameDetected, tempC);

  String stoveStatus = "STANDBY";
  if (gasPpm >= 400 || (hasTemp && tempC >= 250.0f)) {
    stoveStatus = "DANGEROUS";
  } else if (flameDetected) {
    stoveStatus = "NORMAL";
  }

  FirebaseJson telemetryJson;
  telemetryJson.set("stoveId", STOVE_ID);
  telemetryJson.set("flameDetected", flameDetected);
  telemetryJson.set("gasLevelPpm", gasPpm);
  telemetryJson.set("status", stoveStatus);
  if (hasTemp) {
    telemetryJson.set("temperatureCelsius", tempC);
  }

  bool stoveOk = Firebase.updateNode(fbdo, STOVE_PATH, telemetryJson);
  Firebase.updateNode(fbdo, String(DEVICE_PATH) + "/telemetry", telemetryJson);

  Serial.print("[Telemetry] Gas: ");
  Serial.print(gasPpm);
  Serial.print(" PPM (raw ");
  Serial.print(rawGas);
  Serial.print(") | Flame: ");
  Serial.print(flameDetected ? "YES" : "NO");
  if (hasTemp) {
    Serial.print(" | Temp: ");
    Serial.print(tempC, 1);
    Serial.print(mlxAvailable ? " C (MLX)" : " C (Demo)");
  }
  Serial.print(" | Status: ");
  Serial.print(stoveStatus);
  Serial.println(stoveOk ? " [SYNCED]" : (" [ERR: " + fbdo.errorReason() + "]"));
}

void pollLedCommand() {
  if (!Firebase.ready()) return;

  String commandPath = String(DEVICE_PATH) + "/command/targetState";
  if (Firebase.getBool(fbdo, commandPath)) {
    bool targetState = fbdo.boolData();
    if (targetState != currentActualState) {
      digitalWrite(LED_PIN, targetState ? HIGH : LOW);
      currentActualState = (digitalRead(LED_PIN) == HIGH);

      Serial.println("[LED Command] Target: " + String(targetState ? "ON" : "OFF") +
                     " -> GPIO " + String(LED_PIN) + ": " +
                     String(currentActualState ? "HIGH" : "LOW"));

      sendDeviceStatus(currentActualState);
    }
  } else {
    String reason = fbdo.errorReason();
    if (fbdo.httpCode() != 200 && fbdo.httpCode() != -1 && reason != "path not exist") {
      Serial.println("[LED Command] Read Warning: " + reason);
    }
  }
}

// ============================================================================
// Setup
// ============================================================================
void setup() {
  Serial.begin(115200);
  delay(1000);

  pinMode(FLAME_DO_PIN, INPUT);
  pinMode(LED_PIN, OUTPUT);
  digitalWrite(LED_PIN, LOW);

  Serial.println();
  Serial.println("==========================================");
  Serial.println("  StoveAide - ESP32 Multi-WiFi System     ");
  Serial.println("==========================================");

  // --- 1. LED Self-Test ---
  Serial.print("Checking LED (GPIO " + String(LED_PIN) + ")... ");
  for (int i = 0; i < 2; i++) {
    digitalWrite(LED_PIN, HIGH);
    delay(250);
    digitalWrite(LED_PIN, LOW);
    delay(250);
  }
  Serial.println("✔ Blink test done");

  // --- 2. MLX90614 (Optional) ---
  Serial.print("Checking MLX90614 (IR Temp)... ");
  if (mlx.begin()) {
    double testTemp = mlx.readObjectTempC();
    if (!isnan(testTemp) && testTemp > -40.0 && testTemp < 380.0) {
      mlxAvailable = true;
      Serial.println("✔ Connected (" + String(testTemp) + " °C)");
    } else {
      mlxAvailable = false;
      Serial.println("✘ Invalid reading — using demo fallback");
    }
  } else {
    mlxAvailable = false;
    Serial.println("✘ NOT FOUND — using demo fallback");
  }

  // --- 3. MQ-2 & HW-072 ---
  int rawGas = 0;
  int gasPpm = readGasPpm(rawGas);
  Serial.println("MQ-2 Gas: raw " + String(rawGas) + "/4095 -> " + String(gasPpm) + " PPM");
  Serial.println("HW-072 Flame: " + String(digitalRead(FLAME_DO_PIN) == LOW ? "YES" : "NO"));

  // --- 4. Load Saved Wi-Fi Networks & Connect (or open Captive Portal) ---
  loadNetworksFromFlash();
  if (!connectViaSavedNetworks(15000)) {
    launchCaptivePortal();
  }

  syncNtpTime();

  // --- 5. Firebase Realtime Database ---
  config.host = FIREBASE_HOST;
  config.signer.tokens.legacy_token = FIREBASE_AUTH;
  config.timeout.serverResponse = 10 * 1000;

  Firebase.reconnectNetwork(true);
  fbdo.setBSSLBufferSize(4096, 1024);
  fbdo.setResponseSize(2048);
  fbdo.keepAlive(5, 5, 1);

  Firebase.begin(&config, &auth);
  Firebase.setReadTimeout(fbdo, 1000 * 30);
  Firebase.setwriteSizeLimit(fbdo, "tiny");

  Serial.println("[Firebase] Initialized Realtime Database.");

  if (WiFi.status() == WL_CONNECTED) {
    sendDeviceStatus(false);

    FirebaseJson cmdInit;
    cmdInit.set("targetState", false);
    cmdInit.set("lastCommandTimestamp", 0);
    cmdInit.set("requestedBy", "esp32_init");
    Firebase.updateNode(fbdo, String(DEVICE_PATH) + "/command", cmdInit);

    // Sync any extra Wi-Fi/hotspot networks previously saved in the app
    syncWifiConfigFromFirebase();
    sendSensorTelemetry();
  }

  Serial.println("------------------------------------------");
  Serial.println("Setup complete. Entering live loop...");
}

// ============================================================================
// Main Loop
// ============================================================================
void loop() {
  // Seamless multi-network failover if current Wi-Fi/hotspot drops
  if (WiFi.status() != WL_CONNECTED) {
    if (wifiLostSince == 0) {
      wifiLostSince = millis();
      Serial.println("[Wi-Fi] Connection lost — attempting failover to saved networks...");
    }

    if (wifiMulti.run() == WL_CONNECTED) {
      Serial.println("✔ Failover connected to: " + String(WiFi.SSID()) +
                     " | IP: " + WiFi.localIP().toString());
      wifiLostSince = 0;
      if (!ntpSynced) syncNtpTime();
      sendDeviceStatus(currentActualState);
    } else if (millis() - wifiLostSince > 20000) {
      // After 20s with no saved network available, open Captive Portal
      launchCaptivePortal();
      wifiLostSince = 0;
      if (WiFi.status() == WL_CONNECTED && !ntpSynced) {
        syncNtpTime();
      }
    } else {
      delay(500);
    }
    return;
  }

  wifiLostSince = 0;

  if (!Firebase.ready()) {
    Serial.println("[Firebase] Waiting for connection...");
    delay(1000);
    return;
  }

  unsigned long now = millis();

  if (now - lastPollTime >= POLL_INTERVAL_MS) {
    lastPollTime = now;
    pollLedCommand();
  }

  if (now - lastTelemetryTime >= TELEMETRY_INTERVAL_MS) {
    lastTelemetryTime = now;
    sendSensorTelemetry();
  }

  if (now - lastHeartbeatTime >= HEARTBEAT_INTERVAL_MS) {
    lastHeartbeatTime = now;
    currentActualState = (digitalRead(LED_PIN) == HIGH);
    sendDeviceStatus(currentActualState);
  }

  if (now - lastWifiSyncTime >= WIFI_SYNC_INTERVAL_MS) {
    lastWifiSyncTime = now;
    syncWifiConfigFromFirebase();
  }
}
