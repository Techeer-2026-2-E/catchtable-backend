# 고도화 전후 측정 도구

웨이팅 폭주, Redis 장애, 알림의 "도입 전"과 "도입 후"를 같은 장비·같은 자원 설정에서 재는 도구다. 측정은 Mac mini에서 한다. 이 맥북은 JAR 빌드와 결과 보관만 맡는다.

## 구성

| 파일 | 역할 |
| --- | --- |
| `sync.sh` | 이 맥북에서 실행. `jar <커밋> <이름>`은 커밋을 따로 풀어 `bootJar`를 만들어 보낸다. `push`는 도구와 대시보드를 보내고, `pull`은 결과를 가져온다 |
| `lab.sh` | Mac mini에서 PostgreSQL 16, Redis 7, 앱 1대 또는 3대, nginx 부하분산(`cth-lb`), Prometheus(1초 수집), Grafana와 이미지 렌더러를 띄운다. 모든 컨테이너·네트워크·볼륨은 `cth-` 접두사와 `catchtable-hardening=measure` 라벨을 쓴다 |
| `common.env` | `deploy/docker-compose.yml`과 같은 배포 스위치(장부 접수, 비동기 접수, 예약 가능 조회 캐시, 알림톡 simulation) |
| `switches/*.env` | 비교할 스위치만 담는다. `dev`(도입 전, 추가 없음), `off`(feat/hardening 스위치 모두 끔), `r1`, `w2-64`, `w2-256` |
| `loadgen/` | Go 부하 생성기. `waiting`(열린 모델 접수와 `Retry-After` 간격 재조회), `notify`(대기열 생성, SSE 구독, 점주 호출) |
| `waiting/`, `redis-outage/`, `notification/` | 주제별 fixture, 1회 실행(`run.sh`), 1회 요약(`analyze.py`) |
| `batch.sh` | 한 주제의 전 조건(앱 1·3대 × 경우 × 3회)을 차례로 돈다 |
| `report.py` | 주제별 회차 표(`summary-runs.csv`)와 조건별 요약(`summary.md`) |
| `dash.py` | 회차마다 Grafana 패널 PNG(`panels/`)를 남긴다. 같은 패널, 같은 Y축, 회차 시작 기준 같은 길이의 시간 범위 |

자원 설정은 전후가 같아야 한다. 앱 1대는 CPU 3, 메모리 2g, heap 768m, Hikari 12, Tomcat 스레드 120이다. 앱 3대는 각각 CPU 1, 768m, heap 256m, Hikari 4(합계 12), 스레드 40이다(work-log/329와 같은 값). PostgreSQL은 CPU 2·2g, Redis는 CPU 1, nginx는 CPU 1, 부하 생성기는 CPU 2다. 이 값은 `lab.sh`의 `app_profile`과 `base`에 있고 회차마다 `meta.txt`에 기록된다.

## 처음 한 번

```bash
# 이 맥북, 저장소 루트
tools/hardening-measure/sync.sh jar 14efb12 dev                 # 도입 전 JAR (origin/dev)
tools/hardening-measure/sync.sh push
# Mac mini
cd ~/orca/experiments/catchtable-hardening/lab
./lab.sh template waiting dev
./lab.sh template redis-outage dev
./lab.sh template notification dev
```

템플릿 DB는 해당 JAR의 Flyway로 만든다. 새 마이그레이션이 들어간 JAR을 재면 회차마다 `fresh` 뒤 앱이 기동하며 남은 마이그레이션을 적용한다. 스키마가 크게 바뀌면 그 JAR로 `template`을 다시 만든다.

## 한 주제 측정

```bash
# Mac mini, lab 폴더
./batch.sh waiting <jar> <switch>          # 앱 1·3대 × open1s·spread10s·limit × 3회
./batch.sh redis-outage <jar> <switch>     # 앱 1·3대 × refuse·pause × 3회
./batch.sh notification <jar> <switch>     # 앱 1·3대 × 다섯 장면 × 3회
python3 report.py <topic>
python3 dash.py <topic> ../results/<topic>/raw/<jar>-<switch>/*
# 이 맥북
tools/hardening-measure/sync.sh pull
```

결과는 `~/orca/experiments/catchtable-hardening/results/<topic>/raw/<jar>-<switch>/<조건>-r<회차>/`에 쌓인다. 회차 폴더에는 `meta.txt`(커밋, JAR 해시, 스위치, 자원, 시작 시각), 원자료(`client.jsonl`, `k6.csv.gz`, `pg.txt`, DB 덤프), `summary.json`, `panels/*.png`가 있다.

## 도입 후 재측정

결정 20에 따라 같은 JAR(`feat/hardening`)에서 스위치 끔과 켬을 모두 잰다. `origin/dev`(`dev` JAR) 결과는 참고 기준으로 둔다.

```bash
# 이 맥북
tools/hardening-measure/sync.sh jar feat/hardening h-<짧은해시>
tools/hardening-measure/sync.sh push
# Mac mini
./batch.sh redis-outage h-<짧은해시> off
./batch.sh redis-outage h-<짧은해시> r1
./batch.sh waiting h-<짧은해시> off
./batch.sh waiting h-<짧은해시> w2-64
./batch.sh waiting h-<짧은해시> w2-256
./batch.sh notification h-<짧은해시> off
./batch.sh notification h-<짧은해시> <N1~N3 스위치 파일>
python3 report.py <topic>; python3 dash.py <topic> ../results/<topic>/raw/h-<짧은해시>-*/*
```

새 스위치는 `switches/<이름>.env`에 환경변수 한 줄씩 넣는다. Y축을 넘는 패널이 있으면 `dash.py`의 Y축 최대값을 올리고 전후 회차를 모두 다시 그린다. Prometheus 자료는 `cth-prom-data` 볼륨에 60일 남는다.

## 측정 정의

- 웨이팅: 매장 1에 회원 1만 명이 1초(`open1s`) 또는 10초(`spread10s`) 동안 고르게 `POST /api/user/waitings`를 보낸다. `limit`은 1만 명/1초에 미처리 한도 3천이다. 202를 받은 고객은 `Retry-After`만큼 기다렸다가 대기표를 다시 조회한다. 첫 접수 응답은 요청 전송부터 응답까지, 번호 확인은 요청 전송부터 번호가 보이는 첫 조회까지다. 매장 2에는 폭주 3초 전부터 폭주 뒤 20초까지 초당 5건을 접수해 다른 매장 영향을 본다. 유실, 중복, 역전은 앱을 내린 뒤 장부(`waiting_receipt`)와 `waiting` 행을 대조한다.
- Redis 장애: 예약 가능 조회를 1대 1,350/초, 3대 500/초로 보낸다. 정상 10~25초, 26초에 장애, 56초에 복구, 복구 뒤 30초를 잰다. 거절형은 `redis-server`를 종료하고 다시 띄운다(빈 캐시). 멈춤형은 `docker pause`와 `unpause`다. 쓰기는 초당 10건의 선점 후 즉시 해제다. 201과 409(자리 없음)는 정상 응답이고 5xx와 시간 초과를 실패로 센다. DB 연결은 `pg_stat_activity` 0.2초 표본과 Hikari 지표로 본다.
- 알림: 한 번 띄운 앱에서 다섯 장면을 차례로 돈다. 대기 10·100·500명 전원 접속, 100명 끊김·재접속 반복(4~10초마다 끊고 3초 뒤 `Last-Event-ID`로 재접속), 100명 미접속이다. 점주가 앞 순번부터 호출하고, 호출 요청 전송부터 고객이 `WAITING_CALLED`를 받기까지를 잰다. 받지 못한 호출은 유실이다. 적체 나이는 `notification_job` 미처리 행의 최고 나이를 0.2초마다 센 값이다.
