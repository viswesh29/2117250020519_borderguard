#include "secrets.h"
#include "esp_camera.h"
#include "img_converters.h"
#include <WiFi.h>
#include "esp_http_server.h"
#include "soc/soc.h"
#include "soc/rtc_cntl_reg.h"

// AI-Thinker ESP32-CAM + RHYX M21-45 (GC2145)
#define PWDN_GPIO_NUM     32
#define RESET_GPIO_NUM    -1
#define XCLK_GPIO_NUM      0
#define SIOD_GPIO_NUM     26
#define SIOC_GPIO_NUM     27
#define Y9_GPIO_NUM       35
#define Y8_GPIO_NUM       34
#define Y7_GPIO_NUM       39
#define Y6_GPIO_NUM       36
#define Y5_GPIO_NUM       21
#define Y4_GPIO_NUM       19
#define Y3_GPIO_NUM       18
#define Y2_GPIO_NUM        5
#define VSYNC_GPIO_NUM    25
#define HREF_GPIO_NUM     23
#define PCLK_GPIO_NUM     22

httpd_handle_t stream_httpd = NULL;
httpd_handle_t main_httpd = NULL;

static esp_err_t stream_handler(httpd_req_t *req) {
  esp_err_t res = ESP_OK;
  char part_buf[128];

  httpd_resp_set_type(req, "multipart/x-mixed-replace;boundary=frame");
  httpd_resp_set_hdr(req, "Access-Control-Allow-Origin", "*");

  while (true) {
    camera_fb_t *fb = esp_camera_fb_get();

    if (!fb) {
      Serial.println("Camera frame capture failed");
      return ESP_FAIL;
    }

    uint8_t *jpg_buf = NULL;
    size_t jpg_len = 0;

    bool converted = frame2jpg(fb, 80, &jpg_buf, &jpg_len);
    esp_camera_fb_return(fb);

    if (!converted || jpg_buf == NULL) {
      Serial.println("GC2145 JPEG conversion failed");
      if (jpg_buf != NULL) free(jpg_buf);
      return ESP_FAIL;
    }

    size_t hlen = snprintf(
      part_buf, sizeof(part_buf),
      "--frame\r\nContent-Type: image/jpeg\r\nContent-Length: %u\r\n\r\n",
      (unsigned int)jpg_len
    );

    res = httpd_resp_send_chunk(req, part_buf, hlen);

    if (res == ESP_OK) {
      res = httpd_resp_send_chunk(req, (const char *)jpg_buf, jpg_len);
    }

    if (res == ESP_OK) {
      res = httpd_resp_send_chunk(req, "\r\n", 2);
    }

    free(jpg_buf);

    if (res != ESP_OK) {
      Serial.println("Browser stream disconnected");
      break;
    }

    delay(30);
  }

  return res;
}

static esp_err_t capture_handler(httpd_req_t *req) {
  camera_fb_t *fb = esp_camera_fb_get();

  if (!fb) {
    httpd_resp_send_500(req);
    return ESP_FAIL;
  }

  uint8_t *jpg_buf = NULL;
  size_t jpg_len = 0;

  bool converted = frame2jpg(fb, 80, &jpg_buf, &jpg_len);
  esp_camera_fb_return(fb);

  if (!converted || jpg_buf == NULL) {
    if (jpg_buf != NULL) free(jpg_buf);
    httpd_resp_send_500(req);
    return ESP_FAIL;
  }

  httpd_resp_set_type(req, "image/jpeg");
  httpd_resp_set_hdr(req, "Access-Control-Allow-Origin", "*");

  esp_err_t res = httpd_resp_send(
    req, (const char *)jpg_buf, jpg_len
  );

  free(jpg_buf);
  return res;
}

void startServers() {
  httpd_uri_t stream_uri = { .uri = "/stream", .method = HTTP_GET, .handler = stream_handler, .user_ctx = NULL };
  httpd_uri_t capture_uri = { .uri = "/capture", .method = HTTP_GET, .handler = capture_handler, .user_ctx = NULL };

  httpd_config_t cfg80 = HTTPD_DEFAULT_CONFIG();
  cfg80.server_port = 80;
  cfg80.ctrl_port = 32768;
  esp_err_t err80 = httpd_start(&main_httpd, &cfg80);
  Serial.printf("HTTP port 80 start: 0x%x\\n", err80);

  if (err80 == ESP_OK) {
    Serial.printf("Port 80 stream handler: 0x%x\\n",
      httpd_register_uri_handler(main_httpd, &stream_uri));
    Serial.printf("Port 80 capture handler: 0x%x\\n",
      httpd_register_uri_handler(main_httpd, &capture_uri));
  }

  httpd_config_t cfg81 = HTTPD_DEFAULT_CONFIG();
  cfg81.server_port = 81;
  cfg81.ctrl_port = 32769;

  esp_err_t err81 = httpd_start(&stream_httpd, &cfg81);
  Serial.printf("HTTP port 81 start: 0x%x\\n", err81);

  if (err81 == ESP_OK) {
    Serial.printf("Port 81 stream handler: 0x%x\\n",
      httpd_register_uri_handler(stream_httpd, &stream_uri));
  }
}

void setup() {
  WRITE_PERI_REG(RTC_CNTL_BROWN_OUT_REG, 0);
  pinMode(PWDN_GPIO_NUM, OUTPUT);
  digitalWrite(PWDN_GPIO_NUM, HIGH); // Keep camera powered down until Wi-Fi is online

  Serial.begin(115200);
  Serial.setDebugOutput(false);
  delay(400);

  WiFi.mode(WIFI_STA);
  WiFi.setSleep(false);
  WiFi.setTxPower(WIFI_POWER_11dBm);

  const char* ssids[] = {"V Planet ", "V Planet"};
  for (int attempt = 0; attempt < 2 && WiFi.status() != WL_CONNECTED; attempt++) {
    for (int s = 0; s < 2 && WiFi.status() != WL_CONNECTED; s++) {
      WiFi.disconnect();
      delay(200);
      WiFi.begin(ssids[s], WIFI_PASS);
      for (int i = 0; i < 15 && WiFi.status() != WL_CONNECTED; i++) {
        delay(400);
      }
    }
  }

  // Fallback AP mode if "V Planet " is 5GHz or out of range (connect laptop to BorderGuard-CAM)
  if (WiFi.status() != WL_CONNECTED) {
    WiFi.mode(WIFI_AP);
    WiFi.softAP("BorderGuard-CAM", "12345678");
  }

  digitalWrite(PWDN_GPIO_NUM, LOW);
  delay(150);

  camera_config_t config = {};
  config.ledc_channel = LEDC_CHANNEL_0;
  config.ledc_timer = LEDC_TIMER_0;
  config.pin_d0 = Y2_GPIO_NUM;
  config.pin_d1 = Y3_GPIO_NUM;
  config.pin_d2 = Y4_GPIO_NUM;
  config.pin_d3 = Y5_GPIO_NUM;
  config.pin_d4 = Y6_GPIO_NUM;
  config.pin_d5 = Y7_GPIO_NUM;
  config.pin_d6 = Y8_GPIO_NUM;
  config.pin_d7 = Y9_GPIO_NUM;
  config.pin_xclk = XCLK_GPIO_NUM;
  config.pin_pclk = PCLK_GPIO_NUM;
  config.pin_vsync = VSYNC_GPIO_NUM;
  config.pin_href = HREF_GPIO_NUM;
  config.pin_sccb_sda = SIOD_GPIO_NUM;
  config.pin_sccb_scl = SIOC_GPIO_NUM;
  config.pin_pwdn = PWDN_GPIO_NUM;
  config.pin_reset = RESET_GPIO_NUM;
  config.xclk_freq_hz = 10000000;
  config.pixel_format = PIXFORMAT_RGB565;
  config.grab_mode = CAMERA_GRAB_WHEN_EMPTY;
  config.frame_size = FRAMESIZE_QQVGA;
  config.fb_count = 1;
  config.fb_location = CAMERA_FB_IN_PSRAM;

  Serial.println("Initializing GC2145 camera...");

  esp_err_t camera_err = esp_camera_init(&config);

  if (camera_err != ESP_OK) {
    Serial.printf("CAM_INIT_FAILED: 0x%x\\n", camera_err);
    delay(5000);
    ESP.restart();
  }

  Serial.println("CAMERA_INIT_OK");

  if (WiFi.getMode() == WIFI_STA && WiFi.status() == WL_CONNECTED) {
    Serial.print("CAM_IP: http://");
    Serial.println(WiFi.localIP());
  } else {
    Serial.print("CAM_AP_IP: http://");
    Serial.println(WiFi.softAPIP());
  }

  startServers();
  Serial.println("BORDERGUARD CAMERA STARTUP COMPLETE");
}

void loop() {
  delay(1000);
}
