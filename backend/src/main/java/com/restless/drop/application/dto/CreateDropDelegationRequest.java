package com.restless.drop.application.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;

/** maxPriceAmount는 회원이 화면에서 본 가격이다. 점유할 때 이보다 비싸면 거절한다. */
public record CreateDropDelegationRequest(
        @NotNull @Positive Long dropId,
        @NotNull @Positive Long variantId,
        @NotBlank @Size(max = 50) String agentName,
        @NotNull @PositiveOrZero Long maxPriceAmount,
        @NotBlank @Size(max = 50) String recipient,
        @NotBlank @Size(max = 20) String phone,
        @NotBlank @Size(max = 255) String address) {
}
