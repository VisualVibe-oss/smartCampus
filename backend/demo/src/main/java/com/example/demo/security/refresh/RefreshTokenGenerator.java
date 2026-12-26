package com.example.demo.security.refresh;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import org.springframework.stereotype.Component;

/**
 * Générateur cryptographique de Refresh Tokens opaques (>= 256 bits d'entropie via {@link SecureRandom})
 * et calcul exclusif de leur empreinte SHA-256 hexadécimale minuscule (SC-187).
 */
@Component
public class RefreshTokenGenerator {

    public static final int ENTROPY_BYTES = 32; // 256 bits
    public static final String TOKEN_PREFIX = "rt_";

    private final SecureRandom secureRandom = new SecureRandom();

    public GeneratedRefreshToken generate() {
        byte[] randomBytes = new byte[ENTROPY_BYTES];
        secureRandom.nextBytes(randomBytes);

        String encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(randomBytes);
        String rawToken = TOKEN_PREFIX + encoded;
        String tokenHash = hash(rawToken);
        return new GeneratedRefreshToken(rawToken, tokenHash);
    }

    public String hash(String rawToken) {
        if (rawToken == null || rawToken.isBlank()) {
            throw new IllegalArgumentException("rawToken is required");
        }
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hashBytes = digest.digest(rawToken.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hashBytes);
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("Algorithme SHA-256 indisponible.", exception);
        }
    }
}
