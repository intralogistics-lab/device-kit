// 데이터 발생기를 실제로 띄워 시험용 브로커에 붙여 본다.
//   npm install aedes mqtt   (한 번)
//   gradle jar && node test/e2e.js
const net = require('net');
const path = require('path');
const { spawn } = require('child_process');
const mqtt = require('mqtt');

const JAR = path.join(__dirname, '..', 'build', 'libs', 'device-sim.jar');
const PORT = 18830;
const sleep = ms => new Promise(r => setTimeout(r, ms));
let passed = 0, failed = 0;

function check(ok, what) { if (!ok) throw new Error(what); }
function eq(want, got, what) { if (JSON.stringify(want) !== JSON.stringify(got)) throw new Error(`${what}: 기대 ${JSON.stringify(want)}, 실제 ${JSON.stringify(got)}`); }

async function startBroker() {
  const { Aedes } = require('aedes');
  const aedes = await Aedes.createBroker();
  const accounts = { t01: 't01-pass', t02: 't02-pass' };
  aedes.authenticate = (client, user, pass, cb) => { client.user = user; cb(null, accounts[user] !== undefined && accounts[user] === String(pass)); };
  const allowed = (client, topic) => topic.startsWith(`lab/${client.user}/`) || topic.startsWith(`uagv/v3/${client.user}/`);
  aedes.authorizePublish = (client, packet, cb) => cb(allowed(client, packet.topic) ? null : new Error('acl'));
  aedes.authorizeSubscribe = (client, sub, cb) => cb(null, allowed(client, sub.topic) ? sub : null);
  const server = net.createServer(aedes.handle);
  await new Promise(r => server.listen(PORT, r));
  return { aedes, server };
}

// 발생기 한 대. 주기를 1/10 로 줄여 돌린다(센서 200ms, 로봇 100ms, 한 칸 250ms).
function sim(args, scale = '0.1') {
  const p = spawn('java', ['-Dstdout.encoding=UTF-8', '-Dstderr.encoding=UTF-8', '-jar', JAR, '--broker', `tcp://localhost:${PORT}`, '--period-scale', scale, ...args]);
  const s = { p, out: '', err: '', code: null };
  p.stdout.on('data', d => s.out += d);
  p.stderr.on('data', d => s.err += d);
  s.exited = new Promise(r => p.on('exit', code => { s.code = code; r(code); }));
  s.key = k => p.stdin.write(k + '\n');
  s.stop = async () => { if (s.code === null) { p.kill('SIGKILL'); await s.exited; } };
  return s;
}

async function watcher(filter) {
  const c = mqtt.connect(`mqtt://localhost:${PORT}`, { username: 't01', password: 't01-pass', clientId: 'watch-' + Math.random() });
  const w = { c, got: [], raw: [] };
  c.on('message', (topic, payload, packet) => {
    const text = payload.toString();
    w.raw.push({ topic, text, retain: packet.retain });
    try { w.got.push({ topic, body: JSON.parse(text), retain: packet.retain }); } catch (e) { w.got.push({ topic, broken: text }); }
  });
  await new Promise(r => c.on('connect', r));
  await new Promise(r => c.subscribe(filter, { qos: 1 }, r));
  w.of = suffix => w.got.filter(m => m.topic.endsWith(suffix) && m.body).map(m => m.body);
  w.last = suffix => w.of(suffix).slice(-1)[0];
  w.until = async (fn, what, ms = 4000) => {
    const end = Date.now() + ms;
    while (Date.now() < end) { const v = fn(); if (v) return v; await sleep(20); }
    throw new Error('기다렸지만 오지 않음: ' + what);
  };
  w.pub = (topic, obj) => new Promise(r => c.publish(topic, typeof obj === 'string' ? obj : JSON.stringify(obj), { qos: 1 }, r));
  w.end = () => new Promise(r => c.end(true, r));
  return w;
}

async function test(name, body) {
  const cleanup = [];
  try {
    await body(cleanup);
    passed++;
    console.log('  통과  ' + name);
  } catch (e) {
    failed++;
    console.log('  실패  ' + name + '\n        ' + e.message);
  } finally {
    for (const c of cleanup) { try { await c(); } catch (e) { /* 정리 중 */ } }
  }
}

function order(orderId, updateId, ids, releasedCount, actionsAt = {}) {
  return {
    headerId: updateId + 1, timestamp: new Date().toISOString(), version: '3.0.0', manufacturer: 't01', serialNumber: 'AMR-R1',
    orderId, orderUpdateId: updateId,
    nodes: ids.map((id, i) => ({ nodeId: id, sequenceId: i * 2, released: i < releasedCount, nodePosition: { x: i, y: 0, mapId: 'mini' }, actions: actionsAt[i] || [] })),
    edges: ids.slice(1).map((id, i) => ({ edgeId: 'E-' + (i + 1), sequenceId: i * 2 + 1, released: i + 1 < releasedCount, startNodeId: ids[i], endNodeId: id })),
  };
}

(async () => {
  const { aedes, server } = await startBroker();
  const FIVE = ['N-0001', 'N-0002', 'N-0003', 'N-0004', 'N-0005'];

  console.log('센서 모드');
  await test('2초 주기 telemetry 의 토픽과 필드, connection ONLINE(retain)', async cleanup => {
    const w = await watcher('lab/t01/#'); cleanup.push(w.end);
    const s = sim(['--mode', 'sensor', '--team', 't01', '--serial', 'AMR-S1', '--user', 't01', '--pass', 't01-pass']); cleanup.push(s.stop);
    await w.until(() => w.of('/telemetry').length >= 3, 'telemetry 3건');
    const t = w.of('/telemetry');
    eq('lab/t01/device/AMR-S1/telemetry', w.got.find(m => m.topic.endsWith('/telemetry')).topic, '토픽');
    eq(['serial', 'seq', 'ts', 'temp', 'humi', 'pressure', 'battery', 'uptime'], Object.keys(t[0]), '필드 순서');
    eq('AMR-S1', t[0].serial, 'serial');
    eq([1, 2, 3], t.slice(0, 3).map(m => m.seq), 'seq 는 1씩 늘어남');
    check(/^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d\.\d{3}[+-]\d\d:\d\d$/.test(t[0].ts), 'ts 형식 ' + t[0].ts);
    check(t[0].temp > 20 && t[0].temp < 27 && t[0].humi > 40 && t[0].humi < 56, '온습도 범위');
    check(Number.isInteger(t[0].battery) && t[0].pressure > 1000, '배터리·기압');
    const conn = w.last('/connection');
    eq(['serial', 'connectionState', 'ts'], Object.keys(conn), 'connection 필드');
    eq('ONLINE', conn.connectionState, 'connectionState');
    const late = await watcher('lab/t01/device/AMR-S1/connection'); cleanup.push(late.end);
    await late.until(() => late.got.length, '나중 구독자에게 보관된 connection');
    check(late.got[0].retain && late.got[0].body.connectionState === 'ONLINE', '보관(retain)된 ONLINE');
  });

  await test('명령을 실행하고 ack. 같은 commandId 는 다시 실행하지 않고 ack 만', async cleanup => {
    const w = await watcher('lab/t01/#'); cleanup.push(w.end);
    const s = sim(['--mode', 'sensor', '--serial', 'AMR-S1']); cleanup.push(s.stop);
    await w.until(() => w.of('/telemetry').length >= 1, '첫 telemetry');
    await w.pub('lab/t01/device/AMR-S1/command', { commandId: 'c-1', cmd: 'band', args: { color: 'RED' } });
    await w.until(() => w.of('/ack').length === 1, 'ack 1');
    eq(['commandId', 'status', 'seq'], Object.keys(w.of('/ack')[0]), 'ack 필드');
    eq('DONE', w.of('/ack')[0].status, '상태');
    await w.pub('lab/t01/device/AMR-S1/command', { commandId: 'c-1', cmd: 'band', args: { color: 'RED' } });
    await w.until(() => w.of('/ack').length === 2, 'ack 2');
    eq('DONE', w.of('/ack')[1].status, '다시 보낸 ack');
    eq(1, s.out.split('색 띠 RED').length - 1, '색 띠는 한 번만');
    check(s.out.includes('다시 실행하지 않고'), '재실행하지 않았다는 안내');
    await w.pub('lab/t01/device/AMR-S1/command', { commandId: 'c-2', cmd: 'band', args: { color: 'PURPLE' } });
    await w.pub('lab/t01/device/AMR-S1/command', { commandId: 'c-3', cmd: 'beep', args: {} });
    await w.pub('lab/t01/device/AMR-S1/command', { commandId: 'c-4', cmd: 'text', args: { text: 'HELLO' } });
    await w.until(() => w.of('/ack').length === 5, 'ack 5');
    eq(['FAILED', 'DONE', 'DONE'], w.of('/ack').slice(2).map(a => a.status), '모르는 색은 FAILED');
  });

  await test('q 로 끝내면 OFFLINE, x 로 끄면 브로커가 유언 CONNECTION_BROKEN', async cleanup => {
    const w = await watcher('lab/t01/+/+/connection'); cleanup.push(w.end);
    const a = sim(['--mode', 'sensor', '--serial', 'AMR-S1']); cleanup.push(a.stop);
    const b = sim(['--mode', 'sensor', '--serial', 'AMR-S2']); cleanup.push(b.stop);
    await w.until(() => w.got.filter(m => m.body.connectionState === 'ONLINE').length === 2, '둘 다 ONLINE');
    a.key('q'); b.key('x');
    await Promise.all([a.exited, b.exited]);
    await w.until(() => w.got.length >= 4, '끝난 뒤의 connection');
    const lastOf = id => w.got.filter(m => m.topic.includes(id)).slice(-1)[0].body.connectionState;
    eq('OFFLINE', lastOf('AMR-S1'), 'q');
    eq('CONNECTION_BROKEN', lastOf('AMR-S2'), 'x');
  });

  await test('h 로 쥐면 온도가 28도를 넘는다', async cleanup => {
    const w = await watcher('lab/t01/#'); cleanup.push(w.end);
    const s = sim(['--mode', 'sensor', '--serial', 'AMR-S1']); cleanup.push(s.stop);
    await w.until(() => w.of('/telemetry').length >= 1, '첫 telemetry');
    s.key('h');
    await w.until(() => w.last('/telemetry').temp > 28, '28도 초과', 6000);
  });

  await test('계정이 틀리면 이유를 알리고 끝난다', async cleanup => {
    const s = sim(['--mode', 'sensor', '--serial', 'AMR-S1', '--pass', 'wrong']); cleanup.push(s.stop);
    eq(1, await s.exited, '종료 코드');
    check(s.out.includes('접속을 거절'), '안내: ' + s.out);
  });

  await test('잘못 쓰면 사용법', async () => {
    const s = sim(['--mode', 'boat', '--serial', 'AMR-S1']);
    eq(2, await s.exited, '종료 코드');
    check(s.err.includes('사용법'), s.err);
  });

  console.log('로봇 모드');
  await test('1초 주기 state 의 토픽과 필드, connection ONLINE', async cleanup => {
    const w = await watcher('uagv/v3/t01/#'); cleanup.push(w.end);
    const s = sim(['--mode', 'robot', '--serial', 'AMR-R1']); cleanup.push(s.stop);
    await w.until(() => w.of('/state').length >= 3, 'state 3건');
    const st = w.of('/state');
    eq('uagv/v3/t01/AMR-R1/state', w.got.find(m => m.topic.endsWith('/state')).topic, '토픽');
    eq(['headerId', 'timestamp', 'version', 'manufacturer', 'serialNumber', 'orderId', 'orderUpdateId', 'lastNodeId', 'lastNodeSequenceId',
      'driving', 'paused', 'operatingMode', 'nodeStates', 'edgeStates', 'actionStates', 'instantActionStates', 'powerSupply', 'errors', 'loads',
      'mobileRobotPosition'], Object.keys(st[0]), '필드');
    eq([0, 1, 2], st.slice(0, 3).map(m => m.headerId), 'headerId');
    eq({ version: '3.0.0', manufacturer: 't01', serialNumber: 'AMR-R1', orderId: '', orderUpdateId: 0, lastNodeId: 'N-0001', lastNodeSequenceId: 0,
      driving: false, paused: false, operatingMode: 'AUTOMATIC' },
    Object.fromEntries(['version', 'manufacturer', 'serialNumber', 'orderId', 'orderUpdateId', 'lastNodeId', 'lastNodeSequenceId', 'driving', 'paused',
      'operatingMode'].map(k => [k, st[0][k]])), '기본 값');
    eq({ stateOfCharge: 87, charging: false }, st[0].powerSupply, 'powerSupply');
    eq({ x: 0, y: 0, theta: 0, mapId: '', localized: false }, st[0].mobileRobotPosition, '위치');
    const conn = w.last('/connection');
    eq(['headerId', 'timestamp', 'version', 'manufacturer', 'serialNumber', 'connectionState'], Object.keys(conn), 'connection 필드');
    eq('ONLINE', conn.connectionState, 'connectionState');
  });

  await test('c 는 충전, t 는 FATAL 오류, x 는 유언', async cleanup => {
    const w = await watcher('uagv/v3/t01/#'); cleanup.push(w.end);
    const s = sim(['--mode', 'robot', '--serial', 'AMR-R1']); cleanup.push(s.stop);
    await w.until(() => w.of('/state').length >= 1, '첫 state');
    s.key('c');
    await w.until(() => w.last('/state').powerSupply.charging === true, 'charging true');
    s.key('c'); s.key('t');
    await w.until(() => w.last('/state').errors.length === 1, 'errors');
    eq({ errorType: 'TILT', errorLevel: 'FATAL' }, { errorType: w.last('/state').errors[0].errorType, errorLevel: w.last('/state').errors[0].errorLevel }, '오류');
    eq(false, w.last('/state').powerSupply.charging, 'USB 뺌');
    s.key('t');
    await w.until(() => w.last('/state').errors.length === 0, '오류 사라짐');
    s.key('x'); await s.exited;
    await w.until(() => w.last('/connection').connectionState === 'CONNECTION_BROKEN', '유언');
    eq('AMR-R1', w.last('/connection').serialNumber, '유언의 serialNumber');
  });

  await test('허가된 노드까지만 간다. 허가를 늘리면 이어서 간다 (노드 5개, 허가 2)', async cleanup => {
    const w = await watcher('uagv/v3/t01/#'); cleanup.push(w.end);
    const s = sim(['--mode', 'robot', '--serial', 'AMR-R1']); cleanup.push(s.stop);
    await w.until(() => w.of('/state').length >= 1, '첫 state');
    const topic = 'uagv/v3/t01/AMR-R1/order';
    const at = () => w.last('/state');
    await w.pub(topic, order('o-1', 0, FIVE, 3));
    await w.until(() => at().orderId === 'o-1', '오더 받음');
    eq([{ nodeId: 'N-0002', sequenceId: 2, released: true }, { nodeId: 'N-0003', sequenceId: 4, released: true },
      { nodeId: 'N-0004', sequenceId: 6, released: false }, { nodeId: 'N-0005', sequenceId: 8, released: false }], at().nodeStates, 'nodeStates');
    eq(4, at().edgeStates.length, 'edgeStates');
    s.key('');
    await w.until(() => at().driving === true, '이동 시작');
    await w.until(() => at().lastNodeId === 'N-0002' && at().driving === false, 'N-0002 도착');
    eq(2, at().lastNodeSequenceId, '순번');
    eq({ x: 1, y: 0, theta: 0, mapId: 'mini', localized: false }, at().mobileRobotPosition, '위치');
    s.key('a');
    await w.until(() => at().lastNodeId === 'N-0003' && !at().driving, 'N-0003 도착');
    s.key('a');
    await sleep(500);
    eq('N-0003', at().lastNodeId, '허가되지 않은 노드로는 가지 않음');
    check(s.out.includes('N-0004 가 아직 허가되지 않았습니다'), '안내');
    await w.pub(topic, order('o-1', 1, FIVE, 4));
    await w.until(() => at().orderUpdateId === 1, '허가 갱신');
    eq(['N-0003', 4], [at().lastNodeId, at().lastNodeSequenceId], '현재 위치는 그대로');
    await w.pub(topic, order('o-1', 0, FIVE, 5));                // 작은 orderUpdateId 는 무시
    await sleep(300);
    eq(false, at().nodeStates.find(n => n.nodeId === 'N-0005').released, '옛 갱신은 무시');
    await w.pub(topic, order('o-2', 0, ['N-0003', 'N-0009'], 2)); // 하던 오더가 남아 있다
    await w.until(() => at().errors.some(e => e.errorType === 'OTHER_ORDER_ACTIVE' && e.errorLevel === 'WARNING'), 'OTHER_ORDER_ACTIVE');
    eq('o-1', at().orderId, '하던 오더 그대로');
    s.key('a');
    await w.until(() => at().lastNodeId === 'N-0004' && !at().driving, 'N-0004 도착');
    await w.pub(topic, order('o-1', 2, FIVE, 5));
    await w.until(() => at().orderUpdateId === 2, '마지막 허가');
    s.key('a');
    await w.until(() => at().lastNodeId === 'N-0005' && !at().driving, 'N-0005 도착');
    eq([[], 'o-1'], [at().nodeStates, at().orderId], '끝난 뒤에도 orderId 는 남음');
    await w.pub(topic, order('o-3', 0, ['N-0001', 'N-0002'], 2)); // 첫 노드가 지금 위치와 다르다
    await w.until(() => at().errors.some(e => e.errorType === 'START_NODE_OUT_OF_RANGE'), 'START_NODE_OUT_OF_RANGE');
    await w.pub(topic, order('o-4', 0, ['N-0005', 'N-0004'], 2));
    await w.until(() => at().orderId === 'o-4' && at().lastNodeSequenceId === 0, '끝난 뒤에는 새 오더를 받음');
  });

  await test('--auto 는 스스로 가고 액션도 끝낸다. 정지 중에는 가지 않는다', async cleanup => {
    const w = await watcher('uagv/v3/t01/#'); cleanup.push(w.end);
    const s = sim(['--mode', 'robot', '--serial', 'AMR-R1', '--auto', '--quiet']); cleanup.push(s.stop);
    await w.until(() => w.of('/state').length >= 1, '첫 state');
    const at = () => w.last('/state');
    await w.pub('uagv/v3/t01/AMR-R1/instantActions', { actions: [{ actionId: 'ia-1', actionType: 'startPause', actionParameters: [] }] });
    await w.until(() => at().paused === true, 'paused');
    eq({ actionId: 'ia-1', actionType: 'startPause', actionStatus: 'FINISHED' }, at().instantActionStates[0], 'instantActionStates');
    await w.pub('uagv/v3/t01/AMR-R1/order', order('o-1', 0, ['N-0001', 'N-0002', 'N-0003'], 3,
      { 1: [{ actionId: 'act-1', actionType: 'pick', blockingType: 'HARD', actionParameters: [] }] }));
    await w.until(() => at().orderId === 'o-1', '오더 받음');
    eq('WAITING', at().actionStates[0].actionStatus, '액션은 기다림');
    await sleep(700);
    eq('N-0001', at().lastNodeId, '정지 중에는 가지 않음');
    await w.pub('uagv/v3/t01/AMR-R1/instantActions', { actions: [{ actionId: 'ia-2', actionType: 'stopPause', actionParameters: [] }] });
    await w.until(() => w.of('/state').some(m => m.lastNodeId === 'N-0002' && m.actionStates[0].actionStatus === 'RUNNING'), '도착해서 액션 RUNNING');
    await w.until(() => at().lastNodeId === 'N-0003' && at().actionStates[0].actionStatus === 'FINISHED', '액션을 끝내고 마지막 노드까지');
    await w.pub('uagv/v3/t01/AMR-R1/instantActions', { actions: [{ actionId: 'ia-3', actionType: 'cancelOrder', actionParameters: [] }] });
    await w.until(() => at().orderId === '', 'cancelOrder 뒤 orderId 가 빔');
  });

  console.log('시험용 옵션');
  await test('--bad-json 은 깨진 메시지를, --reorder 는 거꾸로 된 번호를 섞는다', async cleanup => {
    const w = await watcher('uagv/v3/t01/#'); cleanup.push(w.end);
    const s = sim(['--mode', 'robot', '--serial', 'AMR-R1', '--bad-json', '--reorder', '--quiet']); cleanup.push(s.stop);
    await w.until(() => w.got.filter(m => m.broken).length >= 2, '깨진 메시지 2건', 6000);
    const ids = w.of('/state').map(m => m.headerId);
    await w.until(() => { const h = w.of('/state').map(m => m.headerId); return h.some((v, i) => i > 0 && v < h[i - 1]); }, '거꾸로 온 headerId', 6000);
    check(ids.length > 5, '정상 메시지도 계속 옴');
  });

  await test('--silent 는 잠깐 침묵하고, --restart 는 번호를 0부터 다시 세며 ONLINE 을 다시 보낸다', async cleanup => {
    const w = await watcher('uagv/v3/t01/#'); cleanup.push(w.end);
    const s = sim(['--mode', 'robot', '--serial', 'AMR-R1', '--silent', '5', '--restart', '--quiet']); cleanup.push(s.stop);
    // 0.1 배: 1초 뒤 0.5초 침묵, 그 0.5초 뒤 재부팅 흉내
    await w.until(() => s.out.includes('다시 보내기 시작합니다'), '침묵이 끝남', 5000);
    await sleep(300);
    const times = w.got.filter(m => m.topic.endsWith('/state')).map((m, i, a) => m.body.headerId);
    const stamps = w.of('/state').map(m => Date.parse(m.timestamp));
    const gap = Math.max(...stamps.slice(1).map((t, i) => t - stamps[i]));
    check(gap >= 400, '침묵 구간(ms): ' + gap);
    await w.until(() => w.of('/connection').filter(c => c.connectionState === 'ONLINE').length === 2, 'ONLINE 이 두 번', 5000);
    await w.until(() => { const h = w.of('/state').map(m => m.headerId); return h.lastIndexOf(0) > 5; }, 'headerId 가 0부터 다시', 5000);
    check(times.length > 5, '침묵 전에도 왔어야 함');
  });

  await test('센서의 --restart 는 seq 를 0부터 다시 센다', async cleanup => {
    const w = await watcher('lab/t01/#'); cleanup.push(w.end);
    const s = sim(['--mode', 'sensor', '--serial', 'AMR-S1', '--restart', '--quiet']); cleanup.push(s.stop);
    await w.until(() => { const q = w.of('/telemetry').map(m => m.seq); return q.length > 4 && q.lastIndexOf(1) > 2; }, 'seq 가 다시 1부터', 6000);
  });

  await test('브로커가 꺼졌다 켜지면 다시 붙어 ONLINE 을 보낸다', async cleanup => {
    const s = sim(['--mode', 'robot', '--serial', 'AMR-R9', '--quiet', '--broker', 'tcp://localhost:18831']); cleanup.push(s.stop);
    await sleep(800);
    check(s.out.includes('브로커에 붙지 못했습니다'), '붙지 못했다는 안내: ' + s.out);
    const { Aedes } = require('aedes');
    const second = await Aedes.createBroker();
    const srv = net.createServer(second.handle);
    await new Promise(r => srv.listen(18831, r));
    cleanup.push(() => new Promise(r => { second.close(); srv.close(r); }));
    const seen = [];
    second.on('publish', p => { if (p.topic.endsWith('/connection')) seen.push(JSON.parse(p.payload).connectionState); });
    const end = Date.now() + 5000;
    while (!seen.includes('ONLINE') && Date.now() < end) await sleep(50);
    check(seen.includes('ONLINE'), '다시 붙어 ONLINE');
  });

  console.log(`\n통과 ${passed} · 실패 ${failed}`);
  aedes.close(); server.close();
  process.exit(failed ? 1 : 0);
})();
