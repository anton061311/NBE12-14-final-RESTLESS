package com.restless.notification.application;

import java.util.Objects;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 같은 회원의 추월 저장과 읽음 변경이 보조 UNIQUE 인덱스에서 교착하지 않게 직렬화한다. */
@Component
public class NotificationUserLock {
    private final JdbcTemplate jdbc;

    public NotificationUserLock(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void acquire(Long userId) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("알림 회원 잠금은 트랜잭션 안에서만 사용할 수 있습니다.");
        }
        String name = "notification:user:" + userId;
        Integer acquired = jdbc.queryForObject("SELECT GET_LOCK(?, 10)", Integer.class, name);
        if (!Objects.equals(acquired, 1)) {
            throw new IllegalStateException("알림 회원 잠금을 얻지 못했습니다.");
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                jdbc.queryForObject("SELECT RELEASE_LOCK(?)", Integer.class, name);
            }
        });
    }
}
