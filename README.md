# device-kit

개인과제 3 "IoT·로봇 데이터 수집 및 상태 관리"의 제공물입니다. 실습 기기의 펌웨어는 `stick-firmware` 저장소에 따로 있습니다.

| 파일 | 쓰임 |
| --- | --- |
| `docker-compose.yml` · `mosquitto/` | MQTT 브로커(1883 · 9001)와 Redis(6379) |
| `monitor.html` | 여러분 서버의 조회 API를 읽어 그리는 상태 화면 |
| `device-sim.jar` | 기기와 같은 메시지를 보내는 데이터 발생기 |

## 브로커와 Redis 띄우기

`docker-compose.yml`과 `mosquitto` 폴더를 같은 곳에 두고 실행합니다.

```bash
docker compose up -d
docker compose logs -f mosquitto     # 접속 · 구독 · 발행 · 거부 로그
```

| 무엇 | 주소 | 비고 |
| --- | --- | --- |
| 브로커(TCP) | `localhost:1883` | 기기와 서버가 붙는 곳 |
| 브로커(WebSocket) | `localhost:9001` | 브라우저가 붙는 곳 |
| Redis | `localhost:6379` | 비밀번호 없음 |

계정은 두 개입니다. 계정 이름과 같은 자리의 토픽만 읽고 쓸 수 있습니다.

| 계정 | 비밀번호 | 읽고 쓸 수 있는 토픽 |
| --- | --- | --- |
| `t01` | `t01-pass` | `lab/t01/#` · `uagv/v3/t01/#` |
| `t02` | `t02-pass` | `lab/t02/#` · `uagv/v3/t02/#` |

```txt
pattern readwrite lab/%u/#
pattern readwrite uagv/v3/%u/#
```

- 기기가 PC의 브로커에 붙으려면 PC 방화벽에서 1883 인바운드를 열어야 할 수 있습니다.
- 권한이 없는 토픽을 구독해도 구독 자체는 성공한 것처럼 보입니다. 메시지가 오지 않을 뿐입니다.
- 계정을 바꾸거나 더하려면 `docker-compose.yml`의 `mosquitto_passwd` 줄을 고치고 다시 띄웁니다.

터미널에서 직접 보내고 받아 볼 수 있습니다. `mosquitto_sub`·`mosquitto_pub`가 PC에 없으면 컨테이너 안의 것을 씁니다.

```bash
docker compose exec mosquitto mosquitto_sub -u t01 -P t01-pass -t 'lab/t01/#' -v
docker compose exec mosquitto mosquitto_pub -u t01 -P t01-pass -t lab/t01/device/AMR-HONG/telemetry \
  -m '{"serial":"AMR-HONG","seq":1,"ts":"2027-03-31T10:00:00+09:00","temp":23.0,"humi":48.0}'
```

## 상태 화면

`monitor.html`을 브라우저로 열고, 서버 주소(`http://localhost:8080`)를 확인한 뒤 **연결**을 누릅니다. 1초마다 아래 API를 읽어 그립니다.

| 탭 | 읽는 API |
| --- | --- |
| 온습도 | `GET /api/devices` → 기기마다 `GET /api/devices/{serial}/latest` |
| 로봇 | `GET /api/robots` → 기기마다 `GET /api/robots/{serial}/state`, `GET /api/robots/{serial}/actions` |

- 서버에 CORS 허용이 필요합니다(`@CrossOrigin` 또는 전역 설정). 파일을 바로 열면 출처가 `null`이므로 모든 출처를 허용해야 합니다.
- 화면은 과제 문서의 응답 예시에 있는 필드 이름을 읽습니다. 이름이 다르면 그 칸이 `—`로 나옵니다.
- 두 목록 API는 배열을 그대로 응답해야 합니다. 목록에서는 `serial`(장치)과 `serialNumber`(로봇)를 읽습니다.
- `status`가 `WARNING`이면 카드가 주의 색으로 바뀝니다. 로봇 카드는 `displayState`에 따라 색이 달라집니다.
- 화면 위쪽 줄이 빨갛게 바뀌면 거기 적힌 이유를 먼저 보세요(서버에 닿지 못함, 404, JSON 아님).
- 주소에 `?server=http://localhost:8080&tab=robot`을 붙이면 열자마자 연결합니다.

## 데이터 발생기

기기가 아직 없거나 "두 대째"가 필요할 때 씁니다. JDK 17 이상이 필요합니다.

```bash
java -jar device-sim.jar --mode sensor --team t01 --serial AMR-SIM1 --broker tcp://localhost:1883 --user t01 --pass t01-pass
java -jar device-sim.jar --mode robot  --team t01 --serial AMR-SIM2 --broker tcp://localhost:1883 --user t01 --pass t01-pass
```

| 옵션 | 기본값 | 뜻 |
| --- | --- | --- |
| `--mode` | (필수) | `sensor`: 2초마다 telemetry / `robot`: 1초마다 state |
| `--serial` | (필수) | 기기 ID. 영문·숫자·`-`·`_` 2~32자 |
| `--team` · `--user` · `--pass` | `t01` · `t01` · `t01-pass` | 토픽의 팀 자리와 브로커 계정 |
| `--broker` | `tcp://localhost:1883` | 브로커 주소 |
| `--bad-json` | 끔 | 일곱 번에 한 번, 중간에 잘린 메시지를 보냅니다 |
| `--reorder` | 끔 | 아홉 번에 한 번, 세 번 전의 메시지를 뒤늦게 한 번 더 보냅니다(번호가 거꾸로 옵니다) |
| `--silent N` | 끔 | 시작 10초 뒤 N초 동안 아무것도 보내지 않습니다. 연결은 그대로입니다 |
| `--restart` | 끔 | 시작 10초 뒤 재부팅을 흉내 냅니다. `connection` ONLINE을 다시 보내고 번호를 0부터 셉니다 |
| `--auto` | 끔 | 로봇: 허가된 노드로 스스로 가고 액션도 스스로 끝냅니다 |
| `--start-node` | `N-0001` | 로봇: 시작 노드 |
| `--temp` · `--humi` | `23.5` · `48` | 센서: 온도와 습도의 기준값 |
| `--battery` | `87` | 시작 배터리(%) |
| `--quiet` | 끔 | 메시지를 보낼 때마다 찍는 줄을 끕니다 |

`--silent`와 `--restart`를 함께 주면 침묵이 끝나고 5초 뒤에 재부팅을 흉내 냅니다.

### 손으로 하는 것을 키로

기기에서 손으로 하는 일을 키로 대신합니다. 키를 누르고 Enter를 칩니다.

| 키 | 센서 모드 | 로봇 모드 |
| --- | --- | --- |
| `h` | 손으로 쥐기/떼기(온도가 30℃ 위로) | |
| `m` | 입김(습도가 85%로 뛰었다 내려옴) | |
| Enter 또는 `a` | | A 버튼: 다음 허가 노드로 이동(2.5초) |
| `b` | | B 길게: 하던 액션을 끝냄 |
| `c` | | USB 꽂기/빼기(충전) |
| `t` | | 45° 넘게 기울이기/세우기(FATAL 오류) |
| `s` | 10초 침묵 | 10초 침묵 |
| `r` | 재부팅 흉내 | 재부팅 흉내 |
| `x` | 전원 끄기: 인사 없이 끊어 브로커가 `CONNECTION_BROKEN`을 대신 보냄 | 같음 |
| `q` | 끝내기: `OFFLINE`을 남기고 끊음 | 같음 |

`Ctrl+C`는 `q`와 같습니다. 창을 그냥 닫거나 프로세스를 강제로 죽이면 `x`와 같습니다.

### 실물 기기와 다른 점

- 온습도는 센서 값이 아니라 기준값 주변에서 조금씩 흔들리는 숫자입니다.
- 배터리는 10초에 0.2%씩 줄고, 충전 중에는 10초에 1%씩 찹니다.
- 로봇 모드의 규칙(허가된 노드까지만 감, 작은 `orderUpdateId` 무시, 하던 오더가 남아 있으면 새 오더 거절)은 기기와 같습니다.
- 제출 요건은 실물 기기로 확인한 캡처입니다. 발생기는 보조 수단입니다.

## 안 될 때

| 보이는 것 | 확인할 것 |
| --- | --- |
| `docker compose up`에서 `port is already allocated` | 다른 브로커가 이미 1883을 쓰고 있습니다. `docker ps --filter "publish=1883"`로 찾아 `docker stop <이름>`으로 멈춘 뒤 다시 띄웁니다. 강의 실습용 브로커를 켜 둔 경우가 많습니다 |
| 발생기: `브로커에 붙지 못했습니다` | `docker compose ps`로 브로커가 떠 있는지, `--broker` 주소 |
| 발생기: `브로커가 접속을 거절했습니다` | `--user` · `--pass` |
| 구독했는데 아무것도 안 옴 | 토픽의 팀 자리가 계정 이름과 같은지. `docker compose logs mosquitto`의 `Denied` 줄 |
| 발생기를 두 번 띄웠더니 서로 끊김 | 같은 `--serial`로 두 개를 띄우면 먼저 붙은 쪽이 끊깁니다 |
| 상태 화면: `서버에 닿지 못했습니다` | 서버가 떠 있는지, 주소, CORS 허용 |
| 상태 화면: 칸이 `—` | 응답의 필드 이름이 과제 문서의 예시와 같은지 |

## 직접 빌드하고 시험하기

```bash
cd sim
gradle jar                                  # build/libs/device-sim.jar
npm install aedes mqtt && node test/e2e.js  # 발생기를 시험용 브로커에 붙여 보는 시험 14개
```

발생기는 외부 라이브러리 없이 JDK만으로 만듭니다. MQTT 3.1.1은 필요한 만큼만 직접 구현했습니다(`sim/src/main/java/sim/Mqtt.java`).
