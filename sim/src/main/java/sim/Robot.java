package sim;

import java.math.BigDecimal;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * 로봇 모드: VDA 5050 3.0 축소 프로파일로 1초마다(그리고 바뀔 때마다) state 를 보낸다.
 * 실물 기기와 같은 규칙을 지킨다.
 *  - 허가(released)된 노드까지만 간다. A 버튼 한 번에 한 칸, 2.5초가 걸린다.
 *  - 같은 오더의 더 큰 orderUpdateId 는 허가를 늘린다. 현재 위치는 그대로다. 작거나 같으면 무시한다.
 *  - 새 오더의 첫 노드는 지금 있는 노드여야 하고, 하던 오더가 남아 있으면 새 오더를 받지 않는다.
 *  - 노드에 액션이 있으면 도착해서 RUNNING 이 되고, B 버튼으로 FINISHED 가 되어야 다음 칸으로 간다.
 */
final class Robot extends Device {

    private record Node(String nodeId, int sequenceId, boolean released, Object x, Object y, String mapId,
                        List<Map<String, Object>> actions) {
    }

    private final String base;
    private long headerId, connectionHeaderId;

    private String orderId = "";
    private int orderUpdateId;
    private List<Node> nodes = List.of();
    private List<Map<String, Object>> edges = List.of();
    private String lastNodeId;
    private int lastNodeSequenceId;
    private Object x = 0, y = 0;
    private String mapId = "";

    private boolean driving, paused, usb, tilted;
    private final Map<String, Map<String, Object>> actionStates = new LinkedHashMap<>();
    private final Deque<Map<String, Object>> instantStates = new ArrayDeque<>();
    private final Set<String> seenInstant = new HashSet<>();
    private final List<Map<String, Object>> warnings = new ArrayList<>();

    Robot(Options opt) {
        super(opt);
        base = "uagv/v3/" + opt.team + "/" + opt.serial;
        lastNodeId = opt.startNode;
        if (opt.auto) {
            loop.scheduleAtFixedRate(() -> guard(this::autopilot), scaled(3000), scaled(3000), TimeUnit.MILLISECONDS);
        }
    }

    /* ---------- 보내는 메시지 ---------- */

    @Override
    protected String connectionTopic() {
        return base + "/connection";
    }

    @Override
    protected String connectionBody(String state) {
        return Json.write(Json.obj(
                "headerId", connectionHeaderId++,
                "timestamp", now(),
                "version", "3.0.0",
                "manufacturer", opt.team,
                "serialNumber", opt.serial,
                "connectionState", state));
    }

    @Override
    protected long periodMs() {
        return 1000;
    }

    @Override
    protected void tick() {
        List<Map<String, Object>> errors = new ArrayList<>(warnings);
        if (tilted) {
            errors.add(Json.obj("errorType", "TILT", "errorLevel", "FATAL",
                    "errorDescription", "기기가 45도 넘게 기울었습니다", "errorReferences", List.of()));
        }
        List<Map<String, Object>> nodeStates = new ArrayList<>();
        for (Node n : nodes) {
            if (n.sequenceId() > lastNodeSequenceId) {
                nodeStates.add(Json.obj("nodeId", n.nodeId(), "sequenceId", n.sequenceId(), "released", n.released()));
            }
        }
        List<Map<String, Object>> edgeStates = new ArrayList<>();
        for (Map<String, Object> e : edges) {
            if (intOf(e.get("sequenceId"), -1) > lastNodeSequenceId) {
                edgeStates.add(Json.obj("edgeId", e.get("edgeId"), "sequenceId", e.get("sequenceId"),
                        "released", Boolean.TRUE.equals(e.get("released"))));
            }
        }
        int soc = (int) Math.round(battery);
        String body = Json.write(Json.obj(
                "headerId", headerId,
                "timestamp", now(),
                "version", "3.0.0",
                "manufacturer", opt.team,
                "serialNumber", opt.serial,
                "orderId", orderId,
                "orderUpdateId", orderUpdateId,
                "lastNodeId", lastNodeId,
                "lastNodeSequenceId", lastNodeSequenceId,
                "driving", driving,
                "paused", paused,
                "operatingMode", "AUTOMATIC",
                "nodeStates", nodeStates,
                "edgeStates", edgeStates,
                "actionStates", new ArrayList<>(actionStates.values()),
                "instantActionStates", new ArrayList<>(instantStates),
                "powerSupply", Json.obj("stateOfCharge", soc, "charging", usb),
                "errors", errors,
                "loads", List.of(),
                "mobileRobotPosition", Json.obj("x", x, "y", y, "theta", 0, "mapId", mapId, "localized", false)));
        String what = tilted ? "오류(FATAL)" : usb ? "충전 중" : driving ? "이동 중" : running() != null ? "액션 중" : "대기";
        report(base + "/state", body, "state headerId=" + headerId + " " + lastNodeId + " " + what + " 배터리 " + soc + "%");
        headerId++;
    }

    @Override
    protected boolean charging() {
        return usb;
    }

    /* ---------- 받는 메시지 ---------- */

    @Override
    protected void subscribe() {
        mqtt.subscribe(base + "/order", 1);
        mqtt.subscribe(base + "/instantActions", 1);
    }

    @Override
    protected void onMessage(String topic, String payload) {
        Map<String, Object> msg;
        try {
            msg = Json.object(payload);
        } catch (IllegalArgumentException e) {
            print("받은 메시지를 읽지 못함(JSON 아님): " + topic);
            return;
        }
        if (topic.endsWith("/order")) {
            onOrder(msg);
        } else if (topic.endsWith("/instantActions")) {
            onInstantActions(msg);
        }
    }

    private void onOrder(Map<String, Object> msg) {
        if (!(msg.get("orderId") instanceof String id) || id.isBlank() || !(msg.get("nodes") instanceof List<?> rawNodes)
                || rawNodes.isEmpty()) {
            reject("VALIDATION_ERROR", "orderId 와 nodes 가 있어야 합니다", String.valueOf(msg.get("orderId")));
            return;
        }
        int updateId = intOf(msg.get("orderUpdateId"), 0);
        List<Node> incoming = new ArrayList<>();
        for (Object o : rawNodes) {
            if (!(o instanceof Map<?, ?> n) || !(n.get("nodeId") instanceof String nodeId)) {
                reject("VALIDATION_ERROR", "nodes 의 형식이 틀렸습니다", id);
                return;
            }
            Map<?, ?> pos = n.get("nodePosition") instanceof Map<?, ?> p ? p : Map.of();
            List<Map<String, Object>> actions = new ArrayList<>();
            if (n.get("actions") instanceof List<?> list) {
                for (Object a : list) {
                    if (a instanceof Map<?, ?> am && am.get("actionId") instanceof String) {
                        @SuppressWarnings("unchecked")
                        Map<String, Object> action = (Map<String, Object>) am;
                        actions.add(action);
                    }
                }
            }
            incoming.add(new Node(nodeId, intOf(n.get("sequenceId"), incoming.size() * 2),
                    Boolean.TRUE.equals(n.get("released")), pos.get("x") == null ? 0 : pos.get("x"),
                    pos.get("y") == null ? 0 : pos.get("y"), pos.get("mapId") instanceof String m ? m : "", actions));
        }

        if (id.equals(orderId)) {
            if (updateId <= orderUpdateId) {
                if (updateId < orderUpdateId) {
                    print("order " + id + " 의 orderUpdateId " + updateId + " 는 지금(" + orderUpdateId + ")보다 작아 무시합니다");
                }
                return;
            }
            if (incoming.stream().noneMatch(n -> n.sequenceId() == lastNodeSequenceId && n.nodeId().equals(lastNodeId))) {
                reject("VALIDATION_ERROR", "갱신된 오더에 지금 있는 노드가 없습니다", id);
                return;
            }
        } else {
            if (active()) {
                reject("OTHER_ORDER_ACTIVE", "하던 오더(" + orderId + ")가 아직 끝나지 않았습니다", id);
                return;
            }
            if (!incoming.get(0).nodeId().equals(lastNodeId)) {
                reject("START_NODE_OUT_OF_RANGE", "첫 노드 " + incoming.get(0).nodeId() + " 가 지금 있는 " + lastNodeId
                        + " 와 다릅니다", id);
                return;
            }
            orderId = id;
            lastNodeSequenceId = incoming.get(0).sequenceId();
            actionStates.clear();
        }
        orderUpdateId = updateId;
        nodes = incoming;
        edges = edgesOf(msg.get("edges"));
        warnings.clear();
        for (Node n : nodes) {
            for (Map<String, Object> a : n.actions()) {
                actionStates.computeIfAbsent((String) a.get("actionId"), k -> Json.obj(
                        "actionId", k, "actionType", a.get("actionType"), "actionStatus", "WAITING"));
            }
        }
        Node here = current();
        if (here != null) {
            x = here.x();
            y = here.y();
            mapId = here.mapId();
            startActions(here);
        }
        long released = nodes.stream().filter(n -> n.sequenceId() > lastNodeSequenceId && n.released()).count();
        print("order 받음: " + id + " (orderUpdateId " + updateId + ", 노드 " + nodes.size() + "개, 앞으로 허가된 노드 " + released + "개)");
        tick();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> edgesOf(Object raw) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (raw instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof Map<?, ?>) {
                    out.add((Map<String, Object>) o);
                }
            }
        }
        return out;
    }

    private void onInstantActions(Map<String, Object> msg) {
        if (!(msg.get("actions") instanceof List<?> list)) {
            return;
        }
        for (Object o : list) {
            if (!(o instanceof Map<?, ?> a) || !(a.get("actionId") instanceof String actionId)) {
                continue;
            }
            if (!seenInstant.add(actionId)) {
                continue;                                     // 같은 actionId 는 한 번만 실행한다
            }
            String type = String.valueOf(a.get("actionType"));
            String status = "FINISHED";
            switch (type) {
                case "startPause" -> paused = true;
                case "stopPause" -> paused = false;
                case "cancelOrder" -> {
                    orderId = "";
                    orderUpdateId = 0;
                    nodes = List.of();
                    edges = List.of();
                    actionStates.clear();
                }
                case "stateRequest" -> {
                    // 바로 아래에서 state 를 보낸다
                }
                default -> status = "FAILED";
            }
            instantStates.addLast(Json.obj("actionId", actionId, "actionType", type, "actionStatus", status));
            if (instantStates.size() > 5) {
                instantStates.removeFirst();
            }
            print("instantAction " + type + " → " + status);
        }
        tick();
    }

    private void reject(String errorType, String why, String id) {
        print("order 거절 (" + errorType + "): " + why);
        Map<String, Object> warning = Json.obj("errorType", errorType, "errorLevel", "WARNING", "errorDescription", why,
                "errorReferences", List.of(Json.obj("referenceKey", "orderId", "referenceValue", id)));
        warnings.add(warning);
        loop.schedule(() -> guard(() -> warnings.remove(warning)), scaled(10_000), TimeUnit.MILLISECONDS);
        tick();
    }

    /* ---------- 움직임 ---------- */

    private Node current() {
        return nodes.stream().filter(n -> n.sequenceId() == lastNodeSequenceId).findFirst().orElse(null);
    }

    private Node next() {
        return nodes.stream().filter(n -> n.sequenceId() > lastNodeSequenceId).findFirst().orElse(null);
    }

    private Map<String, Object> running() {
        return actionStates.values().stream().filter(a -> "RUNNING".equals(a.get("actionStatus"))).findFirst().orElse(null);
    }

    /** 가야 할 노드나 끝나지 않은 액션이 남아 있는가. */
    private boolean active() {
        return driving || next() != null || actionStates.values().stream()
                .anyMatch(a -> !"FINISHED".equals(a.get("actionStatus")) && !"FAILED".equals(a.get("actionStatus")));
    }

    private void startActions(Node node) {
        for (Map<String, Object> a : node.actions()) {
            Map<String, Object> st = actionStates.get((String) a.get("actionId"));
            if (st != null && "WAITING".equals(st.get("actionStatus"))) {
                st.put("actionStatus", "RUNNING");
                print("액션 " + st.get("actionType") + " 시작 (B 버튼으로 끝냄)");
                return;                                       // 한 번에 하나씩
            }
        }
    }

    /** A 버튼. 못 가는 이유가 있으면 그 이유를 돌려준다. */
    private String pressA() {
        if (driving) {
            return "이미 이동 중입니다";
        }
        if (tilted) {
            return "오류(FATAL) 상태라 움직이지 않습니다";
        }
        if (paused) {
            return "정지(paused) 상태라 움직이지 않습니다";
        }
        if (running() != null) {
            return "액션이 끝나야 갑니다 (B 버튼)";
        }
        Node to = next();
        if (to == null) {
            return orderId.isEmpty() ? "받은 오더가 없습니다" : "오더의 마지막 노드에 있습니다";
        }
        if (!to.released()) {
            return "다음 노드 " + to.nodeId() + " 가 아직 허가되지 않았습니다";
        }
        driving = true;
        print(lastNodeId + " → " + to.nodeId() + " 이동 시작");
        tick();
        loop.schedule(() -> guard(() -> arrive(to)), scaled(2500), TimeUnit.MILLISECONDS);
        return null;
    }

    private void arrive(Node to) {
        if (!driving) {
            return;
        }
        driving = false;
        if (!nodes.contains(to)) {                            // 가는 동안 오더가 취소됐다
            lastNodeId = to.nodeId();
            tick();
            return;
        }
        lastNodeId = to.nodeId();
        lastNodeSequenceId = to.sequenceId();
        x = to.x();
        y = to.y();
        mapId = to.mapId();
        print(to.nodeId() + " 도착" + (next() == null ? " (오더의 마지막 노드)" : ""));
        startActions(to);
        tick();
    }

    /** B 버튼 길게: 하던 액션을 끝낸다. */
    private String pressB() {
        Map<String, Object> a = running();
        if (a == null) {
            return "하고 있는 액션이 없습니다";
        }
        a.put("actionStatus", "FINISHED");
        print("액션 " + a.get("actionType") + " 끝");
        Node here = current();
        if (here != null) {
            startActions(here);
        }
        tick();
        return null;
    }

    private void autopilot() {
        if (running() != null) {
            pressB();
        } else if (!driving && !paused && !tilted && next() != null && next().released()) {
            pressA();
        }
    }

    /* ---------- 키 · 재부팅 ---------- */

    @Override
    protected void resetCounters() {
        headerId = 0;
        connectionHeaderId = 0;
        orderId = "";
        orderUpdateId = 0;
        nodes = List.of();
        edges = List.of();
        lastNodeSequenceId = 0;
        driving = false;
        paused = false;
        actionStates.clear();
        instantStates.clear();
        seenInstant.clear();
        warnings.clear();
    }

    @Override
    protected boolean onKey(String key) {
        String problem = null;
        switch (key) {
            case "", "a" -> problem = pressA();
            case "b" -> problem = pressB();
            case "c" -> {
                usb = !usb;
                print(usb ? "USB 꽂음: 충전 중" : "USB 뺌");
                tick();
            }
            case "t" -> {
                tilted = !tilted;
                print(tilted ? "45도 넘게 기울임: FATAL 오류" : "바로 세움: 오류 없음");
                tick();
            }
            default -> {
                return false;
            }
        }
        if (problem != null) {
            print(problem);
        }
        return true;
    }

    @Override
    protected String keysHelp() {
        return "키(누르고 Enter): Enter 또는 a = A 버튼(다음 허가 노드로) · b = B 길게(액션 끝냄) · c USB 꽂기/빼기 · t 기울이기/세우기"
                + " · s 10초 침묵 · r 재부팅 흉내 · x 전원 끄기(유언) · q 끝내기";
    }

    private static int intOf(Object v, int fallback) {
        return v instanceof BigDecimal b ? b.intValue() : fallback;
    }
}
