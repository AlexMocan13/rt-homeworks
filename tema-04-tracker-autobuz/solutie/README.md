# Tema 04 - Tracker personal de autobuz pe ESP32-C3

Aplicație care urmărește în timp real poziția autobuzelor CTP Cluj și afișează pe LED-ul unei plăci ESP32-C3 cât de aproape este vehiculul de stația aleasă.

## Arhitectură

1. **Aplicația Java (`aplicatie-java`)**: ia lista liniilor și stațiilor din API-ul REST CTP Cluj, citește pozițiile live ale vehiculelor din RabbitMQ (exchange `cluj.vehicles`, printr-o coadă proprie temporară), calculează distanța în metri până la stația aleasă și trimite starea pe MQTT către placă.
2. **Placa ESP32-C3 (`esp32_tracker`)**: primește starea prin MQTT, controlează ritmul de clipire al LED-ului și trimite confirmarea înapoi în Java când utilizatorul apasă butonul `BOOT`.

```mermaid
flowchart LR
    API["API REST CTP Cluj<br/>(linii și stații)"]
    RMQ(("RabbitMQ<br/>cluj.vehicles"))
    JAVA["Aplicația Java"]
    MQTT(("Broker MQTT"))
    ESP["ESP32-C3<br/>(LED + BOOT)"]

    API --> JAVA
    RMQ --> JAVA
    JAVA -- "commands" --> MQTT
    MQTT --> ESP
    ESP -- "confirm / status" --> MQTT
    MQTT --> JAVA
```
```text
+----------------------+      +----------------------+
|  API REST CTP Cluj   |      |       RabbitMQ       |
|  (linii și stații)   |      |   (cluj.vehicles)    |
+----------+-----------+      +----------+-----------+
           |                             |
           | HTTP GET                    | GPS live
           v                             v
     +------------------------------------------+
     |              Aplicația Java              |
     |   (filtrare + calcul distanță stație)    |
     +-----+------------------------------+-----+
           |                              ^
           | commands (MQTT)              | confirm / status
           v                              |
     +------------------------------------------+
     |               Broker MQTT                |
     +-----+------------------------------+-----+
           |                              ^
           | FAR / APPROACHING / ARRIVING | CONFIRMED (BOOT)
           v                              |
     +------------------------------------------+
     |              Placă ESP32-C3              |
     |         (LED semnalizare + BOOT)         |
     +------------------------------------------+
```
## Mesaje MQTT

Comunicația folosește QoS 1 sub prefixul `ssatr/mocan-alex/devices/<device_id>/`:

- `.../commands` (Java -> ESP32): `<STARE>;<LINIE>;<DISTANTA_M>` (ex: `APPROACHING;49;424`). Transmite starea calculată și distanța până la stație.
- `.../status` (ESP32 -> Java): `<device_id>;<epoch_ms>;<STARE>`. Trimis la fiecare 2 secunde pentru ca aplicația Java să detecteze automat ID-ul plăcii.
- `.../confirm` (ESP32 -> Java): `CONFIRMED;<epoch_ms>`. Trimis la apăsarea butonului `BOOT` pentru a opri urmărirea.

## Semnificația LED-ului și a butonului BOOT

LED-ul de pe placă (`GPIO 8`, activ pe `LOW`) indică distanța până la cel mai apropiat vehicul de pe linia și sensul ales:

- **Stins (`IDLE` / `CONFIRMED`)**: nu se urmărește nicio linie sau utilizatorul a confirmat deja urcarea.
- **Clipește lent, 1 Hz (`FAR`, peste 1000 m)**: autobuzul este încă departe de stație.
- **Clipește rapid, 5 Hz (`APPROACHING`, între 300 m și 1000 m)**: autobuzul se apropie, utilizatorul trebuie să plece spre stație.
- **Aprins continuu (`ARRIVING`, sub 300 m)**: autobuzul ajunge sau este în stație.

**Butonul `BOOT` (`GPIO 9`)** este configurat cu `INPUT_PULLUP` și tratat printr-o întrerupere pe front căzător (`FALLING`). La apăsare, placa stinge LED-ul, trece în starea `CONFIRMED` și trimite confirmarea pe MQTT către aplicația Java.

## Taskuri FreeRTOS pe ESP32-C3

Pe placă rulează 3 taskuri sincronizate printr-un mutex (`state_mutex`) pentru starea curentă și o coadă (`button_queue`) pentru evenimentele de la buton:

1. `button_task` (sporadic, prioritate 5): așteaptă în coadă timestamp-ul trimis din întreruperea `button_isr`, ignoră apăsările repetate la mai puțin de 1000 ms (debounce), trece starea în `CONFIRMED` și publică mesajul pe MQTT. Are prioritatea cea mai mare ca să răspundă imediat la apăsarea utilizatorului.
2. `led_task` (periodic la 100 ms, prioritate 4): citește starea curentă și aprinde sau stinge LED-ul la intervale de 100 ms, suficient pentru clipirea rapidă de 5 Hz și cea lentă de 1 Hz.
3. `heartbeat_task` (periodic la 2000 ms, prioritate 3): trimite periodic starea curentă pe topic-ul `status`; are prioritatea cea mai mică deoarece nu afectează funcționarea în timp real.

## Cum se rulează

### ESP32-C3
1. Se deschide `solutie/esp32_tracker/esp32_tracker.ino` în Arduino IDE.
2. Se completează `WIFI_SSID` și `WIFI_PASSWORD` în `config.h`.
3. Se încarcă codul pe placa **ESP32C3 Dev Module**.

### Aplicația Java
1. Se pornește aplicația din IntelliJ IDEA (clasa `BusTrackerApp`) sau din terminal:
   ```bash
   cd solutie/aplicatie-java
   mvn compile exec:java
   ```
2. Se aleg din consolă linia, sensul și stația dorită, iar la sosirea autobuzului se apasă butonul `BOOT` de pe placă.