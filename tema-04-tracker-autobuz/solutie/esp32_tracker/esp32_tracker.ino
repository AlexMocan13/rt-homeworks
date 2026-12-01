#include "config.h"
#include "connection.h"

enum TrackerState {
    STATE_IDLE,
    STATE_FAR,
    STATE_APPROACHING,
    STATE_ARRIVING,
    STATE_CONFIRMED
};

const char* const STATE_NAMES[] = {
    "IDLE", "FAR", "APPROACHING", "ARRIVING", "CONFIRMED"
};

struct SharedTracker {
    TrackerState current_state;
    char line[16];
    int distance_m;
};

SemaphoreHandle_t state_mutex = NULL;
QueueHandle_t button_queue = NULL;
SharedTracker tracker = {STATE_IDLE, "-", -1};

void led_task(void* pvParameters) {
    TickType_t last_wake = xTaskGetTickCount();
    const TickType_t period = pdMS_TO_TICKS(LED_PERIOD_MS);
    uint8_t tick_counter = 0;

    for (;;) {
        xSemaphoreTake(state_mutex, portMAX_DELAY);
        TrackerState st = tracker.current_state;
        xSemaphoreGive(state_mutex);

        bool led_on = false;
        switch (st) {
            case STATE_IDLE:
            case STATE_CONFIRMED:
                led_on = false;
                break;
            case STATE_FAR:
                led_on = (tick_counter % 10) < 5;
                break;
            case STATE_APPROACHING:
                led_on = (tick_counter % 2) == 0;
                break;
            case STATE_ARRIVING:
                led_on = true;
                break;
        }

        digitalWrite(LED_PIN, led_on ? LOW : HIGH);
        tick_counter++;

        xTaskDelayUntil(&last_wake, period);
    }
}

void heartbeat_task(void* pvParameters) {
    TickType_t last_wake = xTaskGetTickCount();
    const TickType_t period = pdMS_TO_TICKS(HEARTBEAT_PERIOD_MS);

    for (;;) {
        xSemaphoreTake(state_mutex, portMAX_DELAY);
        TrackerState st = tracker.current_state;
        xSemaphoreGive(state_mutex);

        char msg[64];
        snprintf(msg, sizeof(msg), "%s;%lld;%s",
                 DEVICE_ID, (long long)epoch_ms(), STATE_NAMES[st]);
        mqtt_publish("status", msg);

        xTaskDelayUntil(&last_wake, period);
    }
}

void button_task(void* pvParameters) {
    uint32_t press_ms = 0;
    bool has_accepted = false;
    uint32_t last_accepted_ms = 0;

    for (;;) {
        if (xQueueReceive(button_queue, &press_ms, portMAX_DELAY) == pdTRUE) {
            if (has_accepted && (press_ms - last_accepted_ms < MIN_INTERARRIVAL_MS)) {
                Serial.println("[buton] apăsare respinsă (debounce)");
                continue;
            }

            has_accepted = true;
            last_accepted_ms = press_ms;

            xSemaphoreTake(state_mutex, portMAX_DELAY);
            tracker.current_state = STATE_CONFIRMED;
            xSemaphoreGive(state_mutex);

            char msg[64];
            snprintf(msg, sizeof(msg), "CONFIRMED;%lld", (long long)epoch_ms());
            mqtt_publish("confirm", msg);

            Serial.println("[buton] Urcare confirmată! Trimis CONFIRMED pe MQTT.");
        }
    }
}

void IRAM_ATTR button_isr(void) {
    if (button_queue == NULL) return;
    uint32_t press_ms = xTaskGetTickCountFromISR() * portTICK_PERIOD_MS;
    BaseType_t woken = pdFALSE;
    xQueueSendFromISR(button_queue, &press_ms, &woken);
    portYIELD_FROM_ISR(woken);
}

void command_received(const char* text) {
    Serial.printf("[mqtt] comandă primită: %s\n", text);

    char buf[COMMAND_MAX_LEN];
    strncpy(buf, text, sizeof(buf) - 1);
    buf[sizeof(buf) - 1] = '\0';

    char* status_tok = strtok(buf, ";");
    char* line_tok = strtok(NULL, ";");
    char* dist_tok = strtok(NULL, ";");
    if (!status_tok) return;

    TrackerState new_state = STATE_IDLE;
    bool valid = true;
    if (strcmp(status_tok, "IDLE") == 0) new_state = STATE_IDLE;
    else if (strcmp(status_tok, "FAR") == 0) new_state = STATE_FAR;
    else if (strcmp(status_tok, "APPROACHING") == 0) new_state = STATE_APPROACHING;
    else if (strcmp(status_tok, "ARRIVING") == 0) new_state = STATE_ARRIVING;
    else valid = false;

    if (!valid) return;

    xSemaphoreTake(state_mutex, portMAX_DELAY);
    if (tracker.current_state != STATE_CONFIRMED || new_state == STATE_IDLE) {
        tracker.current_state = new_state;
        if (line_tok) {
            strncpy(tracker.line, line_tok, sizeof(tracker.line) - 1);
            tracker.line[sizeof(tracker.line) - 1] = '\0';
        }
        tracker.distance_m = dist_tok ? atoi(dist_tok) : -1;
    }
    xSemaphoreGive(state_mutex);
}

void setup() {
    Serial.begin(115200);
    Serial.setTxTimeoutMs(0);
    uint32_t t = millis();
    while (!Serial && millis() - t < 3000) delay(10);
    delay(200);
    Serial.printf("=== tema 04: STUDENT %s, DEVICE_ID %s ===\n", STUDENT, DEVICE_ID);

    pinMode(LED_PIN, OUTPUT);
    digitalWrite(LED_PIN, HIGH);
    pinMode(BUTTON_PIN, INPUT_PULLUP);

    wifi_connect();
    time_sync();

    state_mutex = xSemaphoreCreateMutex();
    button_queue = xQueueCreate(10, sizeof(uint32_t));

    mqtt_start();

    xTaskCreate(button_task, "button", 4096, NULL, 5, NULL);
    xTaskCreate(led_task, "led", 4096, NULL, 4, NULL);
    xTaskCreate(heartbeat_task, "heartbeat", 4096, NULL, 3, NULL);

    attachInterrupt(digitalPinToInterrupt(BUTTON_PIN), button_isr, FALLING);
}

void loop() {
    delay(1000);
}