#include <WiFi.h>
#include <Wire.h>
#include <Adafruit_MLX90614.h>
#include <FirebaseESP32.h>
#include <esp_system.h>
#include <time.h>

// ============================================================================
// Wi-Fi & Firebase Configuration (Demo)
// ============================================================================
#define WIFI_SSID        "Mego Wifi"
#define WIFI_PASSWORD    "kyth119904"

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
// Set to true to send a demo fallback temperature when MLX90614 is not detected.
// Set to false to skip writing temperatureCelsius when MLX90614 is absent
// (useful if driving temperature from web_demo instead).
#define USE_SIMULATED_TEMP_FALLBACK true
#define SIMULATED_TEMP_STANDBY      28.0f
#define SIMULATED_TEMP_FLAME_ON     165.0f

// MQ-2 raw ADC (0-4095) to approximate PPM scaling for demo thresholds
// App thresholds: <=150 Safe, 151-399 Normal, >=400 Leak Detected
#define MQ2_MAX_PPM                 1000

// ============================================================================
// Timers
// ============================================================================
const unsigned long POLL_INTERVAL_MS      = 500;   // Poll LED command every 0.5s
const unsigned long TELEMETRY_INTERVAL_MS = 2000;  // Push sensor data every 2s
const unsigned long HEARTBEAT_INTERVAL_MS = 5000;  // Push device heartbeat every 5s

// ============================================================================
// Globals
// ============================================================================
Adafruit_MLX90614 mlx = Adafruit_MLX90614();
bool mlxAvailable = false;

FirebaseData fbdo;
FirebaseAuth auth;
FirebaseConfig config;

bool currentActualState = false;
bool ntpSynced = false;

unsigned long lastPollTime      = 0;
unsigned long lastTelemetryTime = 0;
unsigned long lastHeartbeatTime = 0;

// ============================================================================
// Helpers
// ============================================================================
void connectWiFi() {
  if (WiFi.status() == WL_CONNECTED) return;

  Serial.print("[Wi-Fi] Connecting to: ");
  Serial.println(WIFI_SSID);

  WiFi.mode(WIFI_STA);
  WiFi.begin(WIFI_SSID, WIFI_PASSWORD);

  int attempts = 0;
  while (WiFi.status() != WL_CONNECTED && attempts < 30) {
    delay(500);
    Serial.print(".");
    attempts++;
  }

  if (WiFi.status() == WL_CONNECTED) {
    Serial.println();
    Serial.println("✔ Wi-Fi Connected: " + String(WiFi.SSID()));
    Serial.println("  IP: " + WiFi.localIP().toString());
    Serial.println("  Signal: " + String(WiFi.RSSI()) + " dBm");
  } else {
    Serial.println("\n✘ Wi-Fi connection failed. Will retry in loop.");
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
  statusJson.set("lastHeartbeat", (int)epochSeconds);

  String statusPath = String(DEVICE_PATH) + "/status";
  if (Firebase.updateNode(fbdo, statusPath, statusJson)) {
    Serial.println("[Heartbeat] LED: " + String(actualState ? "ON" : "OFF") +
                   " | Epoch: " + String(epochSeconds) +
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

  // Use updateNode (PATCH) so activeMinutes, maxAlertMinutes, and lpgValveOpen
  // set by the Android app or web_demo are preserved.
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
  Serial.println("  StoveAide - ESP32 Sensor & LED System   ");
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
      Serial.println("✔ Connected");
      Serial.println("  Ambient Temp: " + String(mlx.readAmbientTempC()) + " °C");
      Serial.println("  Object Temp:  " + String(testTemp) + " °C");
    } else {
      mlxAvailable = false;
      Serial.println("✘ Invalid reading — using demo fallback");
    }
  } else {
    mlxAvailable = false;
    Serial.println("✘ NOT FOUND — using demo fallback");
  }

  // --- 3. MQ-2 Gas Sensor ---
  Serial.print("Checking MQ-2 (Gas Sensor)... ");
  int rawGas = 0;
  int gasPpm = readGasPpm(rawGas);
  if (rawGas > 0) {
    Serial.println("✔ Reading signal (raw " + String(rawGas) + "/4095 -> " + String(gasPpm) + " PPM)");
  } else {
    Serial.println("✘ No signal — Check VIN and D34 wiring");
  }

  // --- 4. HW-072 Flame Sensor ---
  Serial.print("Checking HW-072 (Flame Sensor)... ");
  bool flameNow = (digitalRead(FLAME_DO_PIN) == LOW);
  Serial.println("✔ Flame detected: " + String(flameNow ? "YES" : "NO"));

  // --- 5. Wi-Fi & NTP ---
  connectWiFi();
  syncNtpTime();

  // --- 6. Firebase Realtime Database ---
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

    // Ensure command path exists with default OFF
    FirebaseJson cmdInit;
    cmdInit.set("targetState", false);
    cmdInit.set("lastCommandTimestamp", 0);
    cmdInit.set("requestedBy", "esp32_init");
    Firebase.updateNode(fbdo, String(DEVICE_PATH) + "/command", cmdInit);

    // Push initial sensor reading right away
    sendSensorTelemetry();
  }

  Serial.println("------------------------------------------");
  Serial.println("Setup complete. Entering live loop...");
}

// ============================================================================
// Main Loop
// ============================================================================
void loop() {
  if (WiFi.status() != WL_CONNECTED) {
    connectWiFi();
    if (WiFi.status() == WL_CONNECTED && !ntpSynced) {
      syncNtpTime();
    }
    return;
  }

  if (!Firebase.ready()) {
    Serial.println("[Firebase] Waiting for connection...");
    delay(1000);
    return;
  }

  unsigned long now = millis();

  // 1. Poll LED command from Android app (every 500ms)
  if (now - lastPollTime >= POLL_INTERVAL_MS) {
    lastPollTime = now;
    pollLedCommand();
  }

  // 2. Push MQ-2 gas, HW-072 flame, and temp telemetry (every 2s)
  if (now - lastTelemetryTime >= TELEMETRY_INTERVAL_MS) {
    lastTelemetryTime = now;
    sendSensorTelemetry();
  }

  // 3. Send device online heartbeat (every 5s)
  if (now - lastHeartbeatTime >= HEARTBEAT_INTERVAL_MS) {
    lastHeartbeatTime = now;
    currentActualState = (digitalRead(LED_PIN) == HIGH);
    sendDeviceStatus(currentActualState);
  }
}
