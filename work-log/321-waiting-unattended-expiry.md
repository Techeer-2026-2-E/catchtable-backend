# 호출되지 않은 웨이팅 06:00 자동 정리

- 작업일: 2026-12-01
- 관련 이슈·PR·Notion: [#321](https://github.com/Techeer-2026-2-E/catchtable-backend/issues/321), 발표 피드백 [W12](2026-11-30-presentation-feedback.md), 비즈니스 메트릭 [#309 기록](309-business-metrics.md)의 남은 점. Notion 정본에는 이 동작이 없다.
- 기준 브랜치·커밋·환경: `fix/waiting-unattended-expiry`, `origin/dev@780d187`, 로컬 격리 PostgreSQL 16·Redis 7 컨테이너

## 배경과 목표

자동 만료(`WaitingExpiryScheduler`)는 호출 기한이 지난 `CALLED`·`CONFIRMED`만 끝낸다. 한 번도 호출되지 않은 `WAITING`은 점주가 취소하지 않으면 날짜가 지나도 진행 중으로 남았다. 고객 이용 내역에는 계속 진행 중으로 보이고, 비즈니스 메트릭의 기다린 시간별 고객 취소율은 이 건을 분모에서 조용히 뺐다.

## 판단과 근거

건하 결정(2026-12-01)에 따랐다.

- **정리 시각:** 매일 06:00(Asia/Seoul) 일괄. 자정을 넘겨 영업하는 매장이 있어 자정 정리는 진행 중인 손님을 끝낼 수 있다.
- **06:00 일괄과 매장별 영업 종료 시각 비교:** 지표는 지난 날짜만 집계하고 점주 화면은 오늘 목록만 보여서, 매장 영업이 끝나자마자 정리해도 보이는 차이가 없다. 매장별 방식도 휴무일이나 영업시간이 없는 매장에는 결국 일괄 시각이 필요하다. 그래서 일괄 시각을 먼저 둔다.
- **대상:** 접수일(`waiting_date`)이 오늘보다 이전인 `WAITING`만. 오늘 접수 건, `CALLED`·`CONFIRMED`(기존 호출 기한 만료가 처리), 이미 끝난 건은 건드리지 않는다.
- **표시:** 상태는 기존 `NO_SHOW`, 종료 사유는 새 값 `UNATTENDED_EXPIRED`. 고객·점주 알림과 대기열 변경 이벤트는 보내지 않는다. 지난 날짜 대기열이라 갱신할 화면이 없다.
- **지표:** 노쇼율에서 미처리 예약을 따로 세는 것처럼 "미호출 자동 정리"로 따로 세고, 기다린 시간별 고객 취소율 분모에서 뺀다.

## 실제 변경

- `WaitingEndReason.UNATTENDED_EXPIRED` 추가. `end_reason`·`waiting_end_history.reason`·`waiting_event.event_type`에 값 제약(CHECK)이 없고 길이(30·30·64)도 충분해 마이그레이션은 만들지 않았다.
- `Waiting.expireUnattended(today, now)`: `WAITING`이고 접수일이 오늘 이전일 때만 `NO_SHOW`·`UNATTENDED_EXPIRED`·`ended_at`을 기록하고 종료 이력을 만든다. 처리자는 시스템(`actor_id` null)이다.
- `WaitingExpiryScheduler.expireUnattendedWaitings()`: `@Scheduled(cron = "${waiting.unattended-expiry-cron:0 0 6 * * *}", zone = "Asia/Seoul")`. 오늘 날짜는 기존 `Clock`으로 정한다. 대상 ID를 읽은 뒤 기존 호출 기한 만료와 같은 건별 트랜잭션·행 잠금(`findByIdForUpdate`) 후 재확인을 따른다. 종료 이력과 웨이팅 이벤트(`UNATTENDED_EXPIRED`, source `WAITING_END_HISTORY`)는 기존 만료와 같게 남기고 알림 이벤트는 발행하지 않는다. 건별 반복은 기존 메서드와 공유하도록 묶었고 실패 로그 문구는 그대로다.
- `Waiting.markNoShow`: 사유가 `UNATTENDED_EXPIRED`인 건은 `409 WAITING_NOT_TERMINABLE`. 상태가 `NO_SHOW`라 정정 경로에 들어갈 수 있었는데, 호출된 적 없는 웨이팅을 노쇼로 바꾸지 못하는 기존 규칙을 유지한다.
- 고객 응답 `WaitingPositionResponse`(`GET /api/user/waitings/{id}`)와 `HistoryItemResponse`(`GET /api/user/reservations`)에 `endReason` 추가. 백엔드는 문구 대신 상태 코드를 내려주므로, 같은 `NO_SHOW`를 사유로 구분할 수 있게 하는 최소 변경이다. 계약: [기능49 문서](../docs/frontend/feature-49-waiting-no-show.md#미호출-자동-정리와-종료-사유-표시--2026-12-01)
- 테스트 설정에서 `waiting.unattended-expiry-cron=-`로 실제 스케줄을 끈다. 다른 테스트 컨텍스트가 06:00에 고정 날짜 데이터를 끝내지 않게 하려는 것이고 테스트는 메서드를 직접 호출한다.
- 대시보드 `business-3-waiting.json`: "미호출 자동 정리" 패널 추가, "웨이팅 결과"에 같은 항목 분리, "기다린 시간별 고객 취소율" 분모에서 제외. 시연 데이터의 "남은 대기" 건은 다음 날 06:00 정리로 바꿨다.
- 문서: [비즈니스 메트릭](../docs/business-metrics.md#3-웨이팅), [SSE 이벤트 표](../docs/waiting-sse-durability.md)

### 이번 정리로 동작이 바뀌는 곳

`WaitingStatus.ACTIVE`를 쓰는 곳을 확인했다. 중복 신청 검사(`WaitingService`, `WaitingBatchRepository.registered`, `ReceiptRegistration`), 앞 팀 수, 영업시간 변경 충돌 검사, 점주 목록, 순번 SSE 대상은 모두 같은 매장·같은 날짜로 조회해서 지난 접수일 건의 영향을 받지 않는다. 날짜 조건 없이 상태만 보는 곳은 아래처럼 06:00 뒤에 바뀐다.

| 위치 | 이전 | 이후 |
| --- | --- | --- |
| 이용 내역 `GET /api/user/reservations` (`HistoryService`) | 지난 `WAITING`이 진행 중(`active: true`)에 남음 | 종료(`ENDED`), `status: NO_SHOW`, `endReason: UNATTENDED_EXPIRED` |
| 웨이팅 상세 `GET /api/user/waitings/{id}` | 지난 날짜 기준 앞 팀 수 계산 | 종료로 응답, `teamsAhead` null |
| 고객 취소 `DELETE /api/user/waitings/{id}`·대기표 취소 | 지난 `WAITING`도 취소됨 | `409 WAITING_NOT_CANCELLABLE`, 대기표는 `REJECTED` |
| 점주 미응답·노쇼 처리 | `WAITING`이라 409 | 정리 뒤에도 409 (위 가드) |

## 검증

| 확인한 내용 | 실제 명령 또는 방법·환경 | 결과·근거 |
| --- | --- | --- |
| 06:00 경계 | `WaitingExpirySchedulerTest.unattendedScheduleRunsAtSixInSeoul`: 어노테이션의 cron·zone과 `CronExpression`의 05:59 → 같은 날 06:00, 06:00 → 다음 날 06:00 | 통과 |
| 정리 대상과 멱등 | `expiresOnlyPastUnattendedTeamsOnceWithoutNotifications`: 전날 `WAITING`만 정리, 오늘 `WAITING`·전날 `CALLED`·`CONFIRMED`·`CANCELED` 유지, 두 번째 실행 0건, 종료 이력 1건·`waiting_event` 1건 | 통과 |
| 알림 미발행 | 같은 테스트: `CustomerNotificationEvent`·`WaitingQueueChangedEvent` 0건, 매장·고객·점주 `notification_job` 0건 | 통과 |
| 고객 응답 | 같은 테스트: 상세와 이용 내역(ENDED)에 `NO_SHOW` + `endReason: UNATTENDED_EXPIRED` | 통과 |
| 엔티티 경계·노쇼 정정 가드 | `WaitingExpireTest` | 통과 |
| 전체 빌드 | 격리 컨테이너 `postgres:16`(55433, `catchtable_test`)·`redis:7-alpine`(56379)에서 `DB_HOST=localhost DB_PORT=55433 DB_NAME=catchtable_test DB_USERNAME=catchtable DB_PASSWORD=catchtable REDIS_HOST=localhost REDIS_PORT=56379 ./gradlew build` | BUILD SUCCESSFUL, 137개 클래스 1306개 테스트 실패·건너뜀 0 |
| 대시보드 쿼리 | 위 컨테이너의 `catchtable_demo`(테스트 DB 스키마 복사)에 `seed_demo_data.sql`과 `grafana-reader.sql` 적용 뒤 `PSQL='docker exec -i ct-unattended-pg psql -U grafana_reader -d catchtable_demo' python3 scripts/business-metrics/check_dashboard_sql.py` | 실패 0건. 최근 30일 미호출 자동 정리 102건(신청 대비 1.7%), 웨이팅 결과의 노쇼 128건과 분리, 남은 대기 0건. 고객 취소율 30분 넘게 구간 19.9% → 20.7%(분모 제외 전후) |

CI·프런트 화면·배포 환경 확인은 이 기록 시점에 하지 않았다.

## 남은 점과 후속 작업

- Notion 정본에 없는 동작(06:00 정리, `UNATTENDED_EXPIRED`, 응답의 `endReason`)이다. 팀 공유와 정본 반영이 필요하다.
- 프런트는 `endReason`으로 "자동 종료" 같은 문구를 보여 줘야 한다. 로컬에서 본 프런트(`cf633c2`)는 웨이팅 `NO_SHOW`를 "순번 만료"·"호출에 응답하지 않거나 …" 문구로 보여 준다. 프런트 확인 필요.
- 배포 후 첫 06:00 실행은 그동안 쌓인 지난 날짜 `WAITING`을 모두 정리한다. 이 건들의 `ended_at`은 정리 시각이다.
- 매장별 영업 종료 시각 기준 정리는 하지 않았다. 필요해지면 일괄 06:00을 기본값으로 두고 추가한다.
