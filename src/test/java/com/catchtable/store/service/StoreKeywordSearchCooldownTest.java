package com.catchtable.store.service;

import com.catchtable.payment.ReconcileTestClock;
import com.catchtable.review.repository.ReviewRepository;
import com.catchtable.store.dto.StoreSearchCondition;
import com.catchtable.store.repository.BusinessHourRepository;
import com.catchtable.store.repository.MenuRepository;
import com.catchtable.store.repository.StoreRepository;
import com.catchtable.store.search.StoreSearchIndex;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

// OpenSearch 실패 후 대기 시간 동안 DB 검색만 사용
class StoreKeywordSearchCooldownTest {

    static final OffsetDateTime NOW = OffsetDateTime.parse("2030-01-20T12:00:00+09:00");
    static final Duration COOLDOWN = Duration.ofSeconds(30);

    @Test
    @DisplayName("OpenSearch 실패 뒤 대기 시간 안에는 OpenSearch를 부르지 않고 DB 검색, 지나면 다시 시도한다")
    void skipsOpenSearchDuringCooldown() {
        AtomicInteger calls = new AtomicInteger();
        RestClient down = RestClient.builder().baseUrl("http://opensearch")
                .requestInterceptor((request, body, execution) -> {
                    calls.incrementAndGet();
                    throw new ResourceAccessException("down");
                }).build();
        StoreSearchIndex index = new StoreSearchIndex(down, new ObjectMapper(), "stores", 1.1, true, COOLDOWN);
        StoreRepository stores = mock(StoreRepository.class);
        ReconcileTestClock clock = new ReconcileTestClock();
        clock.set(NOW);
        StoreService service = new StoreService(stores, mock(BusinessHourRepository.class), mock(MenuRepository.class),
                mock(StoreOpenStatusService.class), mock(ReviewRepository.class), clock,
                mock(StoreOpenWindowService.class), Optional.of(index));
        StoreSearchCondition keyword = new StoreSearchCondition(null, "돈까스", null, null, null, 0, 10);

        service.searchStores(keyword);
        clock.set(NOW.plus(COOLDOWN).minusSeconds(1));
        service.searchStores(keyword);
        assertThat(calls).hasValue(1);

        clock.set(NOW.plus(COOLDOWN));
        service.searchStores(keyword);
        assertThat(calls).hasValue(2);
        verify(stores, times(3)).searchFiltered(isNull(), any(), isNull(), isNull(), anyInt(), anyLong());
    }
}
