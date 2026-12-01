package com.restless.notification;

import com.restless.TestcontainersConfiguration;
import com.restless.auction.AuctionFixtures;
import com.restless.auth.infrastructure.JwtTokenProvider;
import java.time.Duration;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(properties = {"spring.docker.compose.enabled=false", "restless.auction.scheduler.enabled=false",
        "spring.datasource.hikari.maximum-pool-size=2"})
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
abstract class NotificationTestSupport {
    @Autowired protected MockMvc mockMvc;
    @Autowired protected JdbcTemplate jdbc;
    @Autowired protected JwtTokenProvider tokens;
    protected AuctionFixtures fixtures;

    @BeforeEach
    void setUpFixtures() {
        fixtures = new AuctionFixtures(jdbc);
    }

    protected Long user() {
        return fixtures.user("USER");
    }

    protected String bearer(Long userId) {
        return "Bearer " + tokens.issue(userId, "USER").value();
    }

    protected void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(8).toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) return;
            Thread.sleep(20);
        }
        org.assertj.core.api.Assertions.assertThat(condition.getAsBoolean()).isTrue();
    }

    protected int notificationCount(Long userId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM notifications WHERE user_id=?", Integer.class, userId);
    }
}
