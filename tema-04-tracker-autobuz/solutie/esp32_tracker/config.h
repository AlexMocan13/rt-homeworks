#pragma once

#include <Arduino.h>

const char* const WIFI_SSID = "NUME_WIFI";
const char* const WIFI_PASSWORD = "PAROLA_WIFI";

const char* const BROKER_URI = "mqtt://control.aut.utcluj.ro:11188";
const char* const NTP_SERVER = "pool.ntp.org";
const char* const STUDENT = "mocan-alex";

extern const char* const DEVICE_ID;

const int BUTTON_PIN = 9;  
const int LED_PIN = 8;    

const uint32_t LED_PERIOD_MS = 100;         
const uint32_t HEARTBEAT_PERIOD_MS = 2000;  
const uint32_t MIN_INTERARRIVAL_MS = 1000;  

inline void make_topic(char* buf, size_t size, const char* kind) {
    snprintf(buf, size, "ssatr/%s/devices/%s/%s", STUDENT, DEVICE_ID, kind);
}