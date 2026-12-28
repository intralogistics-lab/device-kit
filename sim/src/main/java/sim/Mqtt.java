package sim;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/**
 * MQTT 3.1.1 클라이언트. 이 프로그램에 필요한 만큼만 있다:
 * 계정 접속, 유언(QoS 1 · retain), 발행 QoS 0·1, 구독, keep alive, 끊기면 다시 붙기.
 * QoS 1 로 보낸 메시지를 다시 보내지는 않는다.
 */
final class Mqtt {

    interface Listener {
        /** 브로커에 붙을 때마다 불린다(다시 붙었을 때 포함). 여기서 구독하고 ONLINE 을 보낸다. */
        void connected(boolean again);

        void message(String topic, String payload);

        void log(String line);
    }

    private final String host;
    private final int port;
    private final String clientId, user, pass, willTopic, willPayload;
    private final int keepAliveSec;
    private final Listener listener;

    private volatile Socket socket;
    private volatile OutputStream out;
    private volatile boolean connected, closing;
    private int nextPacketId = 1;

    Mqtt(String host, int port, String clientId, String user, String pass, int keepAliveSec,
         String willTopic, String willPayload, Listener listener) {
        this.host = host;
        this.port = port;
        this.clientId = clientId;
        this.user = user;
        this.pass = pass;
        this.keepAliveSec = keepAliveSec;
        this.willTopic = willTopic;
        this.willPayload = willPayload;
        this.listener = listener;
    }

    /** 다른 스레드에서 붙고, 끊기면 2초 뒤 다시 붙는다. 계정이 틀리면 프로그램을 끝낸다. */
    void start() {
        Thread reader = new Thread(this::loop, "mqtt-reader");
        reader.setDaemon(true);
        reader.start();
        Thread ping = new Thread(() -> {
            while (!closing) {
                sleep(keepAliveSec * 500L);
                if (connected) {
                    send(new byte[]{(byte) 0xC0, 0});
                }
            }
        }, "mqtt-ping");
        ping.setDaemon(true);
        ping.start();
    }

    boolean isConnected() {
        return connected;
    }

    private void loop() {
        boolean again = false;
        while (!closing) {
            try {
                Socket s = new Socket();
                s.connect(new InetSocketAddress(host, port), 3000);
                s.setTcpNoDelay(true);
                s.setSoTimeout(keepAliveSec * 1500);
                socket = s;
                out = s.getOutputStream();
                DataInputStream in = new DataInputStream(s.getInputStream());
                out.write(connectPacket());
                out.flush();
                int type = in.readUnsignedByte() >> 4;
                byte[] body = in.readNBytes(readLength(in));
                if (type != 2 || body.length < 2) {
                    throw new IOException("브로커의 첫 응답이 CONNACK 이 아닙니다");
                }
                if (body[1] != 0) {
                    listener.log("브로커가 접속을 거절했습니다: " + refusal(body[1]));
                    System.exit(1);
                }
                connected = true;
                listener.connected(again);
                again = true;
                read(in);
            } catch (IOException e) {
                if (closing) {
                    return;
                }
                listener.log((connected ? "브로커와 끊겼습니다" : "브로커에 붙지 못했습니다")
                        + " (" + host + ":" + port + ", " + e.getMessage() + "). 2초 뒤 다시 시도합니다");
            } finally {
                connected = false;
                closeQuietly();
            }
            sleep(2000);
        }
    }

    private void read(DataInputStream in) throws IOException {
        while (true) {
            int first;
            try {
                first = in.readUnsignedByte();
            } catch (EOFException e) {
                throw new IOException("브로커가 연결을 닫음");
            }
            byte[] body = in.readNBytes(readLength(in));
            switch (first >> 4) {
                case 3 -> {                                   // PUBLISH
                    int qos = (first >> 1) & 3;
                    int topicLen = ((body[0] & 0xFF) << 8) | (body[1] & 0xFF);
                    String topic = new String(body, 2, topicLen, StandardCharsets.UTF_8);
                    int at = 2 + topicLen;
                    if (qos > 0) {
                        send(new byte[]{0x40, 2, body[at], body[at + 1]});     // PUBACK
                        at += 2;
                    }
                    listener.message(topic, new String(body, at, body.length - at, StandardCharsets.UTF_8));
                }
                case 9 -> {                                   // SUBACK
                    if (body.length >= 3 && (body[2] & 0x80) != 0) {
                        listener.log("브로커가 구독을 거절했습니다 (계정의 토픽 권한을 확인하세요)");
                    }
                }
                default -> {
                    // PUBACK(4) · PINGRESP(13) 은 따로 할 일이 없다
                }
            }
        }
    }

    boolean publish(String topic, String payload, int qos, boolean retain) {
        if (!connected) {
            return false;
        }
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        writeString(body, topic);
        if (qos > 0) {
            int id = packetId();
            body.write(id >> 8);
            body.write(id);
        }
        body.writeBytes(payload.getBytes(StandardCharsets.UTF_8));
        return send(packet(0x30 | (qos << 1) | (retain ? 1 : 0), body.toByteArray()));
    }

    void subscribe(String filter, int qos) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        int id = packetId();
        body.write(id >> 8);
        body.write(id);
        writeString(body, filter);
        body.write(qos);
        send(packet(0x82, body.toByteArray()));
    }

    /** 곱게 끊는다. 브로커는 유언을 보내지 않는다. */
    void disconnect() {
        closing = true;
        send(new byte[]{(byte) 0xE0, 0});
        connected = false;
        closeQuietly();
    }

    /** 인사 없이 끊는다. 브로커가 유언을 대신 보낸다. */
    void abort() {
        closing = true;
        connected = false;
        Socket s = socket;
        try {
            if (s != null) {
                s.setSoLinger(true, 0);
            }
        } catch (IOException ignored) {
            // 닫는 중이라 무시한다
        }
        closeQuietly();
    }

    /* ---------- 패킷 ---------- */

    private byte[] connectPacket() {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        writeString(body, "MQTT");
        body.write(4);                                        // 3.1.1
        int flags = 0x02;                                     // clean session
        if (willTopic != null) {
            flags |= 0x04 | 0x08 | 0x20;                      // 유언, QoS 1, retain
        }
        if (user != null) {
            flags |= 0x80;
        }
        if (pass != null) {
            flags |= 0x40;
        }
        body.write(flags);
        body.write(keepAliveSec >> 8);
        body.write(keepAliveSec);
        writeString(body, clientId);
        if (willTopic != null) {
            writeString(body, willTopic);
            writeString(body, willPayload);
        }
        if (user != null) {
            writeString(body, user);
        }
        if (pass != null) {
            writeString(body, pass);
        }
        return packet(0x10, body.toByteArray());
    }

    private static byte[] packet(int header, byte[] body) {
        ByteArrayOutputStream p = new ByteArrayOutputStream();
        p.write(header);
        int len = body.length;
        do {
            int b = len % 128;
            len /= 128;
            p.write(len > 0 ? b | 0x80 : b);
        } while (len > 0);
        p.writeBytes(body);
        return p.toByteArray();
    }

    private static int readLength(DataInputStream in) throws IOException {
        int value = 0, shift = 0, b;
        do {
            b = in.readUnsignedByte();
            value |= (b & 0x7F) << shift;
            shift += 7;
        } while ((b & 0x80) != 0 && shift < 28);
        return value;
    }

    private static void writeString(ByteArrayOutputStream o, String s) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        o.write(b.length >> 8);
        o.write(b.length);
        o.writeBytes(b);
    }

    private synchronized int packetId() {
        int id = nextPacketId;
        nextPacketId = nextPacketId == 0xFFFF ? 1 : nextPacketId + 1;
        return id;
    }

    private synchronized boolean send(byte[] bytes) {
        OutputStream o = out;
        if (o == null) {
            return false;
        }
        try {
            o.write(bytes);
            o.flush();
            return true;
        } catch (IOException e) {
            closeQuietly();                                   // 읽는 쪽이 알아채고 다시 붙는다
            return false;
        }
    }

    private void closeQuietly() {
        Socket s = socket;
        socket = null;
        out = null;
        try {
            if (s != null) {
                s.close();
            }
        } catch (IOException ignored) {
            // 닫는 중이라 무시한다
        }
    }

    private static String refusal(int code) {
        return switch (code) {
            case 1 -> "프로토콜 버전을 받지 않음";
            case 2 -> "클라이언트 ID 를 받지 않음";
            case 3 -> "브로커를 쓸 수 없음";
            case 4 -> "계정 이름이나 비밀번호가 틀림 (--user, --pass)";
            case 5 -> "권한 없음 (--user, --pass)";
            default -> "코드 " + code;
        };
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
