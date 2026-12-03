package com.restless.common.validation;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

/** 대표 이미지 URL 규칙 (#796). 공연, 팬미팅, 경매가 같이 쓴다. */
class ImageUrlValidatorTest {

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"   ", "https://x/y.jpg", "https://cdn.example.com/posters/a.jpg?v=2",
            "HTTPS://cdn.example.com/a.jpg", "/posters/a.jpg", "/"})
    @DisplayName("null, 빈 문자열, https 주소, 루트 상대 경로는 받는다")
    void accepts(String value) {
        assertThat(ImageUrlValidator.isAllowed(value)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://cdn.example.com/a.jpg", "//evil.example.com/a.jpg", "javascript:alert(1)",
            "data:image/png;base64,AAAA", "posters/a.jpg", "https://", "https:///a.jpg", "/\\evil.example.com/a.jpg",
            "https://cdn.example.com/a b.jpg", "/posters/a.jpg\n", "https://user@evil.example.com/a.jpg",
            "ftp://cdn.example.com/a.jpg"})
    @DisplayName("http, 프로토콜 상대 주소, javascript:, data:, 상대 경로, 역슬래시, 공백, 사용자 정보는 거절한다")
    void rejects(String value) {
        assertThat(ImageUrlValidator.isAllowed(value)).isFalse();
    }

    @Test
    @DisplayName("500자까지 받고 501자는 거절한다")
    void lengthLimit() {
        String prefix = "https://cdn.example.com/";
        assertThat(ImageUrlValidator.isAllowed(prefix + "a".repeat(500 - prefix.length()))).isTrue();
        assertThat(ImageUrlValidator.isAllowed(prefix + "a".repeat(501 - prefix.length()))).isFalse();
        assertThat(ImageUrlValidator.isAllowed("/" + "a".repeat(500))).isFalse();
    }

    @Test
    @DisplayName("빈 문자열은 null로 바꾸고 그 밖의 값은 그대로 둔다")
    void normalize() {
        assertThat(ImageUrlValidator.normalize(null)).isNull();
        assertThat(ImageUrlValidator.normalize("")).isNull();
        assertThat(ImageUrlValidator.normalize("  ")).isNull();
        assertThat(ImageUrlValidator.normalize("/posters/a.jpg")).isEqualTo("/posters/a.jpg");
    }
}
