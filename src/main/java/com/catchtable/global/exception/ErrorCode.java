package com.catchtable.global.exception;


import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;

@Getter
@RequiredArgsConstructor
public enum ErrorCode {

    INVALID_INPUT(HttpStatus.BAD_REQUEST, "요청 값이 올바르지 않습니다."),
    RESOURCE_NOT_FOUND(HttpStatus.NOT_FOUND, "요청한 경로를 찾을 수 없습니다."),
    METHOD_NOT_ALLOWED(HttpStatus.METHOD_NOT_ALLOWED, "지원하지 않는 요청 방식입니다."),
    UNSUPPORTED_MEDIA_TYPE(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "지원하지 않는 요청 본문 형식입니다."),
    STORE_NOT_FOUND(HttpStatus.NOT_FOUND, "매장을 찾을 수 없습니다"),
    TABLE_NOT_FOUND(HttpStatus.NOT_FOUND, "테이블을 찾을 수 없습니다"),
    DUPLICATE_TABLE_NUMBER(HttpStatus.CONFLICT, "이미 사용 중인 테이블 번호입니다."),
    TABLE_HAS_RESERVATIONS(HttpStatus.CONFLICT, "변경한 테이블 조건과 충돌하는 예약이 있습니다."),
    BUSINESS_HOUR_HAS_RESERVATIONS(HttpStatus.CONFLICT, "변경한 영업시간과 충돌하는 예약이 있습니다."),
    BUSINESS_HOUR_HAS_WAITINGS(HttpStatus.CONFLICT, "접수된 웨이팅이 있어 지금 영업하지 않는 시간으로 변경할 수 없습니다."),
    DUPLICATE_BUSINESS_DAY(HttpStatus.BAD_REQUEST, "같은 요일의 영업시간이 중복되었습니다."),
    INVALID_BUSINESS_HOUR(HttpStatus.BAD_REQUEST, "영업 시작 시각과 종료 시각이 같을 수 없습니다."),
    INVALID_BUSINESS_HOUR_PRECISION(HttpStatus.BAD_REQUEST, "영업시간은 분 단위로 입력해야 합니다."),
    INVALID_BREAK_TIME(HttpStatus.BAD_REQUEST, "브레이크타임은 시작·종료를 함께 입력하고 영업시간 안에 있어야 합니다."),
    PAST_BUSINESS_DATE(HttpStatus.BAD_REQUEST, "지난 날짜의 영업시간은 변경할 수 없습니다."),
    SPECIAL_BUSINESS_DAY_NOT_FOUND(HttpStatus.NOT_FOUND, "특정일 영업 설정을 찾을 수 없습니다."),
    INTERNAL_SERVER_ERROR(HttpStatus.INTERNAL_SERVER_ERROR, "서버 오류가 발생했습니다."),
    INVALID_TABLE_CAPACITY(HttpStatus.BAD_REQUEST, "최소 인원은 1명 이상이고 최대 인원 이하여야 합니다."),
    INVALID_RESERVATION_POLICY(HttpStatus.BAD_REQUEST, "도착 유예시간은 이용시간보다 짧아야 합니다."),
    INVALID_DEPOSIT_POLICY(HttpStatus.BAD_REQUEST, "예약금을 사용하면 금액은 1원 이상, 환불 정책은 필수입니다."),
    BOOKING_NOT_OPEN_YET(HttpStatus.BAD_REQUEST, "아직 예약을 받지 않는 날짜입니다."),
    BOOKING_DEADLINE_PASSED(HttpStatus.BAD_REQUEST, "예약 마감 시간이 지났습니다."),
    UNAUTHORIZED(HttpStatus.UNAUTHORIZED, "회원 식별 정보가 없습니다."),
    MEMBER_NOT_FOUND(HttpStatus.NOT_FOUND, "회원을 찾을 수 없습니다."),
    RESERVATION_NOT_FOUND(HttpStatus.NOT_FOUND, "예약을 찾을 수 없습니다."),
    RESERVATION_NOT_MODIFIABLE(HttpStatus.CONFLICT, "변경할 수 없는 예약입니다."),
    RESERVATION_NOT_CANCELLABLE(HttpStatus.CONFLICT, "취소할 수 없는 예약입니다."),
    RESERVATION_PAYMENT_REQUIRED(HttpStatus.CONFLICT, "예약금 결제가 필요합니다. 선점 생성 → 결제 준비 → 승인 경로를 이용해 주세요."),
    RESERVATION_DEPOSIT_TERMS_UNAVAILABLE(HttpStatus.CONFLICT, "매장의 예약금 조건을 확인할 수 없습니다. 잠시 후 다시 시도해 주세요."),
    REFUND_DATA_NOT_READY(HttpStatus.CONFLICT, "결제 내역과 환불 정책을 확인한 후 계산할 수 있습니다."),
    REFUND_NOT_COMPLETED(HttpStatus.CONFLICT, "환불 완료를 확인한 후 예약을 취소할 수 있습니다."),
    FORBIDDEN_MEMBER_TYPE(HttpStatus.FORBIDDEN, "이 기능을 사용할 수 없는 회원 유형입니다."),
    WAITING_NOT_FOUND(HttpStatus.NOT_FOUND, "웨이팅을 찾을 수 없습니다."),
    WAITING_NOT_CANCELLABLE(HttpStatus.CONFLICT, "취소할 수 없는 웨이팅입니다."),
    WAITING_NOT_TERMINABLE(HttpStatus.CONFLICT, "호출된 웨이팅만 미응답·노쇼 처리할 수 있습니다."),
    WAITING_NOT_CALLABLE(HttpStatus.CONFLICT, "호출할 수 없는 웨이팅입니다."),
    WAITING_NOT_RESPONDABLE(HttpStatus.CONFLICT, "응답할 수 없는 웨이팅입니다."),
    WAITING_NOT_ENTERABLE(HttpStatus.CONFLICT, "입장 처리할 수 없는 웨이팅입니다."),
    WAITING_TABLE_NOT_SEATABLE(HttpStatus.CONFLICT, "운영 중이 아니거나 신청 인원을 수용할 수 없는 테이블입니다."),
    WAITING_NOT_RECALLABLE(HttpStatus.CONFLICT, "호출 재전송할 수 없는 웨이팅입니다."),
    WAITING_NOT_DEFERRABLE(HttpStatus.CONFLICT, "순번을 연기할 수 없는 웨이팅입니다."),
    WAITING_DEFER_LIMIT_EXCEEDED(HttpStatus.CONFLICT, "순번은 최대 2회까지 연기할 수 있습니다."),
    WAITING_RECEIPT_KEY_CONFLICT(HttpStatus.CONFLICT, "이미 다른 웨이팅 신청에 사용한 요청 키입니다."),
    AVAILABILITY_BUSY(HttpStatus.SERVICE_UNAVAILABLE, "예약 가능 시간 조회가 몰리고 있습니다. 잠시 후 다시 조회해 주세요."),
    WAITING_INTAKE_FULL(HttpStatus.TOO_MANY_REQUESTS, "접수 대기 한도에 도달했습니다. 같은 요청 키로 잠시 후 다시 시도해 주세요."),
    WAITING_CLOSED(HttpStatus.CONFLICT, "현재 웨이팅 접수를 받지 않는 매장입니다."),
    WAITING_OUTSIDE_BUSINESS_HOURS(HttpStatus.CONFLICT, "영업 시간이 아니어서 웨이팅을 신청할 수 없습니다."),
    DUPLICATE_ACTIVE_WAITING(HttpStatus.CONFLICT, "이미 이 매장에 진행 중인 웨이팅이 있습니다."),
    WAITING_CONFLICT(HttpStatus.CONFLICT, "웨이팅 신청이 몰리고 있습니다. 잠시 후 다시 시도해 주세요."),
    MENU_NOT_FOUND(HttpStatus.NOT_FOUND, "메뉴를 찾을 수 없습니다."),
    REVIEW_NOT_WRITABLE(HttpStatus.CONFLICT, "이용 완료된 예약에만 리뷰를 작성할 수 있습니다."),
    REVIEW_WRITE_PERIOD_EXPIRED(HttpStatus.CONFLICT, "리뷰 작성 기간이 지났습니다."),
    REVIEW_ALREADY_EXISTS(HttpStatus.CONFLICT, "이미 리뷰를 작성한 예약입니다."),
    REVIEW_NOT_FOUND(HttpStatus.NOT_FOUND, "리뷰를 찾을 수 없습니다."),
    NOTIFICATION_NOT_FOUND(HttpStatus.NOT_FOUND, "알림을 찾을 수 없습니다."),
    INVALID_PUSH_SUBSCRIPTION(HttpStatus.BAD_REQUEST, "웹 푸시 구독 정보가 올바르지 않습니다."),

    // 결제
    PAYMENT_NOT_FOUND(HttpStatus.NOT_FOUND, "결제를 찾을 수 없습니다."),
    INVALID_PAYMENT_STATUS(HttpStatus.CONFLICT, "현재 결제 상태에서 할 수 없는 요청입니다."),
    REFUND_AMOUNT_EXCEEDED(HttpStatus.CONFLICT, "누적 환불액은 결제 금액을 넘을 수 없습니다."),
    PAYMENT_MISMATCH(HttpStatus.CONFLICT, "결제 정보가 주문과 일치하지 않습니다."),
    PAYMENT_KEY_ALREADY_USED(HttpStatus.CONFLICT, "이미 다른 결제에 사용된 결제 키입니다."),
    IDEMPOTENCY_CONFLICT(HttpStatus.CONFLICT, "같은 멱등키로 다른 요청을 보낼 수 없습니다."),
    PAYMENT_RECONCILIATION_REQUIRED(HttpStatus.CONFLICT, "결제 결과 확인이 필요합니다. 확인 후 같은 요청으로 다시 시도해 주세요."),
    PAYMENT_STATUS_CHECK_REQUIRED(HttpStatus.CONFLICT, "진행하거나 완료한 결제가 있습니다. 기존 결제 상태를 조회해 주세요."),
    PAYMENT_NOT_REFUNDABLE(HttpStatus.CONFLICT, "환불할 수 없는 결제 상태입니다."),
    PAYMENT_REFUND_FAILED(HttpStatus.CONFLICT, "결제사에서 환불을 거절했습니다.");



    private final HttpStatus status;
    private final String message;
}
