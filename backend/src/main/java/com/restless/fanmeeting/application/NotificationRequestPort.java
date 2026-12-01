package com.restless.fanmeeting.application;

import java.util.List;

/** 당첨·승격 알림 요청. 트랜잭션이 커밋된 뒤에만 부른다. */
public interface NotificationRequestPort {

    void request(List<NotificationRequest> requests);
}
