package com.restless.common.validation;

import jakarta.validation.Constraint;
import jakarta.validation.Payload;
import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 선택 입력인 대표 이미지 URL. null과 빈 문자열은 이미지 없음으로 통과한다.
 * 값이 있으면 500자 이하이고 {@code https://} 주소이거나 {@code /}로 시작하는 경로여야 한다 ({@code //}는 안 된다).
 * 빈 문자열을 null로 바꾸는 것은 {@link ImageUrlValidator#normalize(String)}가 한다.
 */
@Documented
@Constraint(validatedBy = ImageUrlValidator.class)
@Target({ElementType.FIELD, ElementType.PARAMETER, ElementType.RECORD_COMPONENT})
@Retention(RetentionPolicy.RUNTIME)
public @interface ImageUrl {

    String message() default "이미지 URL은 500자 이하의 https:// 주소이거나 /로 시작하는 경로여야 합니다.";

    Class<?>[] groups() default {};

    Class<? extends Payload>[] payload() default {};
}
