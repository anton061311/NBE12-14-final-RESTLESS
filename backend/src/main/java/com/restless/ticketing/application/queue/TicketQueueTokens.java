package com.restless.ticketing.application.queue;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.Optional;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * 대기표와 입장권을 HMAC-SHA256으로 서명하고 확인한다 (ADR-0010 Q2, Q4).
 *
 * <p>형식은 {@code base64url(내용).base64url(서명)}이다. 확인은 서명과 형식만 본다. 사용자·회차 일치와 만료는 부르는 쪽이 본다.
 * 서버가 몇 대든 같은 키면 저장소 없이 확인할 수 있다.
 */
public final class TicketQueueTokens {
    private static final String ALGORITHM = "HmacSHA256";
    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder DECODER = Base64.getUrlDecoder();

    /** 대기표. lineAtEntry와 enteredAtMs로 지금 입장 번호를 저장소 없이 계산한다({@link AdmissionLine}). */
    public record WaitingTicket(long userId, long performanceId, long number, long lineAtEntry, long enteredAtMs) {
    }

    /** 입장권. 좌석 조회·선점에서 확인한다. */
    public record Pass(long userId, long performanceId, long expiresAtMs) {
    }

    private final ThreadLocal<Mac> macs;

    public TicketQueueTokens(String signingKey) {
        if (signingKey == null || signingKey.getBytes(StandardCharsets.UTF_8).length < 32) {
            throw new IllegalStateException("restless.ticketing.queue.signing-key must be at least 32 bytes");
        }
        SecretKeySpec key = new SecretKeySpec(signingKey.getBytes(StandardCharsets.UTF_8), ALGORITHM);
        this.macs = ThreadLocal.withInitial(() -> {
            try {
                Mac mac = Mac.getInstance(ALGORITHM);
                mac.init(key);
                return mac;
            } catch (GeneralSecurityException e) {
                throw new IllegalStateException(e);
            }
        });
    }

    public String sign(WaitingTicket t) {
        return sign("T|" + t.userId() + "|" + t.performanceId() + "|" + t.number() + "|" + t.lineAtEntry() + "|" + t.enteredAtMs());
    }

    public String sign(Pass p) {
        return sign("P|" + p.userId() + "|" + p.performanceId() + "|" + p.expiresAtMs());
    }

    public Optional<WaitingTicket> readTicket(String token) {
        return verified(token).filter(f -> f.length == 6 && f[0].equals("T"))
                .flatMap(f -> parse(() -> new WaitingTicket(Long.parseLong(f[1]), Long.parseLong(f[2]),
                        Long.parseLong(f[3]), Long.parseLong(f[4]), Long.parseLong(f[5]))));
    }

    public Optional<Pass> readPass(String token) {
        return verified(token).filter(f -> f.length == 4 && f[0].equals("P"))
                .flatMap(f -> parse(() -> new Pass(Long.parseLong(f[1]), Long.parseLong(f[2]), Long.parseLong(f[3]))));
    }

    private String sign(String payload) {
        byte[] body = payload.getBytes(StandardCharsets.UTF_8);
        return ENCODER.encodeToString(body) + "." + ENCODER.encodeToString(macs.get().doFinal(body));
    }

    private Optional<String[]> verified(String token) {
        if (token == null || token.length() > 512) return Optional.empty();
        int dot = token.indexOf('.');
        if (dot <= 0 || dot != token.lastIndexOf('.')) return Optional.empty();
        try {
            byte[] body = DECODER.decode(token.substring(0, dot));
            byte[] signature = DECODER.decode(token.substring(dot + 1));
            if (!MessageDigest.isEqual(macs.get().doFinal(body), signature)) return Optional.empty();
            return Optional.of(new String(body, StandardCharsets.UTF_8).split("\\|", -1));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    private static <T> Optional<T> parse(java.util.function.Supplier<T> parser) {
        try {
            return Optional.of(parser.get());
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
    }
}
