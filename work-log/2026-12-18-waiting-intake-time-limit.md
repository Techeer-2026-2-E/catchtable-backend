# 웨이팅 접수 시간 기준 한도 (고도화 W3)

- 작업일: 2026-12-18
- 관련 이슈·PR·Notion: 고도화 계획 W3(결정 14). 이슈·PR 없음(로컬 커밋까지).
- 기준 브랜치·커밋·환경: 작업 트리 `고도화-웨이팅`, W2(`5266ae1`) 위. 로컬 PostgreSQL 테스트 DB `catchtable_test_b`(포트 55432), Redis 56392.

## 배경과 목표

접수 한도는 `waiting_intake_policy.capacity`에서 온 `waiting_intake_day.capacity` 고정 건수뿐이다. 발급이 느린 매장도 이 건수까지 202를 받아 고객이 오래 기다리고, 한도에 닿으면 `Retry-After: 2` 고정값을 받는다. 판정은 세 곳에 흩어져 있다.

1. 단건 접수 `WaitingReceiptRepository.issue` (`pending_count<capacity`)
2. 묶음 행별 판정 `WaitingBatchWriter.write` (`lockDay`의 `capacity-pending_count` room)와 `WaitingBatchRepository.issue`
3. 묶음 함수 `append_fresh_waiting_receipts` (`append_regular_open_receipts`도 이 함수를 부른다)

목표: 예상 대기 시간(미발급 접수 수 / 최근 발급 속도)이 60초를 넘으면 신규 접수만 429로 막는다. 고정 건수 한도는 최종 상한으로 남긴다. `Retry-After`는 1~10초. 스위치를 끄면 기존과 같다.

## 판단과 근거

- **기준값 하나를 장부 행에 저장해 세 곳이 공유한다.** `waiting_intake_day.time_limit`(V60, NULL이면 시간 한도 없음)에 "이 레인이 최대 대기 시간 안에 처리할 수 있는 미발급 건수" = `floor(최근 발급 속도 × 60초)`를 쓴다. 세 판정 모두 `capacity` 대신 `LEAST(capacity,time_limit)`를 본다. PostgreSQL `LEAST`는 NULL을 무시하므로 값이 없으면 기존 식과 같다. 판정이 장부 행 잠금 안에서 원자적으로 이뤄지고, 앱이 여러 대여도 같은 값을 본다. 앱 메모리에서 계산해 SQL 인자로 넘기는 방식은 DB 함수 서명을 바꿔야 하고 앱마다 판정이 갈릴 수 있어 택하지 않았다.
- **속도는 매장 레인 단위.** 예상 대기는 그 매장 대기열의 대기이고, 워커는 레인마다 따로 처리한다(전역 허가 2개를 나눠 씀). 전역 속도로 나누면 여러 매장이 동시에 몰릴 때 한 매장의 대기를 과소평가한다.
- **속도 측정은 공유 카운터의 변화량.** 각 앱이 `refresh-ms`(기본 500ms)마다 오늘 날짜의 장부 행을 읽어 `drained = last_sequence - pending_count`(등록·철회로 대기에서 빠진 수, 줄지 않음)를 표본으로 쌓고, 최근 `window`(기본 10초) 안 첫 표본과 마지막 표본의 차이 / 시간으로 속도를 낸다. 앱 메모리의 자기 발급 수를 세면 앱 3대일 때 각자 1/3만 보게 되므로 DB 카운터를 쓴다. 시간은 기존 `Clock` 기준.
- **속도를 모를 때는 시간 한도를 적용하지 않는다(고정 한도만).** 기동 직후, 표본 구간 1초 미만, 최근 구간에 빠진 건이 0건(워커가 아직 시작 안 했거나 멈춤)인 경우다. 이때 `time_limit`을 NULL로 되돌린다. 주의: 개점 직후 첫 1초가량과 워커의 접수 우선 구간(`admission-priority-ms`, 최대 1.8초) 동안에는 속도가 없어 고정 한도만 걸린다.
- **`Retry-After`는 예상 대기 계산에서 나온 "자리가 날 때까지 걸리는 시간".** `ceil((미발급 - 현재 한도 + 1) / 속도)`, 1~10초로 자른다. 거절된 신규 고객의 예상 대기는 정의상 60초를 넘어 그대로 쓰면 항상 10초가 되므로, 같은 속도로 언제 한 자리가 비는지를 알려 주는 쪽을 골랐다. 속도를 모르면 기존처럼 2초.
- **이미 받은 접수는 영향 없음.** 같은 키 재요청, 같은 회원의 진행 중 대기표(새 키 별칭), 기존 번호 재사용은 한도 판정보다 먼저 처리된다. 발급 워커(`ReceiptRegistration`)는 한도를 보지 않는다.
- **스위치를 끄면** 아무도 `time_limit`을 쓰지 않고, 앞선 실행이 남긴 값은 기동 시 지운다(같은 DB로 켠 회차·끈 회차를 번갈아 잴 때 대비). 거절은 기존 `BusinessException` 그대로라 `Retry-After: 2`.
- `time_limit` 갱신은 `FOR NO KEY UPDATE SKIP LOCKED`로 접수 트랜잭션이 잡은 행을 기다리지 않고 건너뛴다. 값이 바뀔 때만 쓴다.

## 실제 변경

- `V60__add_waiting_intake_time_limit.sql`: `waiting_intake_day.time_limit integer CHECK (>=0)` 추가, `append_fresh_waiting_receipts`를 같은 본문으로 다시 만들되 한도 식만 `LEAST(q.capacity,q.time_limit)`로 바꿈.
- `WaitingReceiptRepository`: 단건 판정 식 변경, `ledgerDays`·`setTimeLimit`·`clearTimeLimits`·`capacityFull` 추가.
- `WaitingBatchRepository`: `lockDay`의 room을 `LEAST(...)` 기준으로, 고정 한도 기준 `capacityRoom`도 반환. `issue` 조건 변경.
- `WaitingBatchWriter`: 시간 한도가 현재 대기보다 낮아지면 room이 음수일 수 있어 `==`를 `>=`로 바꿈. 거절 사유(시간/고정)를 구분해 `WaitingIntakeLimit.rejection`으로 만든 예외를 `Decision.failure`에 담는다.
- `WaitingIntakeService`: 단건 거절도 `WaitingIntakeLimit.rejection` 사용(고정 한도 여부는 거절 때만 한 번 조회).
- `WaitingIntakeLimit`(신규): 표본·속도·한도 계산과 기록, 거절 예외(`Full`, 계산된 `Retry-After`), 지표.
- `WaitingController`: `WaitingIntakeLimit.Full`을 429 + 계산된 `Retry-After`로 응답(컨트롤러 전용 처리기라 전역 처리기보다 우선).
- `deploy/docker-compose.yml`: `WAITING_INTAKE_TIME_LIMIT_ENABLED`(기본 false), `WAITING_INTAKE_TIME_LIMIT_MAX_WAIT`(60s), `WAITING_INTAKE_TIME_LIMIT_MAX_RETRY_AFTER`(10s).
- 지표: `waiting.intake.expected.wait.seconds` 게이지(오늘 레인 중 가장 긴 예상 대기, 속도를 모르면 0), `waiting.intake.rejected{limit=time|capacity}` 카운터. 고정 한도 거절은 스위치를 꺼도 `capacity`로 센다.
- 설정: `waiting.intake.time-limit.enabled`(false), `.max-wait`(60s), `.max-retry-after`(10s), `.window`(10s), `.refresh-ms`(500).

## 검증

| 확인한 내용 | 실제 명령 또는 방법·환경 | 결과·근거 |
| --- | --- | --- |
| 속도 없음(시작·1초 미만·0건)이면 고정 한도만 | `WaitingIntakeLimitTest.withoutARecentRateOnlyTheFixedCapacityApplies` (가변 Clock, 저장소 목) | 통과, 한도 미기록·기본 예외·게이지 0 |
| 한도 = 속도 × 60초, Retry-After 10초 상한, 시간/고정 구분 카운터 | `theBoundIsRateTimesMaxWaitAndRetryAfterIsTheTimeUntilRoom` | 통과(10건/초 → 600, 예상 70초, Retry-After 11→10) |
| 고정 한도가 최종 상한, Retry-After 최소 1초 | `theFixedCapacityStaysTheFinalCapAndRetryAfterIsAtLeastOneSecond` | 통과 |
| 발급이 멈추면 한도 해제 | `whenDrainStopsTheBoundIsRemoved` | 통과(NULL 기록) |
| 스위치 끔: 조회·기록 안 함, 기존 예외, 남은 값 삭제 | `switchedOffKeepsTheOriginalContractAndClearsStaleBounds` + 기존 `WaitingReceiptHttpTest`의 429 `Retry-After`를 `"2"`로 고정 비교 | 통과 |
| 세 경로가 같은 한도로 막고, 기존 접수는 인정·발급 | `WaitingIntakeTimeLimitTest`(실제 DB, HTTP): 단건 429 + `Retry-After: 6`, 진행 중 회원 새 키 200, 묶음 행별 거절, `append_fresh_waiting_receipts` 거절, 워커 발급 계속, 고정 한도 거절은 capacity로 집계 | 통과 |
| 전체 빌드 | `DB_NAME=catchtable_test_b REDIS_PORT=56392 ./gradlew build` | 통과(아래) |

빌드 결과: `./gradlew build` 종료코드 0, `build/test-results/test/*.xml` 집계 테스트 1,426건, 실패 0, 오류 0, 건너뜀 0.

## 남은 점과 후속 작업

- 개점 직후 속도가 생기기 전 구간에는 시간 한도가 걸리지 않는다. "1만 명/1초" 같은 첫 폭주는 고정 한도로만 막힌다. 첫 구간에도 걸어야 한다면 기본 속도 설정이 필요한데, 근거 수치가 없어 넣지 않았다.
- W2 묶음 발급을 켜면 발급 속도가 높아 60초 한도가 고정 한도보다 커지기 쉽다(예: 초당 수천 건 × 60초). 그 경우 시간 한도는 걸리지 않고 고정 한도만 걸린다. 측정에서 시간 한도를 보려면 `WAITING_INTAKE_TIME_LIMIT_MAX_WAIT`를 줄이거나 발급이 느린 조건을 써야 한다.
- 예상 대기 게이지는 매장별 태그 없이 최댓값 하나다(매장 수만큼 시계열이 늘지 않게).
- 앱마다 같은 행에 한도를 쓴다. 값이 조금씩 다를 수 있고 마지막 기록이 이긴다.

## 2026-12-18 후속: 발급 멈춤 때 한도가 풀리던 문제 (검토 M5)

- 문제: 창(10초) 동안 발급이 0건이면 `drained <= 0`이라 "속도 모름"으로 보고 `time_limit`을 NULL로 풀었다. 워커가 멈춘 바로 그때(예상 대기 무한) 신규를 capacity까지 받았다. 위 "판단과 근거"의 "최근 구간에 빠진 건이 0건이면 고정 한도만"은 이 수정으로 바뀐다.
- 변경(`WaitingIntakeLimit.estimate`): 미발급이 있고(`pending > 0`), 표본이 창 전체를 덮는데(`span >= window`) 그동안 빠진 건이 0이면 **멈춤**으로 본다. 한도 = `min(capacity, pending)`이라 여유가 0이 되어 신규만 429, 이미 받은 접수와 워커 발급은 그대로다. 다시 한 건이라도 빠지면 다음 갱신(0.5초)에 속도 기준 한도로 돌아간다. 거절 `Retry-After`는 예측할 속도가 없으므로 최대값(`max-retry-after`, 기본 10초).
- "속도를 모름"(시간 한도 없이 고정 한도만)은 기동 직후 표본 1개, 표본 1초 미만, 표본이 창보다 짧은데 아직 빠진 건이 없음(개점 직후·접수 우선 구간), 기다리는 접수가 없는 한가한 레인으로 좁혔다.
- 창 전체를 덮는지 알 수 있도록 표본은 "창보다 오래된 것 중 가장 최근 1개"까지 남긴다(이전에는 창 밖 표본을 모두 지워 span이 항상 창보다 짧았다). 그래서 속도 계산 구간이 최대 창 + 갱신 주기(10.5초)가 된다.
- 지표: `waiting.intake.stalled.lanes` 게이지(멈춤으로 본 오늘 레인 수) 추가. 멈춘 레인은 예상 대기 게이지에 넣지 않는다(무한대를 넣으면 그래프 축이 깨진다). 멈춤으로 막은 거절은 `waiting.intake.rejected{limit=time}`으로 센다.
- 검증: `WaitingIntakeLimitTest.whenIssuingStopsForAWholeWindowNewIntakeIsBlockedUntilItDrainsAgain`(9초 멈춤은 직전 속도 한도 유지, 11초 멈춤은 한도 = 대기 500·게이지 1·Retry-After 10·time 거절, 다시 빠지면 속도 한도 50으로 복귀·게이지 0), `withoutARecentRateOnlyTheFixedCapacityApplies`(기동 직후·1초 미만·창보다 짧은 무발급·한가한 레인은 한도 없음). Clock은 가변 테스트 시계.

## 2026-12-19 후속: 재시작한 앱이 다른 앱의 한도를 덮던 문제 (재검토 F8)

- 문제: 앱마다 자기 메모리 표본으로 판정해 같은 `time_limit`에 쓴다. 멈춤 도중 앱 하나가 재시작하면 그 앱은 표본이 창보다 짧아 "모름"(NULL)을 쓰고, 다른 앱은 멈춤 한도(대기 건수)를 써서 0.5초마다 한도가 NULL과 대기 건수 사이를 오갔다. NULL인 순간에는 신규가 capacity까지 들어올 수 있었다.
- 변경(`WaitingIntakeLimit`): 판정에 `decided`를 두고, 공유 한도는 **판정할 근거가 있는 앱만** 쓴다. 속도를 아는 경우(표본 1초 이상 + 빠진 건 있음), 멈춤(창 전체 무발급 + 대기 있음), 창 전체를 본 한가한 레인(대기 0 → NULL로 지움)이 근거 있음이다. 표본이 창보다 짧아 모르는 앱(기동·재시작 직후)은 쓰지 않는다.
- 낡은 한도가 남지 않는 조건: 켜진 앱은 기동 후 최대 창 + 갱신 주기(10.5초) 안에 창 전체 표본을 갖고 위 셋 중 하나로 반드시 다시 쓴다. 그래서 모든 앱이 꺼졌다 켜져도 낡은 한도는 그 시간까지만 남는다. 스위치를 끈 앱은 기존대로 기동 때 남은 한도를 모두 지운다(`clearWhenDisabled`). 기록 시각 열은 이 조건으로 충분해 추가하지 않았다(마이그레이션 없음).
- 비용: 재시작 직후 최대 10.5초는 재시작 전 한도가 그대로 쓰인다. 그 사이 발급이 다시 빠지면 1초 표본만으로 속도를 알게 되어 바로 새 한도를 쓴다.
- 검증: `WaitingIntakeLimitTest.aRestartedAppWithAShortHistoryLeavesAnotherAppsBoundAlone`(짧은 표본 동안 다른 앱의 한도 500을 덮지 않고, 창이 차도 같은 판정이라 쓰지 않으며, 다시 빠지면 속도 한도 60을 씀), `aStaleBoundIsClearedOnceAFullWindowShowsAnIdleLane`(남은 한도 500이 있는 한가한 레인은 창이 찬 뒤 NULL로 지움).
