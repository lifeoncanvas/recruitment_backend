package com.licht.recruitment.auth;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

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

    private String exchangeCode(String code) {
        try {
            Map<String, String> payload = new LinkedHashMap<>();
            payload.put("grant_type", "code");
            payload.put("client_id", clientId);
            payload.put("code", code);

            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + "/developer/api/oauth2/token"))
                    .timeout(Duration.ofSeconds(12))
                    .header("Accept", "application/json")
                    .header("Content-Type", "application/json")
                    .header("User-Agent", "licht-backend/1.0")
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(payload)))
                    .build();

            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                log.warn("KingsChat token exchange rejected with status {}", resp.statusCode());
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
        // 1. Try modern Developer API (/developer/api/user/profile) when api-key is configured
        if (!apiKey.isEmpty()) {
            resolved = tryFetchProfile(baseUrl + "/developer/api/user/profile", accessToken, true, true);
        }
        // 2. Try Connect API (/api/profile) with x-api-key, then Bearer-only fallback (matching kingschat-web-sdk)
        if (resolved == null && !apiKey.isEmpty()) {
            resolved = tryFetchProfile(baseUrl + "/api/profile", accessToken, false, true);
        }
        if (resolved == null) {
            resolved = tryFetchProfile(baseUrl + "/api/profile", accessToken, false, false);
        }
        if (resolved != null) {
            return enrichFromVerifiedJwt(resolved, accessToken);
        }
        throw new KingsChatException(
                HttpStatus.UNAUTHORIZED,
                "Could not verify your KingsChat profile. Please try signing in again."
        );
    }

    private KingsChatProfile tryFetchProfile(String url, String accessToken, boolean useDeveloperHeader, boolean includeApiKey) {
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

            HttpResponse<String> resp = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                log.warn("KingsChat profile lookup at {} returned status {}", url, resp.statusCode());
                return null;
            }

            JsonNode root = objectMapper.readTree(resp.body());
            JsonNode profile = root.hasNonNull("profile") ? root.path("profile") : root;
            if (profile.hasNonNull("user") && profile.path("user").isObject()) {
                profile = profile.path("user");
            }

            String id = firstText(profile, "id", "sub", "user_id");
            if (id.isEmpty()) {
                id = firstText(profile, "username");
            }
            if (id.isEmpty()) {
                return null;
            }

            String name = firstText(profile, "name");
            if (name.isEmpty()) {
                String first = firstText(profile, "first_name", "firstName");
                String last = firstText(profile, "last_name", "lastName");
                name = (first + " " + last).trim();
            }

            String email = "";
            boolean emailVerified = profile.path("is_email_verified").asBoolean(false);
            JsonNode emailNode = profile.path("email");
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
            // /api/profile returns verified user account emails from KingsChat
            if (!email.isEmpty() && !profile.has("is_email_verified") && !emailNode.has("verified")) {
                emailVerified = true;
            }

            return new KingsChatProfile(
                    id,
                    name,
                    firstText(profile, "username"),
                    email,
                    firstText(profile, "phone_number", "phone"),
                    firstText(profile, "avatar", "avatar_url"),
                    emailVerified
            );
        } catch (Exception ex) {
            log.warn("KingsChat profile fetch error at {}: {}", url, ex.getMessage());
            return null;
        }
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
