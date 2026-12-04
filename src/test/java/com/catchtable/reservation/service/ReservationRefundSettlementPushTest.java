package com.catchtable.reservation.service;

import com.catchtable.member.entity.Member;
import com.catchtable.notification.dto.CustomerNotificationEvent;
import com.catchtable.notification.dto.NotificationType;
import com.catchtable.payment.repository.PaymentRefundRepository;
import com.catchtable.reservation.entity.CancellationActor;
import com.catchtable.reservation.entity.Reservation;
import com.catchtable.reservation.repository.ReservationRefundRequestRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

// 예약 취소 푸시 기준: 요청 그 자리에서 끝난 본인 취소만 푸시하지 않는다
class ReservationRefundSettlementPushTest {

    private final ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
    private final ReservationRefundSettlementService settlement = new ReservationRefundSettlementService(
            mock(ReservationRefundRequestRepository.class), mock(PaymentRefundRepository.class), events);

    @ParameterizedTest(name = "{0} 취소, 늦게 확정={1} → 푸시={2}")
    @CsvSource({
            "CUSTOMER, false, false",   // 본인 즉시 취소 (환불 0원 포함)
            "CUSTOMER, true,  true",    // 본인 취소지만 환불이 늦게 끝남
            "OWNER,    false, true",    // 점주 취소는 항상 푸시
            "OWNER,    true,  true"})
    @DisplayName("예약 취소 알림의 푸시 여부")
    void pushCancel(CancellationActor actor, boolean late, boolean expected) {
        settlement.canceled(reservation(actor), late);

        var captor = ArgumentCaptor.forClass(CustomerNotificationEvent.class);
        verify(events).publishEvent(captor.capture());
        assertThat(captor.getValue().type()).isEqualTo(NotificationType.RESERVATION_CANCELED);
        assertThat(captor.getValue().pushCancel()).isEqualTo(expected);
    }

    private static Reservation reservation(CancellationActor actor) {
        Member member = mock(Member.class);
        when(member.getId()).thenReturn(7L);
        Reservation reservation = mock(Reservation.class);
        when(reservation.getId()).thenReturn(11L);
        when(reservation.getMember()).thenReturn(member);
        when(reservation.getCancellationActor()).thenReturn(actor);
        when(reservation.getCancellationReason()).thenReturn("매장 사정");
        return reservation;
    }
}
