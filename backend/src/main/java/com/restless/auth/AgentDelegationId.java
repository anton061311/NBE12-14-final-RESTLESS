package com.restless.auth;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** 에이전트 토큰이면 위임 ID, 회원 본인의 토큰이면 null을 컨트롤러 파라미터로 받는다. */
@Target(ElementType.PARAMETER)
@Retention(RetentionPolicy.RUNTIME)
public @interface AgentDelegationId {
}
