package com.catchtable.notification.repository;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

// 알림함·작업 여러 건을 한 문장으로 저장. 건별 insertIfAbsent / insert*IfAbsent와 같은 열과 충돌 규칙.
@Repository
@RequiredArgsConstructor
public class NotificationBatchRepository {
    private final JdbcTemplate jdbc;

    public record Inbox(long memberId, long targetId, String type, String message, String eventKey) {}

    public record Job(String jobKey, long memberId, String eventType, long targetId, Integer callCount, String payload) {}

    // 새로 저장한 행의 event_key -> 알림함 id. 같은 event_key가 이미 있던 행은 돌려주지 않는다.
    @Transactional(propagation = Propagation.MANDATORY)
    public Map<String, Long> insertInbox(List<Inbox> rows, OffsetDateTime now) {
        var ids = new HashMap<String, Long>();
        jdbc.query("""
                insert into notification (member_id, target_id, type, message, event_key, created_at)
                select i.m, i.t, i.ty, i.msg, i.k, ?
                from unnest(?::bigint[], ?::bigint[], ?::varchar[], ?::varchar[], ?::varchar[]) as i(m, t, ty, msg, k)
                on conflict (member_id, event_key) do nothing
                returning event_key, id
                """, rs -> { ids.put(rs.getString(1), rs.getLong(2)); }, now,
                array("bigint", rows.stream().map(Inbox::memberId).toList()),
                array("bigint", rows.stream().map(Inbox::targetId).toList()),
                array("varchar", rows.stream().map(Inbox::type).toList()),
                array("varchar", rows.stream().map(Inbox::message).toList()),
                array("varchar", rows.stream().map(Inbox::eventKey).toList()));
        return ids;
    }

    // kind: NOTIFY 또는 PUSH
    @Transactional(propagation = Propagation.MANDATORY)
    public int insertJobs(String kind, List<Job> rows, OffsetDateTime now) {
        return insertJobs(kind, rows, now, null);
    }

    // notBefore: 단계적 전달(N3)의 보류 시각. null이면 바로 가져갈 수 있다(기존 동작)
    public int insertJobs(String kind, List<Job> rows, OffsetDateTime now, OffsetDateTime notBefore) {
        return jdbc.update("""
                insert into notification_job
                    (kind, job_key, member_id, event_type, target_id, call_count, payload, status, created_at, not_before)
                select ?, i.k, i.m, i.ty, i.t, i.c, cast(i.p as jsonb), 'PENDING', ?, cast(? as timestamptz)
                from unnest(?::varchar[], ?::bigint[], ?::varchar[], ?::bigint[], ?::int[], ?::text[]) as i(k, m, ty, t, c, p)
                on conflict (job_key) do nothing
                """, kind, now, notBefore,
                array("varchar", rows.stream().map(Job::jobKey).toList()),
                array("bigint", rows.stream().map(Job::memberId).toList()),
                array("varchar", rows.stream().map(Job::eventType).toList()),
                array("bigint", rows.stream().map(Job::targetId).toList()),
                array("int4", rows.stream().map(Job::callCount).toList()),
                array("text", rows.stream().map(Job::payload).toList()));
    }

    private static SqlArrayValue array(String type, List<?> values) {
        return new SqlArrayValue(type, values.toArray());
    }
}
