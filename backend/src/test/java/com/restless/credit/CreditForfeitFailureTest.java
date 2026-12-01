package com.restless.credit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.jayway.jsonpath.JsonPath;
import com.restless.credit.domain.CreditTransactionType;
import com.restless.credit.infrastructure.CreditTransactionRepository;
import jakarta.servlet.http.Cookie;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MvcResult;

/** FORFEIT 원장 실패가 실제 탈퇴와 Refresh Token 폐기를 모두 되돌리는지 확인한다. */
class CreditForfeitFailureTest extends CreditChargeTestSupport {
    private static final String PASSWORD = "password1234";
    @MockitoSpyBean CreditTransactionRepository transactions;

    @AfterEach
    void resetSpy() {
        reset(transactions);
    }

    @Test
    void 소멸_원장_저장이_실패하면_탈퇴_지갑과_Refresh_Token_폐기가_모두_롤백된다() throws Exception {
        String email = "forfeit-" + UUID.randomUUID() + "@example.com";
        mockMvc.perform(post("/api/auth/signup").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + email + "\",\"password\":\"" + PASSWORD + "\",\"nickname\":\"테스트\"}"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isCreated());
        MvcResult login = mockMvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + email + "\",\"password\":\"" + PASSWORD + "\"}"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
                .andReturn();
        Long user = jdbc.queryForObject("SELECT id FROM users WHERE email=?", Long.class, email);
        String accessToken = JsonPath.read(login.getResponse().getContentAsString(), "$.accessToken");
        Cookie refreshToken = login.getResponse().getCookie("refresh_token");
        assertThat(refreshToken).isNotNull();
        f.credit(user, 20_000);
        doThrow(new IllegalStateException("simulated forfeit ledger failure"))
                .when(transactions).save(argThat(t -> t != null && t.getTransactionType() == CreditTransactionType.FORFEIT));

        mockMvc.perform(post("/api/me/withdraw").header(HttpHeaders.AUTHORIZATION, "Bearer " + accessToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"password\":\"" + PASSWORD + "\",\"paidOrderNoticeAgreed\":true}"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isInternalServerError());

        assertThat(jdbc.queryForObject("SELECT status FROM users WHERE id=?", String.class, user)).isEqualTo("ACTIVE");
        assertThat(balance(user)).isEqualTo(20_000);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM refresh_tokens t JOIN users u ON u.id=t.user_id "
                + "WHERE u.id=? AND t.revoked_at IS NULL", Integer.class, user)).isEqualTo(1);
        f.assertInvariants();
    }
}
