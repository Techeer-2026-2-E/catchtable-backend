# 앱 여러 대에서 웨이팅 번호 발급이 5초씩 멈추는 문제

## 배경

최종 JAR 4864dff 측정(Mac mini, 앱 3대, 앱마다 1 CPU·연결 풀 4개, 1만 명/10초, 20% SSE 구독)에서 w-all(W1, W2 64, W3, N1)이 끔보다 느렸다. 번호 확인 p95는 24.4초에서 38.4초로, 발급 완료는 32초에서 52초로 늘었다. 1만 명/1초(open1s)에서는 켬이 더 빨랐다. 비교표는 `results/waiting/compare-h-4864dff-w-all.md`다.

## 원인

발급이 약 5초씩 통째로 멈춘다. `waiting.csv`의 매장 1 발급 시각에서 2초 넘는 공백을 세면 다음과 같다.

| 조건(spread10s) | r1 | r2 | r3 |
| --- | --- | --- | --- |
| dev-dev 3app | 1번(5.0초) | 0 | 0 |
| h-4864dff w-off 3app | 0 | 0 | 2번(5.0초) |
| h-4864dff w-all 3app | 4번(5.1~5.5초) | 2번(5.3~5.7초) | 6번(5.2~5.5초) |
| 모든 스위치 1app | 0 | 0 | 0 |

w-all r3에서는 52초 중 약 31초가 이 공백이다. `pg.txt`를 보면 멈춘 동안 PENDING·PROCESSING 접수 수가 그대로이고 앱의 활성 DB 세션은 1개 안팎이다. 경합으로 느려진 것이 아니라 시간이 지나기를 기다린 것이다.

코드에서는 다음과 같이 일어난다.

1. 한 앱이 `claimPrefix`로 레인 앞쪽 접수(최대 64행)를 PROCESSING으로 바꾸고 lease(5초)를 건 뒤 커밋한다.
2. 이어서 `complete`가 레인 잠금을 `pg_try_advisory_xact_lock`으로 잡는다. 그 순간 다른 앱의 `claimPrefix`가 같은 잠금을 쥐고 있으면 `false`를 돌려주고 끝난다.
3. claim한 행은 PROCESSING으로 남는다. 다른 앱의 `claimPrefix`는 head의 lease가 살아 있어 가져가지 못한다. 레인 전체가 lease(`waiting.dispatch.lease-ms` 5000) 만료까지 멈추고, 로그도 남지 않는다.

origin/dev의 `ReceiptRegistration.complete`도 같은 구조라 dev에도 있던 잠재 문제다. dev-dev 3app r1의 5.0초 공백이 그 예다.

W1을 켜면 더 잦아지는 이유는 추정이다. 덤프로 확인하지는 않았다. 앱마다 1 CPU에서 W1의 NOTIFY 처리가 CPU를 쓰면 다른 앱의 `claimPrefix` TX가 잠금을 쥐는 시간이 길어지고, 그만큼 `complete`의 try가 빗나갈 확률이 커진다고 본다.

다른 후보는 원인이 아니다.

- **W3 한도가 앱마다 엇갈리는 것:** 429 수는 회차마다 크게 다르다. 그래도 W2+W3만 켠 e7eea40 w23-64 3app은 12초 안에 끝났다.
- **N1 LISTEN 연결:** Hikari 풀 밖의 DriverManager 연결이라 풀을 줄이지 않는다.
- **N1 하트비트:** 5초 공백은 N1이 없는 끔과 dev에서도 난다.

원인 2는 따로 남는다. 멈춤을 빼도 w-all 3app의 발급은 초당 약 200~300건이다. w23-64 3app은 약 1000건, w-all 1app은 약 960건이다. W1의 발급 TX 안 알림 기록과 NOTIFY 레인이 같은 1 CPU·풀 4를 쓰는 비용으로 본다. 원인 1을 고친 뒤 다시 재서 정한다.

## 변경

- `ReceiptWorkRepository.awaitLane`을 추가했다. savepoint 안에서 `SET LOCAL lock_timeout`을 걸고 `pg_advisory_xact_lock`으로 기다린다. 시간이 넘으면(55P03) savepoint로 되돌려 TX를 계속 쓸 수 있게 한다. 잠금을 얻으면 lock_timeout을 기본값으로 돌린다. 뒤 문장의 행 잠금 대기에는 상한을 걸지 않는다.
- `ReceiptRegistration.complete`는 try 잠금 대신 `awaitLane`(기본 `waiting.dispatch.lane-wait-ms` 1000)을 쓴다. 시간 초과면 claim한 행을 바로 release해 다른 앱이 lease를 기다리지 않고 가져가게 한다. 그리고 warn 로그와 카운터 `waiting.dispatch.lane.wait.timeout`을 남긴다.
  - 연결을 쥔 채 무한정 기다리지 않도록 상한은 1ms 이상, lease 미만으로 제한했다.
  - complete는 TX 첫 문장에서 이 잠금만 기다리고, 다른 잠금 경로(`claimPrefix`, `settleOneCancel`)는 모두 try라서 교착이 생기지 않는다.
- `completeFirstAndReleaseRemainder`는 첫 행 완료가 실패해도 나머지 행을 release한다. 전에는 첫 행이 실패하면 나머지가 lease까지 남았다.
- 즉시 경로(`WaitingDispatch.afterCommit`의 claim → complete)와 워커 경로(`advance`)는 같은 `complete`를 써서 같은 규칙을 따른다. 시간 초과면 즉시 경로는 202를 주고 워커가 이어서 발급한다.

## 재현 테스트

`ReceiptRegistrationTest`에 두 개를 추가했다.

- `completeWaitsForALaneLockHeldBrieflyByAnotherApp`: 다른 연결이 레인 잠금을 쥔 동안 complete가 끝나지 않고 기다린다. 잠금이 풀리면 번호 발급까지 끝낸다. 수정 전에는 바로 `false`라서 실패한다.
- `completeReleasesItsClaimWhenTheLaneStaysLocked`: 잠금이 1초 넘게 풀리지 않으면 약 1초 뒤 `false`를 돌려준다. 접수는 PENDING·토큰 없음으로 돌아가고 카운터가 1 오르며, 바로 다시 claim해 발급할 수 있다. 수정 전에는 PROCESSING으로 남아 실패한다.

## 검증

- 측정 장비 사용 제한(이 맥북과 Mac mini 모두 측정 중) 때문에 작성 시점에는 빌드·테스트를 돌리지 않았다. 아래는 빌드 창이 열린 뒤의 결과다.
- 대상 환경: 테스트 DB `catchtable_test_b`(localhost:55432), Redis localhost:56392.
- 수정 전: main 두 파일과 `BulkReceiptRegistrationTest`를 테스트 커밋 57450f1 상태로 되돌리고 `./gradlew test --tests com.catchtable.waiting.service.ReceiptRegistrationTest`를 돌렸다. 8개 중 새 테스트 2개가 실패했다.
  - `completeWaitsForALaneLockHeldBrieflyByAnotherApp`: complete가 기다리지 않고 바로 끝났다(future가 300ms 안에 완료).
  - `completeReleasesItsClaimWhenTheLaneStaysLocked`: complete가 0.001초 만에 `false`로 끝났다(기대 0.9~3초).
- 수정 후 같은 테스트와 `BulkReceiptRegistrationTest`: 15개 모두 통과했다. 새 테스트는 0.336초, 1.044초 걸렸다.
- 수정 후 `./gradlew build`: 성공. 테스트 1528개, 실패 0, 오류 0, 건너뜀 0.

## 남은 점

- 수정 뒤 w-all 3app-spread10s를 다시 재서 5초 공백이 사라지는지, `waiting.dispatch.lane.wait.timeout`이 얼마나 오르는지 본다.
- 원인 2(W1의 묶음당 비용)는 재측정 뒤 정한다. 줄인다면 NOTIFY 레인의 회원별 조회(설정, `connectedElsewhere`)를 묶음으로 바꾸는 것이 다음 후보다.
- W1 때문에 잦아진다는 부분은 추정이다. 확인하려면 공백 중 다른 앱의 `claimPrefix` TX 시간을 재야 한다.
