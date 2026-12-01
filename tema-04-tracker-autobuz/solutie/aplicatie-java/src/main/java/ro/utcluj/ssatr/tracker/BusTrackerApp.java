package ro.utcluj.ssatr.tracker;

import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken;
import org.eclipse.paho.client.mqttv3.MqttCallback;
import org.eclipse.paho.client.mqttv3.MqttClient;
import org.eclipse.paho.client.mqttv3.MqttConnectOptions;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.FileInputStream;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Scanner;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

public class BusTrackerApp {

    record LineInfo(int routeId, String line, String name, String type) {}
    record DirectionInfo(String tripId, String headsign, JSONArray stops) {}
    record StopInfo(int id, String name, double lat, double lon) {}
    record VehiclePos(int id, String label, double lat, double lon, double speed, long receivedAtMs) {}

    public static void main(String[] args) throws Exception {
        Properties cfg = loadConfig();
        String apiUrl = cfg.getProperty("API_URL", "https://control.aut.utcluj.ro/publictransport");
        String apiKey = cfg.getProperty("API_KEY");
        String rabbitHost = cfg.getProperty("RABBIT_HOST", "control.aut.utcluj.ro");
        int rabbitPort = Integer.parseInt(cfg.getProperty("RABBIT_PORT", "11156"));
        String rabbitUser = cfg.getProperty("RABBIT_USER");
        String rabbitPass = cfg.getProperty("RABBIT_PASS");
        String mqttBroker = cfg.getProperty("MQTT_BROKER", "tcp://control.aut.utcluj.ro:11188");
        String student = cfg.getProperty("STUDENT", "mocan-alex");
        AtomicReference<String> deviceId = new AtomicReference<>(cfg.getProperty("DEFAULT_DEVICE_ID", "esp32-850928"));
        AtomicBoolean confirmed = new AtomicBoolean(false);

        if (apiKey == null || apiKey.startsWith("PUNE_")) {
            System.err.println("Eroare: Completeaza secrets.properties cu cheia API si contul RabbitMQ!");
            return;
        }

        MqttClient mqtt = new MqttClient(mqttBroker, student + "-java-" + UUID.randomUUID(), new MemoryPersistence());
        MqttConnectOptions mqttOpts = new MqttConnectOptions();
        mqttOpts.setAutomaticReconnect(true);
        mqttOpts.setCleanSession(true);

        mqtt.setCallback(new MqttCallback() {
            @Override
            public void connectionLost(Throwable cause) {
                System.out.println("[MQTT] Conexiune pierduta, se reincearca...");
            }

            @Override
            public void messageArrived(String topic, MqttMessage message) {
                String payload = new String(message.getPayload(), StandardCharsets.UTF_8);
                String[] parts = topic.split("/");
                if (parts.length >= 5) {
                    String dev = parts[3];
                    String kind = parts[4];
                    if ("status".equals(kind)) {
                        deviceId.set(dev);
                    } else if ("confirm".equals(kind) && payload.startsWith("CONFIRMED")) {
                        if (confirmed.compareAndSet(false, true)) {
                            System.out.println("\n==========================================");
                            System.out.println("[ESP32 -> JAVA] Confirmare primita de la " + dev + "!");
                            System.out.println("Utilizatorul a urcat in autobuz. Oprire urmarire.");
                            System.out.println("==========================================");
                        }
                    }
                }
            }

            @Override
            public void deliveryComplete(IMqttDeliveryToken token) {}
        });

        mqtt.connect(mqttOpts);
        mqtt.subscribe("ssatr/" + student + "/devices/+/status", 1);
        mqtt.subscribe("ssatr/" + student + "/devices/+/confirm", 1);
        System.out.println("[MQTT] Conectat la " + mqttBroker + " (device tinta: " + deviceId.get() + ")");

        HttpClient http = HttpClient.newHttpClient();
        JSONObject linesJson = fetchJson(http, apiUrl + "/api/lines", apiKey);
        JSONArray linesArr = linesJson.getJSONArray("lines");

        List<LineInfo> lines = new ArrayList<>();
        for (int i = 0; i < linesArr.length(); i++) {
            JSONObject obj = linesArr.getJSONObject(i);
            lines.add(new LineInfo(
                    obj.getInt("route_id"),
                    obj.getString("line"),
                    obj.optString("name", ""),
                    obj.optString("type", "autobuz")
            ));
        }

        Scanner scanner = new Scanner(System.in, StandardCharsets.UTF_8);
        System.out.println("\n=== LINII DISPONIBILE CTP CLUJ ===");
        for (int i = 0; i < lines.size(); i++) {
            LineInfo l = lines.get(i);
            System.out.printf("%3d) Linia %-5s (%s) - %s%n", i + 1, l.line(), l.type(), l.name());
        }

        System.out.print("\nAlege numarul liniei (1-" + lines.size() + "): ");
        int lineChoice = Integer.parseInt(scanner.nextLine().trim()) - 1;
        LineInfo selectedLine = lines.get(lineChoice);

        JSONObject routeJson = fetchJson(http, apiUrl + "/api/line?route_id=" + selectedLine.routeId(), apiKey);
        JSONArray dirsArr = routeJson.getJSONArray("directions");
        List<DirectionInfo> directions = new ArrayList<>();
        for (int i = 0; i < dirsArr.length(); i++) {
            JSONObject d = dirsArr.getJSONObject(i);
            directions.add(new DirectionInfo(
                    d.getString("trip_id"),
                    d.optString("headsign", "Sens " + (i + 1)),
                    d.getJSONArray("stops")
            ));
        }

        System.out.println("\n=== SENSURI PENTRU LINIA " + selectedLine.line() + " ===");
        for (int i = 0; i < directions.size(); i++) {
            System.out.printf("%d) Spre %s (trip_id=%s)%n", i + 1, directions.get(i).headsign(), directions.get(i).tripId());
        }
        System.out.print("Alege sensul (1-" + directions.size() + "): ");
        int dirChoice = Integer.parseInt(scanner.nextLine().trim()) - 1;
        DirectionInfo selectedDir = directions.get(dirChoice);

        List<StopInfo> stops = new ArrayList<>();
        for (int i = 0; i < selectedDir.stops().length(); i++) {
            JSONObject s = selectedDir.stops().getJSONObject(i);
            stops.add(new StopInfo(
                    s.getInt("id"),
                    s.getString("name"),
                    s.getDouble("lat"),
                    s.getDouble("lon")
            ));
        }

        System.out.println("\n=== STATII PE SENSUL SPRE " + selectedDir.headsign() + " ===");
        for (int i = 0; i < stops.size(); i++) {
            System.out.printf("%2d) %s%n", i + 1, stops.get(i).name());
        }
        System.out.print("Alege statia ta (1-" + stops.size() + "): ");
        int stopChoice = Integer.parseInt(scanner.nextLine().trim()) - 1;
        StopInfo selectedStop = stops.get(stopChoice);

        System.out.printf("%nUrmarim linia %s spre %s, statia \"%s\" (%.5f, %.5f).%n",
                selectedLine.line(), selectedDir.headsign(), selectedStop.name(), selectedStop.lat(), selectedStop.lon());
        System.out.println("Se asteapta pozitii din RabbitMQ (cluj.vehicles)... Apasa BOOT pe ESP32 cand urci.\n");

        ConnectionFactory factory = new ConnectionFactory();
        factory.setHost(rabbitHost);
        factory.setPort(rabbitPort);
        factory.setUsername(rabbitUser);
        factory.setPassword(rabbitPass);

        Connection rabbitConn = factory.newConnection();
        Channel channel = rabbitConn.createChannel();
        channel.exchangeDeclare("cluj.vehicles", "fanout");
        String queueName = channel.queueDeclare().getQueue();
        channel.queueBind(queueName, "cluj.vehicles", "");

        Map<Integer, VehiclePos> activeVehicles = new ConcurrentHashMap<>();

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                publishCommand(mqtt, student, deviceId.get(), "IDLE;-;-");
                channel.close();
                rabbitConn.close();
                mqtt.disconnect();
                mqtt.close();
            } catch (Exception ignored) {}
        }));

        channel.basicConsume(queueName, true, (tag, delivery) -> {
            if (confirmed.get()) return;

            String jsonStr = new String(delivery.getBody(), StandardCharsets.UTF_8);
            JSONObject v = new JSONObject(jsonStr);

            if (v.optInt("route_id", -1) != selectedLine.routeId()) return;
            if (!v.has("lat") || !v.has("lon") || v.isNull("lat") || v.isNull("lon")) return;
            if (v.optInt("age", 0) > 180) return;

            String vehTrip = v.isNull("trip_id") ? "" : v.optString("trip_id", "");
            if (!vehTrip.isEmpty() && !vehTrip.equals(selectedDir.tripId())) return;

            int vehId = v.getInt("id");
            String label = v.optString("label", String.valueOf(vehId));
            double lat = v.getDouble("lat");
            double lon = v.getDouble("lon");
            double speed = v.optDouble("speed", 0.0);

            long now = System.currentTimeMillis();
            activeVehicles.put(vehId, new VehiclePos(vehId, label, lat, lon, speed, now));
            activeVehicles.entrySet().removeIf(e -> now - e.getValue().receivedAtMs() > 120_000);

            VehiclePos closest = null;
            double minDist = Double.MAX_VALUE;
            for (VehiclePos vp : activeVehicles.values()) {
                double d = haversineMeters(vp.lat(), vp.lon(), selectedStop.lat(), selectedStop.lon());
                if (d < minDist) {
                    minDist = d;
                    closest = vp;
                }
            }

            if (closest != null) {
                long distM = Math.round(minDist);
                String status;
                if (distM < 300) {
                    status = "ARRIVING";
                } else if (distM <= 1000) {
                    status = "APPROACHING";
                } else {
                    status = "FAR";
                }

                String cmd = status + ";" + selectedLine.line() + ";" + distM;
                publishCommand(mqtt, student, deviceId.get(), cmd);
                System.out.printf("[TRACKER] Vehicul #%s | distanta = %d m | viteza = %.0f km/h -> trimis %s%n",
                        closest.label(), distM, closest.speed(), cmd);
            }
        }, tag -> {});

        while (!confirmed.get()) {
            Thread.sleep(500);
        }

        Thread.sleep(1500);
        System.exit(0);
    }

    private static void publishCommand(MqttClient mqtt, String student, String deviceId, String payload) {
        try {
            if (mqtt.isConnected()) {
                String topic = "ssatr/" + student + "/devices/" + deviceId + "/commands";
                MqttMessage msg = new MqttMessage(payload.getBytes(StandardCharsets.UTF_8));
                msg.setQos(1);
                mqtt.publish(topic, msg);
            }
        } catch (Exception e) {
            System.err.println("[MQTT] Eroare la trimitere: " + e.getMessage());
        }
    }

    private static JSONObject fetchJson(HttpClient client, String url, String apiKey) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .header("X-API-Key", apiKey)
                .GET()
                .build();
        HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() != 200) {
            throw new RuntimeException("Eroare HTTP " + resp.statusCode() + " la " + url + ": " + resp.body());
        }
        return new JSONObject(resp.body());
    }

    private static Properties loadConfig() throws Exception {
        Properties props = new Properties();
        try (InputStream in = new FileInputStream("secrets.properties")) {
            props.load(in);
        }
        return props;
    }

    private static double haversineMeters(double lat1, double lon1, double lat2, double lon2) {
        double R = 6371000.0;
        double dLat = Math.toRadians(lat2 - lat1);
        double dLon = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        return R * 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
    }
}