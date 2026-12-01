package com.licht.recruitment.common;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * High-security JWT Service utilizing HMAC-SHA256 cryptographic signatures.
 * Supports token versioning (session invalidation on logout/password reset) and explicit token revocation.
 */
@Service
public class JwtService {

    private final String secretKey;
    private final long tokenValidityMs;
    private final Map<String, Long> revokedTokens = new ConcurrentHashMap<>();

    public JwtService(
            @Value("${app.security.jwt.secret:}") String secretKey,
            @Value("${app.security.jwt.expiration-ms:86400000}") long tokenValidityMs) { // 24 hours
        if (secretKey == null || secretKey.trim().length() < 32) {
            throw new IllegalStateException("JWT_SECRET environment variable must be set to at least 32 characters.");
        }
        this.secretKey = secretKey;
        this.tokenValidityMs = tokenValidityMs;
    }

    public static class TokenClaims {
        private final Long userId;
        private final String subject;
        private final String role;
        private final long expirationTime;
        private final int tokenVersion;
        private final String tokenId;

        public TokenClaims(Long userId, String subject, String role, long expirationTime, int tokenVersion, String tokenId) {
            this.userId = userId;
            this.subject = subject;
            this.role = role;
            this.expirationTime = expirationTime;
            this.tokenVersion = tokenVersion;
            this.tokenId = tokenId;
        }

        public Long getUserId() { return userId; }
        public String getSubject() { return subject; }
        public String getRole() { return role; }
        public long getExpirationTime() { return expirationTime; }
        public int getTokenVersion() { return tokenVersion; }
        public String getTokenId() { return tokenId; }
    }

    public String generateToken(String subject, String role, Long userId) {
        return generateToken(subject, role, userId, 0, tokenValidityMs);
    }

    public String generateToken(String subject, String role, Long userId, int tokenVersion) {
        return generateToken(subject, role, userId, tokenVersion, tokenValidityMs);
    }

    public String generateToken(String subject, String role, Long userId, long validityMs) {
        return generateToken(subject, role, userId, 0, validityMs);
    }

    public String generateToken(String subject, String role, Long userId, int tokenVersion, long validityMs) {
        long exp = System.currentTimeMillis() + validityMs;
        String jti = UUID.randomUUID().toString().replace("-", "");
        String safeSubject = subject != null ? subject.replace(":", "") : "";
        String payload = userId + ":" + safeSubject + ":" + role + ":" + exp + ":" + tokenVersion + ":" + jti;
        String encodedPayload = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(payload.getBytes(StandardCharsets.UTF_8));
        String signature = sign(encodedPayload);
        return "licht_v2_" + encodedPayload + "." + signature;
    }

    /**
     * Revokes a specific bearer token immediately until its expiration timestamp.
     */
    public void revokeToken(String rawAuthHeader) {
        TokenClaims claims = validateToken(rawAuthHeader);
        if (claims != null && claims.getTokenId() != null && !claims.getTokenId().isEmpty()) {
            revokedTokens.put(claims.getTokenId(), claims.getExpirationTime());
            if (revokedTokens.size() > 5000) {
                long now = System.currentTimeMillis();
                revokedTokens.entrySet().removeIf(e -> e.getValue() < now);
            }
        }
    }

    /**
     * Validates and parses the bearer token.
     * Returns TokenClaims if signature, expiry, and revocation status are valid; null otherwise.
     */
    public TokenClaims validateToken(String rawAuthHeader) {
        if (rawAuthHeader == null || rawAuthHeader.trim().isEmpty()) {
            return null;
        }

        String token = rawAuthHeader.trim();
        if (token.startsWith("Bearer ")) {
            token = token.substring(7).trim();
        }

        if (!token.startsWith("licht_v2_")) {
            return null;
        }

        String tokenBody = token.substring("licht_v2_".length());
        int dotIndex = tokenBody.lastIndexOf('.');
        if (dotIndex <= 0) {
            return null;
        }

        String encodedPayload = tokenBody.substring(0, dotIndex);
        String providedSignature = tokenBody.substring(dotIndex + 1);

        String expectedSignature = sign(encodedPayload);
        if (!MessageDigest.isEqual(
                expectedSignature.getBytes(StandardCharsets.UTF_8),
                providedSignature.getBytes(StandardCharsets.UTF_8))) {
            return null;
        }

        try {
            byte[] decoded = Base64.getUrlDecoder().decode(encodedPayload);
            String payload = new String(decoded, StandardCharsets.UTF_8);
            String[] parts = payload.split(":", 6);
            if (parts.length < 4) {
                return null;
            }

            Long userId = parts[0].isEmpty() ? null : Long.parseLong(parts[0]);
            String subject = parts[1];
            String role = parts[2];
            long exp = Long.parseLong(parts[3]);
            int tokenVersion = parts.length >= 5 && !parts[4].isEmpty() ? Integer.parseInt(parts[4]) : 0;
            String jti = parts.length >= 6 ? parts[5] : "";

            if (System.currentTimeMillis() > exp) {
                return null;
            }
            if (!jti.isEmpty()) {
                Long revokedExp = revokedTokens.get(jti);
                if (revokedExp != null && revokedExp >= System.currentTimeMillis()) {
                    return null;
                }
            }

            return new TokenClaims(userId, subject, role, exp, tokenVersion, jti);
        } catch (Exception e) {
            return null;
        }
    }

    private String sign(String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            SecretKeySpec secretKeySpec = new SecretKeySpec(
                    secretKey.getBytes(StandardCharsets.UTF_8), "HmacSHA256");
            mac.init(secretKeySpec);
            byte[] hmac = mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(hmac);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to calculate HMAC signature", e);
        }
    }
}
