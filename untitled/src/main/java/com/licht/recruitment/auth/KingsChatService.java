package com.licht.recruitment.auth;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Server-side KingsChat OAuth client supporting both:
 * 1) Authorization code flow (accounts.kingschat.online Form POST / Redirect -> POST /developer/api/oauth2/token)
 * 2) Direct accessToken flow (kingschat-web-sdk popup -> GET /api/profile or /developer/api/user/profile)
 */
@Service
public class KingsChatService {

    private static final Logger log = LoggerFactory.getLogger(KingsChatService.class);

    public record KingsChatProfile(
            String id,
            String name,
            String username,
            String email,
            String phoneNumber,
            String avatar,
            boolean emailVerified
    ) {}

    public static class KingsChatException extends RuntimeException {
        private final HttpStatus status;

        public KingsChatException(HttpStatus status, String message) {
            super(message);
            this.status = status;
        }

        public HttpStatus getStatus() {
            return status;
        }
    }

    private final ObjectMapper objectMapper;
    private final String baseUrl;
    private final String clientId;
    private final String apiKey;
    private final HttpClient httpClient;

    public KingsChatService(
            ObjectMapper objectMapper,
            @Value("${app.kingschat.base-url:https://connect.kingsch.at}") String baseUrl,
            @Value("${app.kingschat.client-id:3c807cd0-2ea4-46f2-968c-5f6e111a00a5}") String clientId,
            @Value("${app.kingschat.api-key:}") String apiKey) {
        this.objectMapper = objectMapper;
        this.baseUrl = baseUrl != null ? baseUrl.replaceAll("/+$", "") : "https://connect.kingsch.at";
        this.clientId = clientId != null ? clientId.trim() : "";
        this.apiKey = apiKey != null ? apiKey.trim() : "";
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    public boolean isConfigured() {
        return !clientId.isEmpty() && !apiKey.isEmpty();
    }

    /**
     * Exchanges the single-use authorization code received from KingsChat and fetches the user's profile.
     */
    public KingsChatProfile authenticateWithCode(String code) {
        if (!isConfigured()) {
            throw new KingsChatException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "KingsChat sign-in is not configured yet on the server."
            );
        }
        if (code == null || code.trim().isEmpty()) {
            throw new KingsChatException(HttpStatus.BAD_REQUEST, "Authorization code is missing.");
        }

        String accessToken = exchangeCode(code.trim());
        return fetchProfileWithFallbacks(accessToken);
    }

    /**
     * Verifies an accessToken obtained via kingschat-web-sdk directly with KingsChat APIs.
     */
    public KingsChatProfile authenticateWithAccessToken(String accessToken) {
        if (accessToken == null || accessToken.trim().isEmpty()) {
            throw new KingsChatException(HttpStatus.BAD_REQUEST, "KingsChat access token is missing.");
        }
        return fetchProfileWithFallbacks(accessToken.trim());
    }

    /**
     * Exchanges a KingsChat refresh token for a fresh access token.
     */
    public String refreshAccessToken(String refreshToken) {
        if (refreshToken == null || refreshToken.trim().isEmpty()) {
            throw new KingsChatException(HttpStatus.BAD_REQUEST, "KingsChat refresh token is missing.");
        }
        try {
            Map<String, String> payload = new LinkedHashMap<>();
            payload.put("grant_type", "refresh_token");
            payload.put("client_id", clientId);
            payload.put("refresh_token", refreshToken.trim());

            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + "/oauth2/token"))
                    .timeout(Duration.ofSeconds(12))
                    .header("Accept", "application/json")
                    .header("Content-Type", "application/json")
                    .header("User-Agent", "licht-backend/1.0")
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(payload)))
                    .build();

            HttpResponse<String> resp = sendWithRetry(req, "refresh_token");
            if (resp.statusCode() >= 500) {
                throw new KingsChatException(HttpStatus.BAD_GATEWAY, "KingsChat authentication server is temporarily unavailable.");
            }
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                log.warn("KingsChat refresh_token rejected: status={}, body={}", resp.statusCode(), sanitizeBody(resp.body()));
                throw new KingsChatException(HttpStatus.UNAUTHORIZED, "KingsChat session expired. Please sign in again.");
            }
            JsonNode root = objectMapper.readTree(resp.body());
            String accessToken = root.path("access_token").asText("").trim();
            if (accessToken.isEmpty()) {
                throw new KingsChatException(HttpStatus.BAD_GATEWAY, "Invalid token refresh response from KingsChat.");
            }
            return accessToken;
        } catch (KingsChatException ex) {
            throw ex;
        } catch (Exception ex) {
            log.error("KingsChat refresh_token error: {}", ex.getMessage());
            throw new KingsChatException(HttpStatus.BAD_GATEWAY, "Unable to reach KingsChat right now. Please try again.");
        }
    }

    private String exchangeCode(String code) {
        try {
            Map<String, String> payload = new LinkedHashMap<>();
            payload.put("grant_type", "code");
            payload.put("client_id", clientId);
            payload.put("code", code);

            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + "/developer/api/oauth2/token"))
                    .timeout(Duration.ofSeconds(12))
                    .header("Accept", "application/json")
                    .header("Content-Type", "application/json")
                    .header("User-Agent", "licht-backend/1.0")
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(payload)));
            if (!apiKey.isEmpty()) {
                reqBuilder.header("api-key", apiKey);
            }

            HttpResponse<String> resp = sendWithRetry(reqBuilder.build(), "oauth2_token_exchange");
            if (resp.statusCode() >= 500) {
                log.error("KingsChat token exchange upstream 5xx: status={}, body={}", resp.statusCode(), sanitizeBody(resp.body()));
                throw new KingsChatException(
                        HttpStatus.BAD_GATEWAY,
                        "KingsChat authentication service returned an upstream error. Please try again."
                );
            }
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                log.warn("KingsChat token exchange rejected: status={}, body={}", resp.statusCode(), sanitizeBody(resp.body()));
                throw new KingsChatException(
                        HttpStatus.UNAUTHORIZED,
                        "KingsChat verification failed or expired. Please try signing in again."
                );
            }

            JsonNode root = objectMapper.readTree(resp.body());
            String accessToken = root.path("access_token").asText("").trim();
            if (accessToken.isEmpty()) {
                throw new KingsChatException(HttpStatus.BAD_GATEWAY, "Invalid token response from KingsChat.");
            }
            return accessToken;
        } catch (KingsChatException ex) {
            throw ex;
        } catch (Exception ex) {
            log.error("KingsChat token exchange error: {}", ex.getMessage());
            throw new KingsChatException(HttpStatus.BAD_GATEWAY, "Unable to reach KingsChat right now. Please try again.");
        }
    }

    private KingsChatProfile fetchProfileWithFallbacks(String accessToken) {
        KingsChatProfile resolved = null;
        boolean sawUpstream5xx = false;
        // 1. Try modern Developer API (/developer/api/user/profile) when api-key is configured
        if (!apiKey.isEmpty()) {
            ProfileLookupResult devRes = tryFetchProfile(baseUrl + "/developer/api/user/profile", accessToken, true, true);
            resolved = devRes.profile();
            sawUpstream5xx |= devRes.upstream5xx();
        }
        // 2. Try Connect API (/api/profile) with x-api-key, then Bearer-only fallback (matching kingschat-web-sdk)
        if (resolved == null && !apiKey.isEmpty()) {
            ProfileLookupResult kcKeyRes = tryFetchProfile(baseUrl + "/api/profile", accessToken, false, true);
            resolved = kcKeyRes.profile();
            sawUpstream5xx |= kcKeyRes.upstream5xx();
        }
        if (resolved == null) {
            ProfileLookupResult bearerRes = tryFetchProfile(baseUrl + "/api/profile", accessToken, false, false);
            resolved = bearerRes.profile();
            sawUpstream5xx |= bearerRes.upstream5xx();
        }
        if (resolved != null) {
            return enrichFromVerifiedJwt(resolved, accessToken);
        }
        if (sawUpstream5xx) {
            throw new KingsChatException(
                    HttpStatus.BAD_GATEWAY,
                    "KingsChat profile service is temporarily unavailable. Please try again shortly."
            );
        }
        throw new KingsChatException(
                HttpStatus.UNAUTHORIZED,
                "Could not verify your KingsChat profile. Please try signing in again."
        );
    }

    private record ProfileLookupResult(KingsChatProfile profile, boolean upstream5xx) {}

    private ProfileLookupResult tryFetchProfile(String url, String accessToken, boolean useDeveloperHeader, boolean includeApiKey) {
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(12))
                    .header("Accept", "application/json")
                    .header("Authorization", "Bearer " + accessToken)
                    .header("User-Agent", "licht-backend/1.0")
                    .GET();
            if (includeApiKey && !apiKey.isEmpty()) {
                builder.header(useDeveloperHeader ? "api-key" : "x-api-key", apiKey);
            }

            HttpResponse<String> resp = sendWithRetry(builder.build(), "profile_lookup");
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                log.warn("KingsChat profile lookup rejected: endpoint={}, status={}, body={}",
                        URI.create(url).getPath(), resp.statusCode(), sanitizeBody(resp.body()));
                return new ProfileLookupResult(null, resp.statusCode() >= 500);
            }

            JsonNode root = objectMapper.readTree(resp.body());
            return new ProfileLookupResult(parseProfileJson(root), false);
        } catch (Exception ex) {
            log.warn("KingsChat profile fetch error at {}: {}", URI.create(url).getPath(), ex.getMessage());
            return new ProfileLookupResult(null, true);
        }
    }

    /**
     * Parses both outer `profile` (which carries email & phone_number in KingsChat's /api/profile)
     * and nested `profile.user` (which carries user_id, name, username & avatar).
     */
    public KingsChatProfile parseProfileJson(JsonNode root) {
        if (root == null || root.isMissingNode() || root.isNull()) {
            return null;
        }
        JsonNode profileNode = root.hasNonNull("profile") ? root.path("profile") : root;
        JsonNode userNode = (profileNode.hasNonNull("user") && profileNode.path("user").isObject())
                ? profileNode.path("user")
                : profileNode;

        String id = firstText(userNode, "id", "sub", "user_id");
        if (id.isEmpty()) {
            id = firstText(profileNode, "id", "sub", "user_id");
        }
        if (id.isEmpty()) {
            id = firstText(userNode, "username");
        }
        if (id.isEmpty()) {
            id = firstText(profileNode, "username");
        }
        if (id.isEmpty()) {
            return null;
        }

        String name = firstText(userNode, "name");
        if (name.isEmpty()) {
            name = firstText(profileNode, "name");
        }
        if (name.isEmpty()) {
            String first = firstText(userNode, "first_name", "firstName");
            if (first.isEmpty()) first = firstText(profileNode, "first_name", "firstName");
            String last = firstText(userNode, "last_name", "lastName");
            if (last.isEmpty()) last = firstText(profileNode, "last_name", "lastName");
            name = (first + " " + last).trim();
        }

        String email = "";
        boolean emailVerified = profileNode.path("is_email_verified").asBoolean(
                userNode.path("is_email_verified").asBoolean(false));
        JsonNode emailNode = profileNode.hasNonNull("email") ? profileNode.path("email") : userNode.path("email");
        if (emailNode.isTextual()) {
            email = emailNode.asText("").trim();
        } else if (emailNode.isObject()) {
            email = firstText(emailNode, "address", "email");
            if (emailNode.has("verified")) {
                emailVerified = emailNode.path("verified").asBoolean(emailVerified);
            }
        }
        if ("null".equalsIgnoreCase(email)) {
            email = "";
        }
        if (!email.isEmpty() && !profileNode.has("is_email_verified") && !userNode.has("is_email_verified") && !emailNode.has("verified")) {
            emailVerified = true;
        }

        String username = firstText(userNode, "username");
        if (username.isEmpty()) username = firstText(profileNode, "username");
        String phoneNumber = firstText(profileNode, "phone_number", "phone");
        if (phoneNumber.isEmpty()) phoneNumber = firstText(userNode, "phone_number", "phone");
        String avatar = firstText(userNode, "avatar", "avatar_url");
        if (avatar.isEmpty()) avatar = firstText(profileNode, "avatar", "avatar_url");

        return new KingsChatProfile(id, name, username, email, phoneNumber, avatar, emailVerified);
    }

    private HttpResponse<String> sendWithRetry(HttpRequest req, String operation) throws IOException, InterruptedException {
        IOException lastIo = null;
        for (int attempt = 1; attempt <= 2; attempt++) {
            try {
                HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
                if (resp.statusCode() >= 500 && attempt == 1) {
                    log.warn("KingsChat {} transient upstream 5xx (status={}); retrying once", operation, resp.statusCode());
                    Thread.sleep(250);
                    continue;
                }
                return resp;
            } catch (IOException ex) {
                lastIo = ex;
                log.warn("KingsChat {} network/timeout on attempt {}: {}", operation, attempt, ex.getMessage());
                if (attempt == 1) {
                    Thread.sleep(250);
                }
            }
        }
        throw lastIo != null ? lastIo : new IOException("KingsChat request failed after retry");
    }

    private static String sanitizeBody(String body) {
        if (body == null || body.isBlank()) return "<empty>";
        String singleLine = body.replaceAll("[\\r\\n]+", " ").trim();
        return singleLine.length() > 240 ? singleLine.substring(0, 240) + "..." : singleLine;
    }

    private KingsChatProfile enrichFromVerifiedJwt(KingsChatProfile profile, String accessToken) {
        if (accessToken == null || !accessToken.contains(".")) {
            return profile;
        }
        try {
            String[] parts = accessToken.split("\\.");
            if (parts.length < 2) {
                return profile;
            }
            byte[] decoded = Base64.getUrlDecoder().decode(parts[1]);
            JsonNode claims = objectMapper.readTree(new String(decoded, StandardCharsets.UTF_8));

            String name = profile.name();
            if (name.isEmpty()) {
                name = firstText(claims, "name");
                if (name.isEmpty()) {
                    String first = firstText(claims, "first_name", "firstName");
                    String last = firstText(claims, "last_name", "lastName");
                    name = (first + " " + last).trim();
                }
            }
            String username = !profile.username().isEmpty() ? profile.username() : firstText(claims, "username");
            String phone = !profile.phoneNumber().isEmpty() ? profile.phoneNumber() : firstText(claims, "phone_number", "phone");
            return new KingsChatProfile(
                    profile.id(),
                    name,
                    username,
                    profile.email(),
                    phone,
                    profile.avatar(),
                    profile.emailVerified()
            );
        } catch (Exception ignored) {
            return profile;
        }
    }

    private static String firstText(JsonNode node, String... keys) {
        if (node == null || node.isMissingNode() || node.isNull()) return "";
        for (String key : keys) {
            JsonNode child = node.path(key);
            if (child.isTextual()) {
                String val = child.asText("").trim();
                if (!val.isEmpty() && !"null".equalsIgnoreCase(val)) return val;
            }
        }
        return "";
    }
}
