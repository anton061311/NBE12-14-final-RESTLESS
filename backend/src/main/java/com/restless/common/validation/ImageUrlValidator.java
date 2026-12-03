package com.restless.common.validation;

import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;
import java.net.URI;
import java.net.URISyntaxException;

/** {@link ImageUrl} 규칙. 업로드 없이 URL 문자열만 저장하므로 화면이 그대로 img src에 써도 안전한 값만 받는다. */
public class ImageUrlValidator implements ConstraintValidator<ImageUrl, String> {

    public static final int MAX_LENGTH = 500;

    @Override
    public boolean isValid(String value, ConstraintValidatorContext context) {
        return isAllowed(value);
    }

    /** null과 빈 문자열은 이미지 없음이라 허용한다. */
    public static boolean isAllowed(String value) {
        if (value == null || value.isBlank()) {
            return true;
        }
        // 역슬래시는 브라우저가 /로 바꿔 /\host가 //host(다른 사이트)가 된다. 공백과 제어 문자도 받지 않는다.
        if (value.length() > MAX_LENGTH || value.chars().anyMatch(c -> c == '\\' || Character.isWhitespace(c)
                || Character.isISOControl(c))) {
            return false;
        }
        if (value.startsWith("/")) {
            return !value.startsWith("//") && parses(value);
        }
        if (!value.regionMatches(true, 0, "https://", 0, "https://".length())) {
            return false;
        }
        try {
            URI uri = new URI(value);
            return uri.getHost() != null && !uri.getHost().isEmpty() && uri.getRawUserInfo() == null;
        } catch (URISyntaxException e) {
            return false;
        }
    }

    /** 빈 문자열은 이미지 없음(null)으로 저장한다. 그 밖의 값은 그대로 둔다. */
    public static String normalize(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static boolean parses(String value) {
        try {
            new URI(value);
            return true;
        } catch (URISyntaxException e) {
            return false;
        }
    }
}
