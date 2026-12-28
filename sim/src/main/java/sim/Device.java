package sim;

import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Random;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 센서와 로봇이 함께 쓰는 부분: 브로커 연결, 주기 발행, 시험용 옵션(깨진 메시지 · 역순 · 침묵 · 재부팅 흉내).
 * 기기의 상태를 바꾸는 일은 모두 loop 스레드 하나에서 한다.
 */
abstract class Device implements Mqtt.Listener {

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSXXX");
    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm:ss");

    protected final Options opt;
    protected final Random random = new Random();
    protected final ScheduledExecutorService loop = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "device");
        t.setDaemon(true);
        return t;
    });
    protected Mqtt mqtt;
    protected final long bootedAt = System.nanoTime();
    protected double battery;

    private final Deque<String[]> recent = new ArrayDeque<>();     // 역순으로 다시 보낼 지난 메시지 (토픽, 본문)
    private long sentCount;
    private boolean silent;

    protected Device(Options opt) {
        this.opt = opt;
        this.battery = opt.battery;
    }

    /* ---------- 종류마다 다른 부분 ---------- */

    protected abstract String connectionTopic();

    protected abstract String connectionBody(String state);

    protected abstract long periodMs();

    /** 주기마다 보낼 메시지를 만들어 report() 로 보낸다. */
    protected abstract void tick();

    /** 브로커에 붙었을 때 구독할 것. */
    protected abstract void subscribe();

    protected abstract void onMessage(String topic, String payload);

    /** 번호를 0부터 다시 세고 기억을 지운다(재부팅 흉내). */
    protected abstract void resetCounters();

    /** 키 입력 한 줄. 처리했으면 true. */
    protected abstract boolean onKey(String key);

    protected abstract String keysHelp();

    /* ---------- 시작과 끝 ---------- */

    void start() {
        mqtt = new Mqtt(opt.host, opt.port, "sim-" + opt.serial, opt.user, opt.pass, opt.keepAliveSec,
                connectionTopic(), connectionBody("CONNECTION_BROKEN"), this);
        mqtt.start();
        long period = scaled(periodMs());
        loop.scheduleAtFixedRate(() -> guard(this::tick), period, period, TimeUnit.MILLISECONDS);
        loop.scheduleAtFixedRate(() -> guard(this::battery), scaled(10_000), scaled(10_000), TimeUnit.MILLISECONDS);
        long at = 10_000;
        if (opt.silentSec > 0) {
            loop.schedule(() -> guard(() -> silence(opt.silentSec)), scaled(at), TimeUnit.MILLISECONDS);
            at += opt.silentSec * 1000L + 5_000;
        }
        if (opt.restart) {
            loop.schedule(() -> guard(this::reboot), scaled(at), TimeUnit.MILLISECONDS);
        }
    }

    /** 곱게 끝낸다: OFFLINE 을 남기고 인사한 뒤 끊는다. */
    void shutdown() {
        if (mqtt != null && mqtt.isConnected()) {
            mqtt.publish(connectionTopic(), connectionBody("OFFLINE"), 1, true);
            pause(200);
            mqtt.disconnect();
        }
    }

    /** 전원을 뽑은 것처럼 끝낸다: 브로커가 유언(CONNECTION_BROKEN)을 대신 보낸다. */
    void powerOff() {
        mqtt.abort();
    }

    void key(String line) {
        loop.execute(() -> guard(() -> {
            String k = line.trim().toLowerCase();
            switch (k) {
                case "s" -> silence(10);
                case "r" -> reboot();
                case "?" , "help" -> print(keysHelp());
                default -> {
                    if (!onKey(k) && !k.isEmpty()) {
                        print("모르는 키입니다. " + keysHelp());
                    }
                }
            }
        }));
    }

    /* ---------- 브로커 ---------- */

    @Override
    public void connected(boolean again) {
        loop.execute(() -> guard(() -> {
            print(again ? "브로커에 다시 붙었습니다" : "브로커에 붙었습니다 (" + opt.host + ":" + opt.port + ", 계정 " + opt.user + ")");
            subscribe();
            mqtt.publish(connectionTopic(), connectionBody("ONLINE"), 1, true);
        }));
    }

    @Override
    public void message(String topic, String payload) {
        loop.execute(() -> guard(() -> onMessage(topic, payload)));
    }

    @Override
    public void log(String line) {
        print(line);
    }

    /* ---------- 보내기 ---------- */

    /** 주기 메시지를 보낸다. 시험용 옵션이 여기서 끼어든다. */
    protected void report(String topic, String body, String summary) {
        if (silent || !mqtt.isConnected()) {
            return;
        }
        sentCount++;
        if (opt.badJson && sentCount % 7 == 0) {
            mqtt.publish(topic, body.substring(0, Math.max(1, body.length() / 2)), 0, false);
            print("깨진 메시지를 보냄 (--bad-json)");
            return;
        }
        mqtt.publish(topic, body, 0, false);
        if (!opt.quiet) {
            print(summary);
        }
        recent.addLast(new String[]{topic, body, summary});
        if (recent.size() > 4) {
            recent.removeFirst();
        }
        if (opt.reorder && sentCount % 9 == 0 && recent.size() == 4) {
            String[] old = recent.peekFirst();
            mqtt.publish(old[0], old[1], 0, false);
            print("지난 메시지를 뒤늦게 다시 보냄 (--reorder): " + old[2]);
        }
    }

    private void silence(int seconds) {
        silent = true;
        print(seconds + "초 동안 아무것도 보내지 않습니다 (연결은 그대로)");
        loop.schedule(() -> {
            silent = false;
            print("다시 보내기 시작합니다");
        }, scaled(seconds * 1000L), TimeUnit.MILLISECONDS);
    }

    private void reboot() {
        print("재부팅 흉내: 번호를 0부터 다시 세고 connection ONLINE 을 다시 보냅니다");
        recent.clear();
        resetCounters();
        mqtt.publish(connectionTopic(), connectionBody("ONLINE"), 1, true);
    }

    private void battery() {
        battery = charging() ? Math.min(100, battery + 1) : Math.max(1, battery - 0.2);
    }

    protected boolean charging() {
        return false;
    }

    /* ---------- 도구 ---------- */

    protected long uptimeSec() {
        return (System.nanoTime() - bootedAt) / 1_000_000_000L;
    }

    protected long scaled(long ms) {
        return Math.max(1, Math.round(ms * opt.periodScale));
    }

    protected static String now() {
        return OffsetDateTime.now().format(TIME);
    }

    protected void print(String line) {
        System.out.println(LocalTime.now().format(CLOCK) + "  " + line);
    }

    protected void guard(Runnable work) {
        try {
            work.run();
        } catch (RuntimeException e) {
            print("! 내부 오류: " + e);
        }
    }

    private static void pause(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
