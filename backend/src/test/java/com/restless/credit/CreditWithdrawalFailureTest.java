package com.restless.credit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.restless.credit.domain.CreditTransactionType;
import com.restless.credit.infrastructure.CreditTransactionRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MvcResult;

/** 원장 저장 실패가 모의 출금 행과 지갑 차감까지 되돌리는지 확인한다. */
class CreditWithdrawalFailureTest extends CreditChargeTestSupport {
    @MockitoSpyBean CreditTransactionRepository transactions;

    @AfterEach
    void resetSpy() {
        reset(transactions);
    }

    @Test
    void 출금_원장_저장이_실패하면_출금과_잔액_변경도_롤백된다() throws Exception {
        Long user = f.user("ORGANIZER");
        f.credit(user, 10_000);
        doThrow(new IllegalStateException("simulated ledger failure"))
                .when(transactions).save(argThat(entry -> entry != null
                        && entry.getTransactionType() == CreditTransactionType.WITHDRAW));

        MvcResult result = mockMvc.perform(post("/api/me/credit-withdrawals")
                        .header(HttpHeaders.AUTHORIZATION,
                                "Bearer " + tokenProvider.issue(user, "ORGANIZER").value())
                        .header("Idempotency-Key", "ledger-failure")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":5000}"))
                .andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(500);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM credit_withdrawals WHERE user_id = ?", Integer.class, user))
                .isZero();
        assertThat(balance(user)).isEqualTo(10_000);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM credit_transactions WHERE transaction_type = 'WITHDRAW'", Integer.class))
                .isZero();
        f.assertInvariants();
    }
}
