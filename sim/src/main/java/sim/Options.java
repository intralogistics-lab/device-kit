package sim;

import java.net.URI;

/** 실행 옵션. "--name value" 와 "--name=value" 를 모두 받는다. */
final class Options {

    String mode;                 // sensor | robot
    String team = "t01";
    String serial;
    String host = "localhost";
    int port = 1883;
    String user = "t01";
    String pass = "t01-pass";
    boolean badJson, reorder, restart, auto, quiet;
    int silentSec;               // 0 이면 침묵하지 않음
    String startNode = "N-0001";
    double temp = 23.5, humi = 48.0;
    int battery = 87;
    int keepAliveSec = 15;
    double periodScale = 1;      // 시험에서 주기를 줄일 때 쓴다

    static final String USAGE = """
            사용법
              java -jar device-sim.jar --mode sensor --team t01 --serial AMR-SIM1 --broker tcp://localhost:1883 --user t01 --pass t01-pass
              java -jar device-sim.jar --mode robot  --team t01 --serial AMR-SIM2 --broker tcp://localhost:1883 --user t01 --pass t01-pass

              --mode sensor|robot   센서(2초마다 telemetry) 또는 로봇(1초마다 state)   (필수)
              --serial ID           기기 ID                                           (필수)
              --team · --user · --pass   기본 t01 · t01 · t01-pass
              --broker 주소         기본 tcp://localhost:1883

            시험용
              --bad-json            가끔 깨진 메시지를 섞음
              --reorder             가끔 지난 메시지를 뒤늦게 한 번 더 보냄 (번호가 거꾸로 옴)
              --silent N            시작 10초 뒤 N초 동안 아무것도 보내지 않음
              --restart             시작 10초 뒤 재부팅 흉내 (connection ONLINE 을 다시 보내고 번호는 0부터)

            그 밖
              --auto                로봇: 허가된 노드로 스스로 가고 액션도 스스로 끝냄 (A · B 버튼을 대신 누름)
              --start-node N-0001   로봇: 시작 노드
              --temp 23.5 --humi 48 센서: 온도와 습도의 기준값
              --battery 87          시작 배터리(%)
              --quiet               메시지를 보낼 때마다 찍는 줄을 끔""";

    static Options parse(String[] args) {
        Options o = new Options();
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            if (a.equals("--help") || a.equals("-h")) {
                throw new IllegalArgumentException("");
            }
            if (!a.startsWith("--")) {
                throw new IllegalArgumentException("알 수 없는 인자: " + a);
            }
            int eq = a.indexOf('=');
            String name = eq < 0 ? a.substring(2) : a.substring(2, eq);
            switch (name) {
                case "bad-json" -> o.badJson = true;
                case "reorder" -> o.reorder = true;
                case "restart" -> o.restart = true;
                case "auto" -> o.auto = true;
                case "quiet" -> o.quiet = true;
                default -> {
                    String value;
                    if (eq >= 0) {
                        value = a.substring(eq + 1);
                    } else if (i + 1 < args.length && !args[i + 1].startsWith("--")) {
                        value = args[++i];
                    } else {
                        throw new IllegalArgumentException("--" + name + " 뒤에 값이 필요합니다");
                    }
                    o.set(name, value);
                }
            }
        }
        if (o.mode == null || o.serial == null) {
            throw new IllegalArgumentException("--mode 와 --serial 은 꼭 있어야 합니다");
        }
        if (!o.mode.equals("sensor") && !o.mode.equals("robot")) {
            throw new IllegalArgumentException("--mode 는 sensor 또는 robot 입니다");
        }
        if (!o.serial.matches("[A-Za-z0-9_-]{2,32}")) {
            throw new IllegalArgumentException("--serial 은 영문·숫자·-·_ 2~32자입니다");
        }
        return o;
    }

    private void set(String name, String value) {
        try {
            switch (name) {
                case "mode" -> mode = value;
                case "team" -> team = value;
                case "serial" -> serial = value;
                case "user" -> user = value;
                case "pass" -> pass = value;
                case "broker" -> {
                    URI u = URI.create(value.contains("://") ? value : "tcp://" + value);
                    if (u.getHost() == null) {
                        throw new IllegalArgumentException("--broker 는 tcp://주소:포트 꼴입니다");
                    }
                    host = u.getHost();
                    port = u.getPort() < 0 ? 1883 : u.getPort();
                }
                case "silent" -> silentSec = Integer.parseInt(value);
                case "start-node" -> startNode = value;
                case "temp" -> temp = Double.parseDouble(value);
                case "humi" -> humi = Double.parseDouble(value);
                case "battery" -> battery = Integer.parseInt(value);
                case "keep-alive" -> keepAliveSec = Integer.parseInt(value);
                case "period-scale" -> periodScale = Double.parseDouble(value);
                default -> throw new IllegalArgumentException("모르는 옵션: --" + name);
            }
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("--" + name + " 의 값이 숫자가 아닙니다: " + value);
        }
    }
}
