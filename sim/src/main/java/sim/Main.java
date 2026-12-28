package sim;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

public final class Main {

    private Main() {
    }

    public static void main(String[] args) throws Exception {
        Options opt;
        try {
            opt = Options.parse(args);
        } catch (IllegalArgumentException e) {
            if (!e.getMessage().isEmpty()) {
                System.err.println(e.getMessage());
                System.err.println();
            }
            System.err.println(Options.USAGE);
            System.exit(e.getMessage().isEmpty() ? 0 : 2);
            return;
        }
        Device device = opt.mode.equals("sensor") ? new Sensor(opt) : new Robot(opt);
        System.out.println("데이터 발생기: " + (opt.mode.equals("sensor") ? "센서" : "로봇") + " 모드, 기기 ID " + opt.serial
                + ", 팀 " + opt.team);
        System.out.println(device.keysHelp());

        // Ctrl+C 로 끝내면 OFFLINE 을 남기고 곱게 끊는다
        Thread goodbye = new Thread(device::shutdown, "goodbye");
        Runtime.getRuntime().addShutdownHook(goodbye);
        device.start();

        BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        String line;
        while ((line = in.readLine()) != null) {
            String key = line.trim().toLowerCase();
            if (key.equals("q")) {
                System.exit(0);
            }
            if (key.equals("x")) {
                System.out.println("전원 끄기 흉내: 인사 없이 끊습니다. 브로커가 유언(CONNECTION_BROKEN)을 보냅니다");
                Runtime.getRuntime().removeShutdownHook(goodbye);
                device.powerOff();
                Runtime.getRuntime().halt(0);
            }
            device.key(line);
        }
        Thread.currentThread().join();        // 입력이 닫혀도(백그라운드 실행) 계속 돈다
    }
}
