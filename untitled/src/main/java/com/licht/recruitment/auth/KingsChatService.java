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
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Server-side KingsChat OAuth client following the KingsChat Developer API:
 * 1) Exchange authorization code at POST /developer/api/oauth2/token
 * 2) Retrieve authenticated user profile at GET /developer/api/user/profile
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
        return fetchProfile(accessToken);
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

    private KingsChatProfile fetchProfile(String accessToken) {
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + "/developer/api/user/profile"))
                    .timeout(Duration.ofSeconds(12))
                    .header("Accept", "application/json")
                    .header("api-key", apiKey)
                    .header("Authorization", "Bearer " + accessToken)
                    .header("User-Agent", "licht-backend/1.0")
                    .GET()
                    .build();

            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                log.warn("KingsChat profile lookup failed with status {}", resp.statusCode());
                throw new KingsChatException(
                        HttpStatus.UNAUTHORIZED,
                        "Could not verify your KingsChat profile. Please try signing in again."
                );
            }

            JsonNode root = objectMapper.readTree(resp.body());
            JsonNode profile = root.hasNonNull("profile") ? root.path("profile") : root;
            String id = profile.path("id").asText("").trim();
            if (id.isEmpty()) {
                throw new KingsChatException(HttpStatus.BAD_GATEWAY, "KingsChat profile did not contain a user ID.");
            }

            return new KingsChatProfile(
                    id,
                    profile.path("name").asText("").trim(),
                    profile.path("username").asText("").trim(),
                    profile.path("email").asText("").trim(),
                    profile.path("phone_number").asText("").trim(),
                    profile.path("avatar").asText("").trim(),
                    profile.path("is_email_verified").asBoolean(false)
            );
        } catch (KingsChatException ex) {
            throw ex;
        } catch (Exception ex) {
            log.error("KingsChat profile fetch error: {}", ex.getMessage());
            throw new KingsChatException(HttpStatus.BAD_GATEWAY, "Unable to load your KingsChat profile right now.");
        }
    }
}
