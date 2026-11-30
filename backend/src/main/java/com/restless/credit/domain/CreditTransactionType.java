package com.restless.credit.domain;

/** 크레딧 변동 종류. docs/domains/auction/state-machines.md 5절. */
public enum CreditTransactionType {
    /** 지급: 보유 + */
    GRANT,
    /** 입찰 수락: 묶인 금액 + */
    HOLD,
    /** 추월: 묶인 금액 − */
    RELEASE,
    /** 낙찰: 보유 −, 묶인 금액 − */
    CAPTURE,
    /** PG 충전 승인: 보유 + */
    CHARGE,
    /** 경매 낙찰 대금 지급: 판매자 보유 + */
    SALE,
    /** 충전 환불 요청: 보유 − */
    REFUND,
    /** 환불 PG 거절 복구: 보유 + */
    REFUND_REVERT,
    /** 주최자 모의 출금: 보유 − */
    WITHDRAW,
    /** 탈퇴 시 남은 보유 크레딧 소멸: 보유 − */
    FORFEIT
}
