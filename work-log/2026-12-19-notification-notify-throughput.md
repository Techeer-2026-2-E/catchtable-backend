# NOTIFY 레인 처리량 붕괴 수정

- 작업일: 2026-12-19
- 관련: 고도화 W1 측정(D, feat/hardening e7eea40, `h-e7eea40-w-all-diag`, 앱 1대, W2·W3·W1·N1 켬, 1만 명 SSE 연결 뒤 1만/1초 접수)
- 기준: `고도화-알림` (feat/hardening 36378a7 병합 뒤), 격리 테스트 DB `catchtable_test_a`

## 배경

측정에서 NOTIFY PENDING이 27초에 9,878건까지 쌓였고, 9~33초 NOTIFY 결과는 초당 약 1.7건이었다. 같은 시각 Hikari 대기가 2,042건(대기표 재조회 폭주)이었다. 번호 발급 SSE를 받은 고객은 1만 명 중 84명이었다. 측정 설정(`meta.txt`): `NOTIFICATION_CLUSTER_ENABLED=true`, N2·N3는 꺼짐. 그래서 가져가기는 `lockClaimableRouted`를 탔다. 다만 아래 두 원인은 스위치와 무관한 기본 경로에도 있고, **origin/dev에도 같은 구조가 있었다**(같은 OR 조건 쿼리, `NOTIFY_CONCURRENCY = 2`, 결과 건별 기록). origin/dev에는 W1이 없어 1만 건 폭주가 생기지 않았을 뿐이다.

## 원인과 근거

1. **처리량 = 동시 2건 ÷ 연결 대기 시간.** NOTIFY 레인은 빈 슬롯 수(최대 2)만큼만 가져오고, 건마다 결과 기록 TX를 따로 열었다. 슬롯은 결과 기록이 끝나야 풀린다. 재조회 폭주로 Hikari 대기열이 2천 건이면 연결 하나를 얻는 데 1초 안팎이 걸린다. 그러면 레인은 초당 약 2건만 끝낸다. 관측된 1.7건/초와 맞는다. 가져가기에도 연결이 필요해 같은 대기를 더 겪는다.
2. **가져가기가 끝난 작업 이력을 매번 훑는다.** 상태 조건 `status = 'PENDING' OR (status = 'PROCESSING' AND lease_until <= now)` 때문에 PENDING 부분 인덱스(`idx_notification_job_pending (kind, id) WHERE status='PENDING'`)를 못 쓴다. 대신 기본키 순서로 훑으며 DONE 행을 걸러낸다. 끝난 작업은 7일 보관되고, PENDING보다 작은 id에 쌓인다. 그래서 이력이 많을수록 가져가기 한 번이 느려지고, 그동안 연결을 잡고 있다.
   - `EXPLAIN (ANALYZE, BUFFERS)`(테스트 DB, DONE 10만 + PENDING 1만, limit 2): `lockClaimable` 실행 20~55ms, `Index Scan using notification_job_pkey ... Rows Removed by Filter: 100000`. `lockClaimableRouted`도 같다(연결 행 조회는 인덱스를 타며 영향이 작음).
   - 같은 조건에서 상태를 `status = 'PENDING'`으로만 두면 `Index Scan using idx_notification_job_pending`, 실행 0.06~0.12ms. 범용 계획(`plan_cache_mode = force_generic_plan`, limit 64)에서도 같은 인덱스를 탄다.
   - "같은 회원의 앞선 NOTIFY가 없을 것" `NOT EXISTS`는 `idx_notification_job_open_member`로 행당 한 번의 인덱스 조회라 O(n²)가 아니다.

## 고친 것

- **가져가기 쿼리 분리**(`NotificationJobRepository`): lease가 지난 PROCESSING(`lockExpired*`, `idx_notification_job_lease`)을 먼저, 남은 자리에 PENDING(`lockPending*`, 부분 인덱스)을 가져온다. 순서 조건(같은 회원 NOTIFY, 같은 매장·날짜·앱 fanout)과 앱 간 위치 조건은 SQL 조각을 공유해 그대로 둔다. `FOR UPDATE SKIP LOCKED`, lease, 최대 3회는 그대로다. 새 마이그레이션 없음.
- **NOTIFY 묶음 처리**(`NotificationJobWorker`, `NotificationJobProcessor.completeAll`): 한 번에 최대 64건을 TX 1번으로 가져오고, 동시에 최대 2건씩 SSE로 쓴 뒤, 결과를 TX 1번에 기록한다(작업 id 순서로 잠금). 연결을 빌리는 횟수가 건당 약 2번에서 64건당 2번으로 준다. 같은 회원 작업은 SQL에서 한 번에 하나만 가져오므로 묶음 안에서 순서가 섞이지 않는다. 재시도(쓰기 기한 초과)·넘기기(N1)·오류는 결과에서 빠지고 기존처럼 처리된다. 느린 연결도 쓰기 기한(500ms)에서 끊기므로 묶음은 lease(30초) 안에 끝나고, 넘으면 기존 `ClaimProgress`가 연장한다.
- 바꾸지 않은 것: fanout·push 레인은 한 건씩 그대로다(fanout은 매장·날짜로 합쳐져 건수가 적고, push는 외부 HTTP라 묶음 기록의 이득이 작다). 연결 풀 자체(크기·전용 풀)는 바꾸지 않았다.

## 개발 확인 수치 (측정 결과가 아님)

테스트 DB(`catchtable_test_a`, 이 맥북 Docker)에서 DONE 10만 건 + PENDING NOTIFY 1만 건(회원별 1건)을 두고, PL/pgSQL로 "가져가기 → DONE 기록"을 반복했다. 연결 풀 대기와 SSE 전송은 빠진 DB 쪽 비용만이다.

| 방식 | 결과 |
| --- | --- |
| 이전(OR 조건, 한 번에 2건) | 250번 가져가기(500건)에 2,332ms, 가져가기 1번 9.33ms(건당 약 4.7ms). DONE 접두가 늘수록 더 느려진다 |
| 이후(만료 먼저 + PENDING 부분 인덱스, 한 번에 64건) | 149번 가져가기(나머지 9,500건 전부)에 103ms, 가져가기 1번 0.69ms(건당 약 0.01ms) |

## 검증

| 확인한 내용 | 방법 | 결과 |
| --- | --- | --- |
| 실행 계획 | 위 `EXPLAIN (ANALYZE, BUFFERS)` | 위와 같음 |
| 묶음 가져가기·묶음 기록, 재시도 분리 | `NotificationNotifyBatchTest` | (빌드 허용 뒤 실행) |
| 회원별 순서·최대 3회·lease·SKIP LOCKED·만료 재가져가기 | 기존 `NotificationJobAttemptTest`, `NotificationClusterTest`, 알림 통합 테스트 | (빌드 허용 뒤 실행) |

## 남은 점

- 실제 처리량은 연결 풀 대기에 여전히 좌우된다. 묶음 2번의 연결 대기마다 최대 64건이 끝나므로, 같은 대기(약 1초)에서도 초당 수십 건 이상이 기대된다. 실제 값은 D의 재측정으로 확인한다.
- 호출(`WAITING_CALLED`)은 전송 중 호출 상태 조회로 연결을 한 번 더 빌린다(이번에 바꾸지 않음).
