package sim;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/** 센서 모드: 2초마다 telemetry, 명령을 받으면 실행하고 ack. */
final class Sensor extends Device {

    private final String base;
    private long seq;
    private double temp, humi;
    private boolean held;                 // 손으로 쥔 상태(온도가 오른다)
    private final Map<String, String> done = new HashMap<>();   // 처리한 commandId → 그때의 결과
    private final Deque<String> doneOrder = new ArrayDeque<>();

    Sensor(Options opt) {
        super(opt);
        base = "lab/" + opt.team + "/device/" + opt.serial;
        temp = opt.temp;
        humi = opt.humi;
    }

    @Override
    protected String connectionTopic() {
        return base + "/connection";
    }

    @Override
    protected String connectionBody(String state) {
        return Json.write(Json.obj("serial", opt.serial, "connectionState", state, "ts", now()));
    }

    @Override
    protected long periodMs() {
        return 2000;
    }

    @Override
    protected void tick() {
        double target = held ? Math.max(opt.temp, 30.5) : opt.temp;
        temp += (target - temp) * 0.25 + (random.nextDouble() - 0.5) * 0.2;
        humi += (opt.humi - humi) * 0.25 + (random.nextDouble() - 0.5) * 0.6;
        seq++;
        String body = Json.write(Json.obj(
                "serial", opt.serial,
                "seq", seq,
                "ts", now(),
                "temp", round(temp),
                "humi", round(Math.max(0, Math.min(100, humi))),
                "pressure", round(1012.6 + (random.nextDouble() - 0.5) * 0.4),
                "battery", (int) Math.round(battery),
                "uptime", uptimeSec()));
        report(base + "/telemetry", body, "telemetry seq=" + seq + " temp=" + round(temp) + " humi=" + round(humi));
    }

    @Override
    protected void subscribe() {
        mqtt.subscribe(base + "/command", 1);
    }

    @Override
    protected void onMessage(String topic, String payload) {
        if (!topic.equals(base + "/command")) {
            return;
        }
        Map<String, Object> cmd;
        try {
            cmd = Json.object(payload);
        } catch (IllegalArgumentException e) {
            print("명령을 읽지 못함(JSON 아님): " + payload);
            return;
        }
        if (!(cmd.get("commandId") instanceof String id) || id.isBlank()) {
            print("commandId 가 없는 명령은 무시합니다: " + payload);
            return;
        }
        String status = done.get(id);
        if (status != null) {
            print("이미 처리한 명령 " + id + " → 다시 실행하지 않고 ack 만 다시 보냄");
        } else {
            status = execute(cmd) ? "DONE" : "FAILED";
            done.put(id, status);
            doneOrder.addLast(id);
            if (doneOrder.size() > 50) {
                done.remove(doneOrder.removeFirst());
            }
        }
        mqtt.publish(base + "/ack", Json.write(Json.obj("commandId", id, "status", status, "seq", seq)), 1, false);
    }

    private boolean execute(Map<String, Object> cmd) {
        Object name = cmd.get("cmd");
        Map<?, ?> args = cmd.get("args") instanceof Map<?, ?> m ? m : Map.of();
        if ("beep".equals(name)) {
            print("명령 beep → 삐빅");
            return true;
        }
        if ("text".equals(name) && args.get("text") instanceof String text) {
            print("명령 text → 화면에 \"" + text + "\"");
            return true;
        }
        if ("band".equals(name) && args.get("color") instanceof String color
                && Set.of("RED", "GREEN", "YELLOW", "OFF").contains(color)) {
            print("명령 band → 색 띠 " + color);
            return true;
        }
        print("실행할 수 없는 명령 → FAILED: " + Json.write(cmd));
        return false;
    }

    @Override
    protected void resetCounters() {
        seq = 0;
        done.clear();
        doneOrder.clear();
    }

    @Override
    protected boolean onKey(String key) {
        switch (key) {
            case "h" -> {
                held = !held;
                print(held ? "손으로 쥠: 온도가 30도 위로 올라갑니다" : "손을 뗌: 온도가 기준값으로 내려갑니다");
            }
            case "m" -> {
                humi = 85;
                print("입김: 습도가 85% 로 뛰었다가 내려갑니다");
            }
            default -> {
                return false;
            }
        }
        return true;
    }

    @Override
    protected String keysHelp() {
        return "키(누르고 Enter): h 손으로 쥐기/떼기 · m 입김 · s 10초 침묵 · r 재부팅 흉내 · x 전원 끄기(유언) · q 끝내기";
    }

    private static BigDecimal round(double v) {
        return BigDecimal.valueOf(v).setScale(1, RoundingMode.HALF_UP);
    }
}
