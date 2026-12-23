package com.restless.auth.infrastructure;

import com.restless.auth.AgentDelegationId;
import com.restless.common.error.BusinessException;
import com.restless.common.error.ErrorCode;
import org.springframework.core.MethodParameter;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;

/** {@link AgentDelegationId} 파라미터를 채운다. 역할이 AGENT인데 위임 ID가 없으면 회원으로 취급하지 않고 401이다. */
class AgentDelegationArgumentResolver implements HandlerMethodArgumentResolver {

    @Override
    public boolean supportsParameter(MethodParameter parameter) {
        return parameter.hasParameterAnnotation(AgentDelegationId.class)
                && Long.class.equals(parameter.getParameterType());
    }

    @Override
    public Long resolveArgument(MethodParameter parameter, ModelAndViewContainer mavContainer,
                                NativeWebRequest webRequest, WebDataBinderFactory binderFactory) {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !(authentication.getPrincipal() instanceof Jwt jwt)
                || !JwtTokenProvider.AGENT_ROLE.equals(jwt.getClaimAsString(JwtTokenProvider.ROLE_CLAIM))) {
            return null;
        }
        if (jwt.getClaim(JwtTokenProvider.DELEGATION_CLAIM) instanceof Number id) return id.longValue();
        throw new BusinessException(ErrorCode.UNAUTHORIZED);
    }
}
