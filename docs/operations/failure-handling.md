# 장애 처리 설계

테스트 계획과 별도로, 장애마다 아래 항목을 정의한다. 아직 채우지 않은 항목은 TBD로 둔다. 아래 표의 "테스트"는 그 장애를 재현해 검증하는 테스트다. 작성 틀의 상세 항목은 아직 채우지 않았다.

## 작성 틀

| 항목 | 내용 |
|---|---|
| 장애 지점 | |
| 관측 가능한 증상 | |
| 유지해야 할 상태 | |
| 재시도 가능 여부 | |
| 복구 주체 | |
| 최종 상태 | |
| 보장할 불변식 | |
| 검증 테스트 | |

## 대상 장애 (Drop)

| ID | 장애 | 상태 |
|---|---|---|
| F-01 | 재고 점유 후 Order 생성 실패 | 테스트: `DropReservationIntegrationTest.inv01AndInv07OrderFailureRollsBackInventorySlotAndOrderThenSameKeyCanRetry` (전체 롤백) |
| F-02 | MySQL Deadlock, Lock Timeout | 일부: 결제 준비·승인 시작 잠금 순환은 `PaymentFlowTest.prepareAndApprovalStartOverlapWithoutDeadlockOr500` (#73). 일반 Lock Timeout은 TBD |
| F-03 | PG 승인 거절 | 테스트: `DropPaymentAcceptanceTest.failureBeforeDeadlineKeepsHoldForRetry`, `failureAfterDeadlineReleasesStock`, `PaymentFlowTest.pgRejectedCommitsFailureAndAttemptContext` |
| F-04 | PG 승인 타임아웃 | 테스트: `PaymentFlowTest.inv10_timeoutAndLostResponseRemainUnknown`, `DropPaymentAcceptanceTest.unknownResultProtectsStockUntilReconciled` |
| F-05 | PG 승인 성공 후 응답 유실 | 테스트: `PaymentReconciliationTest.lostResponseRecoversActualApprovalWithoutApprovingAgain` |
| F-06 | PG 승인 직후 서버 종료 | 미완료 결제 재확인 작업이 PROCESSING을 재조회한다. 테스트: `PaymentReconciliationTest.staleProcessingApprovedUsesStoredAttemptOnce` |
| F-07 | PG 승인 후 DB 구매 확정 실패 | 테스트: `PaymentFlowTest.technicalFailureRollsBackResultAndReturnsProcessing`, `PaymentReconciliationTest.handlerExceptionRollsBackAndDoesNotBlockNextPayment`, `DropApprovalRollbackRecoveryIntegrationTest` (#270) |
| F-08 | 중복 승인 결과 처리 | 테스트: `DropPaymentAcceptanceTest.duplicateConfirmationsApplyOnce`, `PaymentReconciliationTest.reconciliationRacesUserConfirmButApprovesOnce` |
| F-09 | PG 환불 취소 결과 불명확 | 테스트: `PaymentReconciliationTest.cancelUnknownCompletesWithStoredKind`, `cancellationUnknownCanBeRetriedRepeatedlyWithoutInvalidSelfTransition` |
| F-10 | PG 취소 성공 후 서버 종료 | 미완료 결제 재확인 작업이 같은 키로 취소를 다시 보낸다. 테스트: `PaymentReconciliationTest.staleCancelPendingRetriesSameKeyOutsideTx` |
| F-11 | 예약 만료 Worker 중복 실행 | 테스트: `DropPaymentLifecycleIntegrationTest.twoExpiryWorkersReleaseOnceAndDisabledSchedulerLeavesRunnableJob`, `DropPaymentAcceptanceTest.approvalStartRacesExpiryWithOneOutcome` |
| F-12 | 구매 입장 제어 저장소 장애 | TBD |
| F-13 | 구매 확정 커밋 후 리스너 실행 전 서버 종료 (이벤트 유실) | [ADR-0001](../decisions/0001-event-handling.md) 관측 방법 참고 |

## 대상 장애 (Auction)

경매는 PG를 부르지 않는다. 입찰과 종료는 DB 트랜잭션 하나로 끝나므로, 장애가 나면 전체 롤백되고 같은 요청이나 다음 스케줄러 주기가 다시 처리한다. 상세는 [transactions.md](../domains/auction/transactions.md) "장애 시나리오".

| ID | 장애 | 상태 |
|---|---|---|
| A-01 | 입찰 트랜잭션 중 실패 (크레딧 부족 등) | 전체 롤백, 같은 키로 재시도하면 새로 판단. 테스트: `BidApiTest.크레딧이_부족하거나_지갑이_없으면_거절되고_아무것도_남지_않는다`, `거절된_키로_다시_보내면_새로_판단한다` |
| A-02 | 입찰 커밋 후 응답 유실 (같은 키 재전송) | 처음 입찰을 현재 상태와 함께 돌려줌. 테스트: `BidApiTest.같은_키로_다시_보내면_한_번만_반영되고_현재_상태를_준다`, `BidConcurrencyTest.같은_키_동시_재전송은_입찰_한_건이고_모두_같은_입찰을_받는다_INV_AU_12` |
| A-03 | 종료 스케줄러 중복 실행 | 결과와 차감은 한 번. 테스트: `AuctionCloseServiceTest.종료를_동시에_여러_번_실행해도_결과와_차감은_한_번이다_INV_AU_02` |
| A-04 | 종료 직전 입찰과 종료 경합 | 테스트: `AuctionCloseServiceTest.종료_직전_입찰과_종료가_경합해도_종료_시각_이후_입찰은_없고_낙찰자는_마지막_입찰자다` |
| A-05 | 종료 트랜잭션 중 실패 (결과·차감 일부만 반영 위험, INV-AU-13) | 한 트랜잭션이라 함께 롤백되고 다음 주기에 다시 종료된다. 테스트: `AuctionCloseFailureTest.차감_뒤_결과_저장에서_실패하면_차감까지_함께_롤백되고_다시_종료하면_한_번만_차감된다_INV_AU_13` |
| A-06 | 스케줄러에서 경매 하나의 종료 실패 | 로그와 `auction.scheduler.failure{action=close}`를 남기고 다음 경매를 계속 처리. 실패한 경매는 다음 주기에 다시 종료한다. 테스트: `AuctionCloseFailureTest.스케줄러에서_경매_하나의_종료가_실패해도_나머지는_종료되고_실패한_경매는_다음_주기에_종료된다` |
| A-07 | SSE 연결 끊김, 전송 실패 | 입찰·확보는 그대로, 로그와 `auction.stream.failure{stage}`. 테스트: `AuctionStreamTest.연결이_끊겨도_입찰과_확보는_그대로다_INV_AU_09` |
| A-08 | 입찰·종료 커밋 후 서버 종료로 실시간 전송 유실 | 클라이언트가 재접속할 때 상세 API로 최신 상태를 받는다. 보정 작업 없음 |

## 대상 장애 (Credit)

충전과 환불은 공통 결제를 쓴다. 낙찰 대금, 출금, 소멸은 PG를 부르지 않는다. 상세는 [transactions.md](../domains/auction/transactions.md) TX-AU-4, 6~9.

| ID | 장애 | 상태 |
|---|---|---|
| C-01 | 충전 승인 뒤 지급 실패 | 결제가 확정되지 않고 재확인 작업이 한 번만 지급. 테스트: `CreditChargeFailureTest` |
| C-02 | 환불 차감 내역 저장 실패 | 환불이 시작되지 않고 PG도 부르지 않는다. 테스트: `CreditRefundRecoveryTest.차감_내역_저장이_실패하면_환불이_시작되지_않고_PG도_부르지_않는다` |
| C-03 | 환불 PG 결과 불명확 | 차감한 채 두고 재확인 작업이 완료나 거절로 확정. 테스트: `CreditChargeRefundTest.PG_응답_불명확이면_차감과_PENDING을_유지하고_재확인_거절은_복구한다`, `CreditRefundRecoveryTest.결과를_모르던_환불을_재확인_작업이_완료로_확정한다` |
| C-04 | PG 취소 성공 뒤 완료 반영 실패 | 202, 차감 유지. 재확인 작업이 완료한다. 테스트: `CreditRefundRecoveryTest.PG_취소_뒤_완료_반영이_실패하면_차감을_유지하고_재확인_작업이_완료한다` |
| C-05 | PG 거절 뒤 복구 내역 저장 실패 | 거절 반영이 함께 롤백되고 재확인 작업이 한 번만 복구. 테스트: `CreditRefundRecoveryTest.거절_반영에서_복구_내역_저장이_실패하면_함께_롤백되고_재확인_작업이_한_번만_복구한다` |
| C-06 | 환불 상태 불일치 (대상 없음, 다른 상태) | 로그 `CREDIT_CHARGE_REFUND_STATE_MISMATCH`와 `payment.result.handler.failure{stage=credit_charge}`. 운영 확인 대상 |
| C-07 | 판매자 지급 실패 | 낙찰과 함께 롤백, 다음 주기에 다시 종료 (A-05와 같음) |
| C-08 | 모의 출금 내역 저장 실패, 같은 키 재전송 | 함께 롤백. 같은 키는 한 번만 차감. 테스트: `CreditWithdrawalFailureTest`, `CreditWithdrawalApiTest` |
| C-09 | 탈퇴 소멸 실패 | 탈퇴와 토큰 폐기까지 롤백. 테스트: `CreditForfeitFailureTest` |
| C-10 | 탈퇴 확인과 커밋 사이에 시작된 충전이 탈퇴 뒤 승인 | 지급되지만 회원이 쓸 수 없다. 자동 처리 없음, 운영 확인 대상 |

## 대상 장애 (Notification)

알림 실패는 입찰, 낙찰, 추첨, 결제, 환불을 되돌리지 않는다. 자동 재시도는 없다 ([ADR-0013](../decisions/0013-notification.md)).

| ID | 장애 | 상태 |
|---|---|---|
| N-01 | 저장 실패 | 로그(알림 키)와 `notification.failure{stage=save}`. 테스트: `AuctionNotificationFailureTest`, `CreditRefundNotificationEventTest` |
| N-02 | 대기열 초과 | 버리고 로그와 `notification.failure{stage=rejected}`. 테스트: `NotificationDispatcherTest` |
| N-03 | 커밋 직후 서버 종료 | 유실. 정상 종료는 최대 10초 기다린다. 낙찰·판매·유찰·환불과 팬미팅 당첨·승격·만료·환불, 티켓팅·드롭 취소와 환불 완료는 누락 확인 쿼리로 찾는다. 추월과 확인 중 결제의 결과는 찾을 수 없다 |
| N-04 | 정리 작업 실패 | `notification.failure{stage=cleanup}`. 다음 날 다시 실행 |
| N-05 | 여러 명에게 보내는 중 일부 저장 실패 (#683) | 실패한 사람마다 로그와 `notification.failure{stage=save}`. 나머지는 계속 저장 |
| N-06 | 여러 명에게 보내는 중 서버 종료 (#683) | 10초 안에 못 끝낸 나머지는 유실. 누락 확인 쿼리로 찾는다 |
| N-07 | 드롭 취소 알림의 구매자 조회 실패 (#685) | 로그와 `notification.failure{stage=save}`, 그 뒤 구매자는 유실. 누락 확인 쿼리로 찾는다 |

## 미완료 결제 재확인 작업 (#46)

결제 모듈이 미완료 결제를 조회하고 [ADR-0003](../decisions/0003-payment-module-boundary.md)의 동기 Handler로 도메인을 함께 확정한다.
승인은 **재요청하지 않고 조회만** 한다. PG 호출 전후 DB 트랜잭션을 분리하며 결과 반영 시 결제 행 → 환불 행 → Handler의 도메인 행 순으로 잠근다.
후보를 읽을 때의 상태와 잠근 뒤의 상태가 다르면 그 결과는 반영하지 않는다. Handler 예외는 전체 반영을 롤백하고 다음 실행에서 다시 조회한다.

| 대상 | PG 조회 결과 | 처리 |
|---|---|---|
| 오래된 PROCESSING / UNKNOWN | Approved, 금액 일치 | 공통 TX-B: APPROVED + `onApproved`. Handler reject면 COMPENSATION 환불 생성 후 트랜잭션 밖 취소, 공통 TX-C로 반영 |
| 동일 | Approved, 금액 불일치 | UNKNOWN 보호 상태 유지/진입, `payment.amount.mismatch`. PROCESSING에서 처음 진입할 때만 `onUnknown` |
| 동일 | NotApproved (최종 미승인) | FAILED + `onFailed`, 저장된 `approval_started_at`으로 시도 문맥 전달 |
| 동일 | InProgress | 상태 유지 |
| 동일 | Unknown | UNKNOWN 유지. PROCESSING이면 UNKNOWN + `onUnknown` |
| 동일 | NotFound, 승인 시작 후 15분 미만 | UNKNOWN 유지. PROCESSING이면 UNKNOWN + `onUnknown` |
| 동일 | NotFound, 승인 시작 후 15분 이상 | FAILED(`PG_NOT_FOUND`) + `onFailed` |
| 동일 | Cancelled | 외부 취소 이상으로 UNKNOWN 유지/진입, 오류 로그 + `payment.reconcile.anomaly{reason=unexpected_cancelled}`. 자동 환불 확정 안 함 |
| READY, `expires_at < now` | PG 호출 없음 | 잠금 후 여전히 READY이고 기한이 지났으면 FAILED(`EXPIRED`) + `onFailed(notStarted)`. 활성 시도 UNIQUE 해제. 기한 NULL은 제외 |
| 오래된 CANCEL_PENDING / CANCEL_UNKNOWN | Cancelled | 저장된 환불 REQUESTED/UNKNOWN → COMPLETED, 결제 CANCELLED, `onRefunded(paymentId, refund.kind)` |
| 동일 | Approved | 동일 환불의 저장된 멱등성 키로 취소 재시도. TX-C: Cancelled면 완료, Rejected면 환불 FAILED·결제 APPROVED, Unknown이면 CANCEL_UNKNOWN 유지/진입 |
| 동일 | InProgress / Unknown / NotFound / NotApproved | 취소 결과 미확정. 상태 유지 |
| 동일, 진행 중 환불 없음 | PG 호출 없음 | 상태 유지, 오류 로그 + `payment.reconcile.anomaly{reason=missing_refund}` |

### NotFound 최종 실패 기준

[토스페이먼츠 FAQ](https://docs.tosspayments.com/resources/faq)는 결제 요청 완료 후 10분 안에 승인해야 한다고 설명한다.
이 서비스는 그보다 긴 **승인 시작 기록 후 15분**을 기다리고, 그 시점의 PG 조회가 명시적 NotFound일 때만 미승인으로 닫는다.
이는 #46에서 채택한 최종 판정 정책이다. 10분 승인 제한으로부터 PG 조회의 영구 미존재 보장까지를 직접 증명하는 것은 아니며,
승인 처리 지연·조회 가시성에 대한 공급자 보장이 달라지면 이 정책도 재검토해야 한다.
통신 오류, InProgress, Unknown 또는 취소 경로의 NotFound에는 이 시간 기준을 적용하지 않는다.

### 설정과 후보 조회

`restless.payment.reconcile` 아래 설정이다. 테스트는 Gradle systemProperty로 enabled=false를 주고 `runOnce()`를 직접 실행한다. 재확인 작업을 직접 실행해 검증하는 PaymentReconciliationTest는 @SpringBootTest에도 enabled=false를 명시해 IntelliJ JUnit 직접 실행에서도 같은 조건을 보장한다.

| 설정 | 기본값 | 의미 |
|---|---|---|
| enabled | `${PAYMENT_RECONCILE_ENABLED:true}` | 자동 스케줄러 및 결제 scheduling config 활성화 |
| fixed-delay-ms | 5000 | 한 실행 완료 후 다음 실행까지 간격 |
| batch-size | 100 | 상태별 한 번의 후보 조회 상한 (합계 최대 5개 상태 × 100건) |
| processing-stale-after | 30s | PROCESSING의 `updated_at` 경과 기준. Toss read timeout 30초 고려 |
| unknown-retry-after | 10s | UNKNOWN 및 CANCEL_UNKNOWN의 `updated_at` 경과 기준 |
| cancel-stale-after | 30s | CANCEL_PENDING의 `updated_at` 경과 기준 |
| not-found-final-after | 15m | `approval_started_at` 기준 NotFound 최종 판정 대기 |

각 상태별로 오래된 행부터 ID 순서를 보조 정렬해 조회한다. PROCESSING/UNKNOWN/취소는 기존 `(status, updated_at)` 인덱스를,
READY 만료는 새 `(status, expires_at)` 인덱스를 쓴다. 미확정 조회 후 `updated_at`을 갱신해 최소 재조회 간격을 지킨다.
`unknown_since_at`은 최초 UNKNOWN 진입 때 한 번만 기록해 반복 조회와 서버 재시작에도 UNKNOWN 나이를 보존한다.
마이그레이션 이전 UNKNOWN은 기존 `updated_at`으로 보수적으로 복원하며 그 이전 최초 진입 시각은 복원할 수 없다.

별도 리스는 없다. 서버들이 동일 결제를 중복 조회할 수 있고 취소도 동일 멱등성 키로 중복 요청할 수 있다.
DB 결제 잠금과 상태 재확인으로 최종 Handler 반영은 한 번만 한다. 비용은 서버 수에 따른 PG 조회/멱등 취소 요청 증가다.
한 건의 예외는 로그와 `payment.reconcile.failure{stage}`에 기록하고 나머지 건은 계속 처리한다.
취소 준비 또는 결과 반영이 실패하거나 대기 환불 행이 없어 건너뛴 경우에도 별도 짧은 transaction에서
결제 상태를 다시 확인하고 `updated_at`만 기록한다. 결제와 환불 상태 및 Handler callback은 바꾸지 않는다.
이 기록으로 실패 건에 최소 재조회 간격을 적용하고 뒤의 취소 후보도 처리한다.
확인 시각 기록 자체가 실패하면 `payment.reconcile.failure{stage=record_check}`에만 집계하고 나머지 건을 계속 처리한다.
이미 상태가 바뀐 결제에는 확인 시각을 쓰지 않는다.

### 승인 결과 반영 실패와 복구 (#269, #270, #273)

PG는 승인했는데 승인 결과를 반영하는 트랜잭션(드롭 문서의 TX3, 코드의 공통 TX-B)이 끝나지 못하면 돈은 빠졌고 DB는 그 사실을 모른다.
원인은 반영 중 예외(정산 불일치, 커넥션 부족, 잠금 대기 초과)와 서버 종료다.
TX2가 PG 호출 전에 커밋한 승인 시작 기록이 있어서, 미완료 결제 재확인 작업이 이 결제를 찾아 PG에 조회하고 같은 반영 로직을 다시 실행한다.

반영이 롤백된 직후의 상태는 아래와 같다. 통합 테스트로 확인했다.

| 대상 | 상태 |
|---|---|
| 결제 | `PROCESSING` |
| 예약 | `CONFIRMING` |
| 주문 | `PAYMENT_CONFIRMING` |
| 재고 | 점유(`reserved`) 그대로. 부분 반영 없음 |
| 슬롯 | 그 예약이 계속 소유 |

- 만료 작업은 `RESERVED`만 처리하므로 이 예약을 풀지 않는다. 사용자의 취소는 `DROP_INVALID_STATE`로 거절된다. 복구되기 전에는 구매를 취소하거나 다시 결제할 수 없다.
- 원인이 사라지면 다음 재확인에서 결제 `APPROVED`, 예약 `CONFIRMED`, 주문 `PAID`로 확정된다. 같은 재확인을 반복해도 중복 반영은 없다.

**후보 막힘 방지 (#269).** 재확인 작업은 `updated_at`이 오래된 순서로 상태별 `batch-size`건만 읽는다.
반영이 롤백되면 같은 트랜잭션 안의 `updated_at` 갱신도 되돌아간다. 계속 실패하는 결제가 `batch-size`건 이상이면 같은 건이 앞자리를 차지해 뒤의 정상 결제가 처리되지 못했다.

- 승인 경로(`PROCESSING`, `UNKNOWN`): 실패하면 `PaymentTransactions.recordApprovalCheck`가 별도 짧은 트랜잭션에서 결제 행을 잠그고 상태를 다시 확인한 뒤 `updated_at`만 기록한다. 결제와 예약 상태, Handler 콜백은 바꾸지 않는다.
- 취소 경로: 위 설정과 후보 조회 절의 `recordCancelCheck`가 같은 일을 한다 (#275).
- 실패한 건은 `processing-stale-after`(30초)나 `unknown-retry-after`(10초)가 지난 뒤에 다시 후보가 되고, 그 사이 뒤의 건이 처리된다. 기록 자체가 실패하면 `payment.reconcile.failure{stage=record_check}`에만 집계한다.
- **아직 막힐 수 있는 경로:** 기한이 지난 `READY`를 닫는 작업은 `expires_at` 순서로 후보를 읽는다. 확인 시각을 기록해도 순서가 바뀌지 않아서, 닫기가 계속 실패하면 뒤의 `READY` 만료가 막힐 수 있다. #275에서 재현만 했고 고치지 않았다 ([열린 결정 사항](../product/open-questions.md)).

**영구 실패 (#273).** 정산 불일치처럼 원인이 계속되면 위 상태가 그대로 남고 자동으로 끝나지 않는다.
재시도 횟수 상한이나 시간 기준 종료가 없다. NotFound 15분 기준은 PG가 명시적 NotFound를 답한 경우에만 적용된다.
알 수 있는 신호와 한계는 아래 관측 절에 있다. 처리 방식은 사람이 정한다 ([열린 결정 사항](../product/open-questions.md)).

검증 테스트는 아래와 같다.

| 테스트 | 확인하는 것 |
|---|---|
| `DropApprovalRollbackRecoveryIntegrationTest` | 반영 롤백 뒤 상태 유지, 만료와 취소가 건드리지 않음, 복구 (#270) |
| `DropSettlementMismatchRecoveryIntegrationTest` | 정산 불일치로 영구 실패할 때의 동작 (#273) |
| `PaymentReconciliationTest` | 승인 경로의 후보 막힘 방지 (#269) |
| `PaymentCancelReconciliationStarvationTest` | 취소 경로의 후보 막힘 방지 (#275) |

### 관측과 운영 한계

- `payment.reconcile.processed{target=processing|unknown|ready_expired|cancel,result=...}`: 건별 처리 결과.
- `payment.reconcile.run`: 후보 조회부터 후속 취소까지 실행 시간 Timer.
- `payment.unknown.count`, `payment.unknown.oldest.age.seconds`: 마지막 실행 시 집계한 UNKNOWN 수와 최초 UNKNOWN 진입부터의 최대 나이. 나이는 현재 Clock으로 계산하며 음수는 0으로 제한한다.
- `payment.reconcile.cancel.retry`: 실제 취소 재시도 수 (태그 없음). 환불별로 시계열이 늘지 않게 ID는 태그 대신 로그(`paymentId`, `refundId`)로 남긴다.
- `payment.reconcile.anomaly{reason}`, `payment.amount.mismatch`: 운영 확인이 필요한 데이터/PG 불일치.
- 계속 실패하는 승인 반영은 `payment.reconcile.failure{stage=apply}`와 ERROR 로그(`paymentId`, 예외 종류)로만 알 수 있다. 값은 고유 결제 수가 아니라 실패 시도 수다.
- `payment.unknown.count`는 `UNKNOWN`만 센다. `PROCESSING`으로 오래 남은 결제는 세지 않는다.
- 재확인에 실패할 때마다 `updated_at`이 갱신되므로 `updated_at`으로는 오래 걸린 결제를 찾을 수 없다. 승인 시작 시각 `approval_started_at`으로 찾는다.
- 이 장애의 운영 절차와 알림 규칙은 아직 없다.

티켓팅의 [불명확 5분 운영 확인](../domains/ticketing/transactions.md#9-불명확-결과의-운영-확인-전환-decided-2026-11-12)을 위해
UNKNOWN 나이를 제공한다. **운영 확인 등록 여부 저장, 중복 없는 알림 및 실제 알림 채널은 이번 구현에 포함하지 않는다.**
운영 확인이 필요해도 결제와 자원을 시간만으로 해제하지 않으며 재확인을 계속한다.

### 드롭 복구 로그

- 입장 gate가 누락되면 복구 시도를 WARN `event=drop.queue.gate.repair_started`로 기록한다. 재시도 뒤에도 누락이면 ERROR `event=drop.queue.gate.repair_unresolved`를 남긴다. 같은 `variantId`의 판매 상태, 유효 입장 수와 대기 인원을 확인한다.
- 드롭 승인 결과가 처음 UNKNOWN으로 바뀌면 WARN `event=drop.payment.approval_transition`을 남긴다. UNKNOWN 해소와 오래된 PROCESSING 재확인 결과는 commit된 상태 변경을 INFO로 기록한다. `paymentId`, `from`, `to`로 조회한다. CANCEL_PENDING은 보상 취소 대기 상태다. 이후의 취소 결과는 같은 paymentId로 조회하며, PG 취소 거절은 ERROR `Payment cancellation rejected`에 기록된다.
- 최초 승인 반영 rollback은 `Payment result transaction rolled back`, 재확인 반영 실패는 `Payment reconciliation failed stage=apply`로 조회한다. 동일 상태 재조회에는 전이 로그가 없다. 만료 worker 실패는 `Drop expiry failed`와 `reservationId`로 추적한다.
- 로그 회귀 검증은 backend에서 `./gradlew test --tests '*DropQueueAdmissionJobTest' --tests '*DropReservationExpiryJobTest' --tests '*DropApprovalRollbackRecoveryIntegrationTest' --tests '*PaymentReconciliationTest'`로 실행한다.

## PG 설정

| 설정 | 기본값 | 내용 |
|---|---|---|
| `pg.provider` | 없으면 `toss`. dev 프로필은 `${PG_PROVIDER:fake}`, perf 프로필은 `fake` 고정 | `fake`면 실제 PG를 부르지 않는 Fake PG를 쓴다. 부하 테스트는 perf 프로필로 띄우고, 가짜 PG가 아니면 기동이 실패한다. Fake PG는 prod 프로필에서 만들어지지 않는다 |
| `toss.secret-key` (환경 변수 `TOSS_SECRET_KEY`) | 없음 | `toss`일 때 필수. 비어 있으면 기동이 실패한다 (모든 결제가 401로 UNKNOWN에 쌓이는 것을 막음). 서버에서만 읽는다 |
| `toss.base-url` | `https://api.tosspayments.com` | 결제 승인·조회·취소 호출 대상 |
| `toss.connect-timeout`, `toss.read-timeout` | 3초, 30초 | 읽기 타임아웃이면 결과를 UNKNOWN으로 두고 미완료 결제 재확인 작업이 확인한다 |
| `pg.fake.*` | perf: 승인 지연 `PG_FAKE_APPROVE_DELAY` 300ms, 비율 `PG_FAKE_REJECT_RATE`·`PG_FAKE_UNKNOWN_RATE`·`PG_FAKE_LOST_RESPONSE_RATE` 0 | Fake PG 응답 설정 (테스트·부하 테스트용). 300ms는 측정값이 아닌 가정이다 |

## 승인 결과 처리 지연의 운영 확인

2026-12-03 결정 및 구현. 공통 결제 DROP/TICKET/FAN_MEETING/CREDIT_CHARGE에 적용한다.

- PROCESSING은 `approval_started_at`, UNKNOWN은 `unknown_since_at`부터 5분 경과 시 등록한다. 승인 시작 시각 없는 PROCESSING은 데이터 이상으로 즉시 등록한다. `updated_at`은 조회 주기용이므로 기준 시각으로 쓰지 않는다.
- 기존 재확인 후보의 결과 반영 후 여전히 대기 중일 때 판정한다. 반영 트랜잭션 실패 시 기존 `recordApprovalCheck`에서 판정한다. 신규 스케줄러나 전체 결제 스캔은 없다. 후보 배치·PG 지연에 따라 실제 등록은 5분보다 늦을 수 있다.
- `operation_review_at`은 최초 등록, `operation_review_open_at`은 현재 미해결, `operation_review_resolved_at`은 승인 결과 처리 지연 해소 시각이다. 결제당 한 번만 등록한다.
- 등록은 결제 상태·좌석·재고·구매 제한 수량을 변경하지 않는다. UNKNOWN은 실패가 아니며 자동 재확인도 계속한다.
- 승인 또는 최종 미승인 결과 반영 커밋 시 해결한다. 보상 취소 대기로 넘어가도 승인 지연은 해결이다. **해결은 보상 취소·자원 정리를 포함한 전체 복구 완료가 아니다.** 보상 취소 지연·최종 거절·자원 불일치는 기존 취소 경로와 운영 절차에서 별도로 확인한다.
- 커밋 후 ERROR `event=payment.operation_review.registered paymentId=… status=… missingApprovalStartedAt=…`와 `payment.operation_review.registered{status}` 카운터를 남긴다. 승인 시작 시각 누락은 `payment.operation_review.anomaly{reason=missing_approval_started_at}`도 증가한다. 결제 ID를 메트릭 태그에 넣지 않는다.
- `payment.operation_review.open.count`는 인스턴스마다 기존 재확인 실행에서 최대 60초에 한 번 인덱스 기반 집계로 갱신한다. 인스턴스별 전체 DB 건수이므로 여러 인스턴스 값을 합산하지 않는다. 시작 시 첫 관측 전 값은 0이며, 집계 실패 시 이전 값을 유지하고 `payment.reconcile.failure{stage=operation_review_count}`와 로그를 남긴다. 재확인 작업이 꺼져 있거나 멈추면 값도 갱신되지 않는다.
- `GET /api/admin/payments/operation-reviews`로 미해결만 오래된 순 조회한다. 결제 ID로 기존 PG/서버 로그와 도메인 정보를 대조한다. 이 API는 복구·취소·강제 해결을 수행하지 않는다.
- 최초 등록 트랜잭션이 커밋되면 `PaymentOperationReviewRegisteredEvent`로 활성 ADMIN에게 기존 사이트 알림을 한 번 요청한다. 수신자 조회·알림 저장은 기존 전용 실행기에서 수행한다. 일반 고객·주최자·탈퇴 관리자는 받지 않는다. `PAYMENT_REVIEW:<paymentId>` 사건 키와 기존 UNIQUE(user_id,event_key)로 중복 저장을 방지한다.
- 알림 수신자가 0명이면 ERROR 로그와 `payment.operation_review.notification.failure{reason=no_admin}`을 남긴다. 큐 초과·수신자 조회·저장 실패는 기존 `notification.failure{stage=rejected|save}`와 로그로 관측하며 자동 재시도하지 않는다. 해결 알림도 없다. 커밋 후 저장 전 서버 종료 시 유실될 수 있으므로 사이트 알림은 전달을 보장하지 않는다.
- 운영 콘솔(`/admin`)의 마지막 항목인 **결제 운영 확인**(`/admin/payment-reviews`)에서 미해결 목록 API를 조회한다. 관리자만 접근하며 오래된 순 목록·페이지 이동·수동 새로고침을 제공한다. 알림함과 상단 알림 종의 운영 확인 알림은 읽음 처리와 함께 이 화면으로 이동한다. 읽음 처리 실패는 이동을 막지 않는다. 알림 이후 해결된 결제는 목록에서 제외되므로 빈 목록일 수 있다.
