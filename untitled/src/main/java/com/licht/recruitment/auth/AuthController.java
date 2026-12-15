package com.licht.recruitment.auth;

import com.licht.recruitment.common.ApiResponse;
import com.licht.recruitment.common.EmailService;
import com.licht.recruitment.common.JwtService;
import com.licht.recruitment.common.PasswordUtil;
import com.licht.recruitment.candidate.Candidate;
import com.licht.recruitment.candidate.CandidateRepository;
import com.licht.recruitment.employer.Employer;
import com.licht.recruitment.employer.EmployerRepository;
import jakarta.annotation.PostConstruct;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.util.*;

@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private static final String EMAIL_PATTERN = "^[A-Za-z0-9+_.-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}$";
    private static final int OTP_EXPIRY_MINUTES = 10;
    private static final int OTP_RESEND_COOLDOWN_SECONDS = 60;
    private static final int OTP_MAX_ATTEMPTS = 5;
    private static final SecureRandom RANDOM = new SecureRandom();

    @Autowired
    private com.fasterxml.jackson.databind.ObjectMapper objectMapper;

    @Autowired
    private CandidateRepository candidateRepository;

    @Autowired
    private EmployerRepository employerRepository;

    @Autowired
    private OtpTokenRepository otpTokenRepository;

    @Autowired
    private EmailService emailService;

    @Autowired
    private JwtService jwtService;

    @Autowired
    private PasswordUtil passwordUtil;

    @Autowired
    private KingsChatService kingsChatService;

    @Value("${app.frontend-url:https://www.lichtrecruitmentservices.com}")
    private String frontendUrl;

    @Value("${app.security.admin.email:admin@lichtrecruitmentservices.com}")
    private String configuredAdminEmail;

    @Value("${app.security.admin.password:}")
    private String configuredAdminPassword;

    @Value("${app.security.require-signup-otp:true}")
    private boolean requireSignupOtp;

    @PostConstruct
    void requireAdminPassword() {
        if (configuredAdminPassword == null || configuredAdminPassword.length() < 12) {
            throw new IllegalStateException("ADMIN_PASSWORD environment variable must be set to at least 12 characters.");
        }
    }

    private static String normalizePurpose(String rawPurpose) {
        if (rawPurpose == null) return "FORGOT_PASSWORD";
        String upper = rawPurpose.trim().toUpperCase().replace("-", "_");
        if ("SIGNUP".equals(upper)) return "SIGNUP";
        if ("FORGOT_PASSWORD".equals(upper)) return "FORGOT_PASSWORD";
        return null;
    }

    private static String hashOtp(String email, String purpose, String otp) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest((email + "|" + purpose + "|" + otp).getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(digest);
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    // 0a. Send 6-Digit OTP via info@lichtrecruitmentservices.com
    @PostMapping("/otp/send")
    @Transactional
    public ResponseEntity<?> sendOtp(@RequestBody Map<String, String> payload) {
        String rawEmail = payload != null ? payload.get("email") : null;
        String purpose = normalizePurpose(payload != null ? payload.get("purpose") : null);

        if (rawEmail == null || !rawEmail.trim().toLowerCase().matches(EMAIL_PATTERN)) {
            return ResponseEntity.badRequest().body(ApiResponse.error("Please provide a valid email address."));
        }
        if (purpose == null) {
            return ResponseEntity.badRequest().body(ApiResponse.error("Invalid OTP purpose."));
        }

        String cleanEmail = rawEmail.trim().toLowerCase();

        if ("SIGNUP".equals(purpose) && candidateRepository.existsByEmail(cleanEmail)) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(ApiResponse.error("An account with this email address is already registered."));
        }

        // Enforce 60-second resend cooldown per (email, purpose)
        Optional<OtpToken> activeOpt = otpTokenRepository.findTopByEmailAndPurposeAndUsedFalseOrderByCreatedAtDesc(cleanEmail, purpose);
        if (activeOpt.isPresent()) {
            OtpToken existing = activeOpt.get();
            if (existing.getLastSentAt().plusSeconds(OTP_RESEND_COOLDOWN_SECONDS).isAfter(LocalDateTime.now())) {
                return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                        .body(ApiResponse.error("Please wait 60 seconds before requesting another verification code."));
            }
        }

        if (!emailService.isSmtpConfigured()) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(ApiResponse.error("Email verification service is currently unavailable. Please contact info@lichtrecruitmentservices.com."));
        }

        // For forgot-password, avoid user-enumeration by returning generic 200 if email does not exist
        if ("FORGOT_PASSWORD".equals(purpose)) {
            boolean accountExists = candidateRepository.existsByEmail(cleanEmail) || employerRepository.existsByEmail(cleanEmail);
            if (!accountExists) {
                return ResponseEntity.ok(ApiResponse.success(
                        "If an account exists for this email, a 6-digit verification code has been dispatched from info@lichtrecruitmentservices.com.",
                        null));
            }
        }

        // Invalidate any prior unused OTP tokens for this email & purpose
        List<OtpToken> previous = otpTokenRepository.findByEmailAndPurposeAndUsedFalse(cleanEmail, purpose);
        for (OtpToken old : previous) {
            old.setUsed(true);
        }
        if (!previous.isEmpty()) {
            otpTokenRepository.saveAll(previous);
        }

        String otp = String.format("%06d", RANDOM.nextInt(1_000_000));
        OtpToken token = new OtpToken();
        token.setEmail(cleanEmail);
        token.setPurpose(purpose);
        token.setOtpHash(hashOtp(cleanEmail, purpose, otp));
        token.setExpiresAt(LocalDateTime.now().plusMinutes(OTP_EXPIRY_MINUTES));
        token.setLastSentAt(LocalDateTime.now());
        otpTokenRepository.save(token);

        try {
            emailService.sendOtpEmail(cleanEmail, otp, purpose);
        } catch (IllegalStateException ex) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(ApiResponse.error(ex.getMessage()));
        }

        return ResponseEntity.ok(ApiResponse.success(
                "A 6-digit verification code has been dispatched from info@lichtrecruitmentservices.com to " + cleanEmail + ".",
                null));
    }

    // 0b. Verify 6-Digit OTP Code
    @PostMapping("/otp/verify")
    @Transactional
    public ResponseEntity<?> verifyOtp(@RequestBody Map<String, String> payload) {
        String rawEmail = payload != null ? payload.get("email") : null;
        String rawOtp = payload != null ? payload.get("otp") : null;
        String purpose = normalizePurpose(payload != null ? payload.get("purpose") : null);

        if (rawEmail == null || !rawEmail.trim().toLowerCase().matches(EMAIL_PATTERN)) {
            return ResponseEntity.badRequest().body(ApiResponse.error("Valid email address is required."));
        }
        if (purpose == null) {
            return ResponseEntity.badRequest().body(ApiResponse.error("Invalid OTP purpose."));
        }
        if (rawOtp == null || !rawOtp.trim().matches("^\\d{6}$")) {
            return ResponseEntity.badRequest().body(ApiResponse.error("Please enter a valid 6-digit OTP code."));
        }

        String cleanEmail = rawEmail.trim().toLowerCase();
        String cleanOtp = rawOtp.trim();

        Optional<OtpToken> tokenOpt = otpTokenRepository.findTopByEmailAndPurposeAndUsedFalseOrderByCreatedAtDesc(cleanEmail, purpose);
        if (tokenOpt.isEmpty()) {
            return ResponseEntity.badRequest().body(ApiResponse.error("Invalid or expired OTP verification code."));
        }

        OtpToken token = tokenOpt.get();
        if (token.getExpiresAt().isBefore(LocalDateTime.now())) {
            token.setUsed(true);
            otpTokenRepository.save(token);
            return ResponseEntity.badRequest().body(ApiResponse.error("This OTP code has expired. Please request a new code."));
        }

        if (token.getAttempts() >= OTP_MAX_ATTEMPTS) {
            token.setUsed(true);
            otpTokenRepository.save(token);
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .body(ApiResponse.error("Too many failed verification attempts. Please request a new OTP code."));
        }

        String candidateHash = hashOtp(cleanEmail, purpose, cleanOtp);
        boolean matches = MessageDigest.isEqual(
                token.getOtpHash().getBytes(StandardCharsets.UTF_8),
                candidateHash.getBytes(StandardCharsets.UTF_8));

        if (!matches) {
            token.setAttempts(token.getAttempts() + 1);
            if (token.getAttempts() >= OTP_MAX_ATTEMPTS) {
                token.setUsed(true);
            }
            otpTokenRepository.save(token);
            return ResponseEntity.badRequest().body(ApiResponse.error("Invalid or expired OTP verification code."));
        }

        token.setVerified(true);
        otpTokenRepository.save(token);

        return ResponseEntity.ok(ApiResponse.success("OTP verified successfully.", null));
    }

    // 0c. Reset Password with Verified OTP (Candidates & Employers)
    @PostMapping("/password/reset")
    @Transactional
    public ResponseEntity<?> resetPassword(@RequestBody Map<String, String> payload) {
        String rawEmail = payload != null ? payload.get("email") : null;
        String rawOtp = payload != null ? payload.get("otp") : null;
        String newPassword = payload != null ? payload.get("newPassword") : null;

        if (rawEmail == null || !rawEmail.trim().toLowerCase().matches(EMAIL_PATTERN)) {
            return ResponseEntity.badRequest().body(ApiResponse.error("Valid email address is required."));
        }
        if (rawOtp == null || !rawOtp.trim().matches("^\\d{6}$")) {
            return ResponseEntity.badRequest().body(ApiResponse.error("Valid 6-digit OTP code is required."));
        }
        String passwordError = passwordUtil.validateStrength(newPassword);
        if (passwordError != null) {
            return ResponseEntity.badRequest().body(ApiResponse.error(passwordError));
        }

        String cleanEmail = rawEmail.trim().toLowerCase();
        String cleanOtp = rawOtp.trim();

        Optional<OtpToken> tokenOpt = otpTokenRepository.findTopByEmailAndPurposeAndUsedFalseOrderByCreatedAtDesc(cleanEmail, "FORGOT_PASSWORD");
        if (tokenOpt.isEmpty()) {
            return ResponseEntity.badRequest().body(ApiResponse.error("Invalid or expired OTP verification code."));
        }

        OtpToken token = tokenOpt.get();
        if (token.getExpiresAt().isBefore(LocalDateTime.now())) {
            token.setUsed(true);
            otpTokenRepository.save(token);
            return ResponseEntity.badRequest().body(ApiResponse.error("This OTP code has expired. Please request a new code."));
        }
        if (token.getAttempts() >= OTP_MAX_ATTEMPTS) {
            token.setUsed(true);
            otpTokenRepository.save(token);
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .body(ApiResponse.error("Too many failed attempts. Please request a new OTP code."));
        }

        String candidateHash = hashOtp(cleanEmail, "FORGOT_PASSWORD", cleanOtp);
        boolean matches = MessageDigest.isEqual(
                token.getOtpHash().getBytes(StandardCharsets.UTF_8),
                candidateHash.getBytes(StandardCharsets.UTF_8));

        if (!matches) {
            token.setAttempts(token.getAttempts() + 1);
            if (token.getAttempts() >= OTP_MAX_ATTEMPTS) {
                token.setUsed(true);
            }
            otpTokenRepository.save(token);
            return ResponseEntity.badRequest().body(ApiResponse.error("Invalid or expired OTP verification code."));
        }

        // Single-use invalidation: OTP cannot be reused after password reset
        token.setVerified(true);
        token.setUsed(true);
        otpTokenRepository.save(token);

        String hashed = passwordUtil.hashPassword(newPassword);
        boolean updated = false;

        Optional<Candidate> candOpt = candidateRepository.findByEmail(cleanEmail);
        if (candOpt.isPresent()) {
            Candidate c = candOpt.get();
            c.setPassword(hashed);
            c.setTokenVersion(c.getTokenVersion() + 1); // Invalidate existing JWTs
            candidateRepository.save(c);
            updated = true;
        }

        Optional<Employer> empOpt = employerRepository.findByEmail(cleanEmail);
        if (empOpt.isPresent()) {
            Employer e = empOpt.get();
            e.setPassword(hashed);
            e.setTokenVersion(e.getTokenVersion() + 1); // Invalidate existing JWTs
            employerRepository.save(e);
            updated = true;
        }

        if (!updated) {
            return ResponseEntity.badRequest().body(ApiResponse.error("Invalid or expired OTP verification code."));
        }

        emailService.sendPasswordResetConfirmationEmail(cleanEmail);
        return ResponseEntity.ok(ApiResponse.success("Your password has been successfully reset. You may now sign in.", null));
    }

    // 1. Candidate Registration with Verification & Validation
    @PostMapping("/candidate/register")
    @Transactional
    public ResponseEntity<?> registerCandidate(@RequestBody CandidateRegisterRequest request) {
        if (request.getEmail() == null || request.getEmail().trim().isEmpty()) {
            return ResponseEntity.badRequest().body(ApiResponse.error("Email address is required."));
        }
        String cleanEmail = request.getEmail().trim().toLowerCase();
        if (!cleanEmail.matches(EMAIL_PATTERN)) {
            return ResponseEntity.badRequest().body(ApiResponse.error("Please provide a valid email format."));
        }
        if (request.getFullName() == null || request.getFullName().trim().isEmpty()) {
            return ResponseEntity.badRequest().body(ApiResponse.error("Full name is required."));
        }
        String passwordError = passwordUtil.validateStrength(request.getPassword());
        if (passwordError != null) {
            return ResponseEntity.badRequest().body(ApiResponse.error(passwordError));
        }
        if (candidateRepository.existsByEmail(cleanEmail)) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(ApiResponse.error("An account with this email address is already registered."));
        }

        // Enforce verified signup OTP when SMTP is configured and signup OTP enforcement is enabled
        Optional<OtpToken> otpOpt = otpTokenRepository.findTopByEmailAndPurposeAndUsedFalseOrderByCreatedAtDesc(cleanEmail, "SIGNUP");
        if (requireSignupOtp && emailService.isSmtpConfigured()) {
            if (otpOpt.isEmpty() || !otpOpt.get().isVerified() || otpOpt.get().getExpiresAt().plusMinutes(20).isBefore(LocalDateTime.now())) {
                return ResponseEntity.badRequest()
                        .body(ApiResponse.error("Please verify your email address with the 6-digit OTP sent from info@lichtrecruitmentservices.com."));
            }
        }
        if (otpOpt.isPresent() && otpOpt.get().isVerified()) {
            OtpToken usedOtp = otpOpt.get();
            usedOtp.setUsed(true);
            otpTokenRepository.save(usedOtp);
        }

        Candidate candidate = new Candidate();
        candidate.setFullName(request.getFullName().trim());
        candidate.setEmail(cleanEmail);
        candidate.setPassword(passwordUtil.hashPassword(request.getPassword()));
        candidate.setPhone(request.getPhone());
        candidate.setLocation(request.getLocation());
        candidate.setPostcode(request.getPostcode());
        candidate.setHeadline(request.getHeadline());
        candidate.setExperienceLevel(request.getExperienceLevel());
        candidate.setTargetSector(request.getTargetSector());
        candidate.setAvailability(request.getAvailability());
        candidate.setDbsStatus(request.getDbsStatus());
        candidate.setBio(request.getBio());
        candidate.setSkills(request.getSkills() != null ? new ArrayList<>(request.getSkills()) : new ArrayList<>());
        candidate.setCertifications(request.getCertifications() != null ? new ArrayList<>(request.getCertifications()) : new ArrayList<>());

        Candidate saved = candidateRepository.save(candidate);
        emailService.sendCandidateWelcomeEmail(saved);

        String token = jwtService.generateToken(saved.getEmail(), "CANDIDATE", saved.getId(), saved.getTokenVersion());

        Map<String, Object> data = new HashMap<>();
        data.put("token", token);
        data.put("user", saved);

        return ResponseEntity.status(HttpStatus.CREATED)
                .body(ApiResponse.success("Account created successfully", data));
    }

    // 2. Candidate Login with Credential Verification
    @PostMapping("/candidate/login")
    public ResponseEntity<?> loginCandidate(@Valid @RequestBody LoginRequest request) {
        String cleanEmail = request.getEmail().trim().toLowerCase();
        Optional<Candidate> candidateOpt = candidateRepository.findByEmail(cleanEmail);

        if (candidateOpt.isEmpty()) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(ApiResponse.error("Invalid email or password."));
        }

        Candidate candidate = candidateOpt.get();
        if (!passwordUtil.verifyPassword(request.getPassword(), candidate.getPassword())) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(ApiResponse.error("Invalid email or password."));
        }

        if (candidate.getPassword() != null && !candidate.getPassword().startsWith("pbkdf2$")) {
            candidate.setPassword(passwordUtil.hashPassword(request.getPassword()));
            candidateRepository.save(candidate);
        }

        String token = jwtService.generateToken(candidate.getEmail(), "CANDIDATE", candidate.getId(), candidate.getTokenVersion());

        Map<String, Object> data = new HashMap<>();
        data.put("token", token);
        data.put("user", candidate);

        return ResponseEntity.ok(ApiResponse.success("Login successful. Welcome back!", data));
    }

    // 3. Candidate Logout (Invalidates active JWTs)
    @PostMapping("/candidate/logout")
    @Transactional
    public ResponseEntity<?> logoutCandidate(@RequestHeader(value = "Authorization", required = false) String authHeader) {
        JwtService.TokenClaims claims = jwtService.validateToken(authHeader);
        if (claims != null && "CANDIDATE".equalsIgnoreCase(claims.getRole())) {
            jwtService.revokeToken(authHeader);
            if (claims.getUserId() != null) {
                candidateRepository.findById(claims.getUserId()).ifPresent(c -> {
                    c.setTokenVersion(c.getTokenVersion() + 1);
                    candidateRepository.save(c);
                });
            }
        }
        return ResponseEntity.ok(ApiResponse.success("Logged out successfully.", null));
    }

    // 4. Admin Login with Configured Secrets & Signed Tokens
    @PostMapping("/admin/login")
    public ResponseEntity<?> loginAdmin(@Valid @RequestBody LoginRequest request) {
        String cleanEmail = request.getEmail().trim().toLowerCase();

        boolean emailMatch = configuredAdminEmail != null && configuredAdminEmail.trim().equalsIgnoreCase(cleanEmail);
        boolean passwordMatch = MessageDigest.isEqual(
                configuredAdminPassword.getBytes(StandardCharsets.UTF_8),
                request.getPassword().getBytes(StandardCharsets.UTF_8));

        if (emailMatch && passwordMatch) {
            String token = jwtService.generateToken(configuredAdminEmail, "ADMIN", 0L, 0);

            Map<String, Object> data = new HashMap<>();
            data.put("token", token);
            data.put("email", configuredAdminEmail);
            data.put("role", "SUPER_ADMIN");

            return ResponseEntity.ok(ApiResponse.success("Admin authorized successfully.", data));
        }

        return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                .body(ApiResponse.error("Invalid administrator credentials. Access restricted."));
    }

    // 5. Admin Logout (Revokes active Admin JWT)
    @PostMapping("/admin/logout")
    public ResponseEntity<?> logoutAdmin(@RequestHeader(value = "Authorization", required = false) String authHeader) {
        JwtService.TokenClaims claims = jwtService.validateToken(authHeader);
        if (claims != null && "ADMIN".equalsIgnoreCase(claims.getRole())) {
            jwtService.revokeToken(authHeader);
        }
        return ResponseEntity.ok(ApiResponse.success("Admin logged out successfully.", null));
    }

    // 6. KingsChat OAuth Form POST Callback (supported when Redirect URL points to Nginx -> backend or backend directly)
    @PostMapping("/kingschat/callback")
    public ResponseEntity<?> handleKingsChatFormPostCallback(
            @RequestParam(required = false) Map<String, String> formParams,
            HttpServletRequest servletRequest) {
        String code = formParams != null ? formParams.get("code") : null;
        String token = formParams != null ? formParams.getOrDefault("token", formParams.get("accessToken")) : null;
        String origin = formParams != null ? formParams.get("origin") : null;

        String contentType = servletRequest.getContentType();
        if (contentType != null && contentType.toLowerCase(Locale.ROOT).contains("application/json")) {
            try {
                byte[] bodyBytes = servletRequest.getInputStream().readAllBytes();
                if (bodyBytes.length > 0) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> bodyParams = objectMapper.readValue(bodyBytes, Map.class);
                    if (bodyParams != null) {
                        if (code == null && bodyParams.get("code") != null) code = String.valueOf(bodyParams.get("code"));
                        if (token == null && bodyParams.get("accessToken") != null) token = String.valueOf(bodyParams.get("accessToken"));
                        if (token == null && bodyParams.get("token") != null) token = String.valueOf(bodyParams.get("token"));
                        if (origin == null && bodyParams.get("origin") != null) origin = String.valueOf(bodyParams.get("origin"));
                    }
                }
            } catch (Exception ignored) {
                // Fall back to form/query params
            }
        }
        return buildKingsChatCallbackResponse(code, token, origin);
    }

    private ResponseEntity<?> buildKingsChatCallbackResponse(String code, String token, String origin) {
        if ("kingschat-redirect-url-test".equalsIgnoreCase(origin)) {
            return ResponseEntity.ok(Map.of(
                    "status", "success",
                    "origin", origin,
                    "message", "KingsChat Redirect URL verified successfully."
            ));
        }
        String base = (frontendUrl != null ? frontendUrl : "https://www.lichtrecruitmentservices.com").replaceAll("/+$", "");
        String safeOrigin = URLEncoder.encode(origin != null ? origin : "", StandardCharsets.UTF_8);
        String fragment;
        if (code != null && !code.trim().isEmpty()) {
            fragment = "#code=" + URLEncoder.encode(code.trim(), StandardCharsets.UTF_8) + "&origin=" + safeOrigin;
        } else if (token != null && !token.trim().isEmpty()) {
            fragment = "#token=" + URLEncoder.encode(token.trim(), StandardCharsets.UTF_8) + "&origin=" + safeOrigin;
        } else {
            fragment = "#error=missing_code&origin=" + safeOrigin;
        }
        URI target = URI.create(base + "/kingschat/callback" + fragment);
        HttpHeaders headers = new HttpHeaders();
        headers.setLocation(target);
        return ResponseEntity.status(HttpStatus.SEE_OTHER).headers(headers).build();
    }

    // 7. Authenticate / Register via KingsChat Authorization Code or SDK Access Token
    @PostMapping({ "/kingschat/login", "/kingchat", "/kingschat" })
    @Transactional
    public ResponseEntity<?> loginWithKingsChat(@RequestBody Map<String, Object> payload) {
        String code = payload != null && payload.get("code") != null ? String.valueOf(payload.get("code")).trim() : null;
        String accessToken = null;
        if (payload != null) {
            Object rawTok = payload.get("accessToken") != null ? payload.get("accessToken")
                    : (payload.get("token") != null ? payload.get("token") : payload.get("access_token"));
            if (rawTok != null) accessToken = String.valueOf(rawTok).trim();
        }
        String requestedRole = payload != null && payload.get("role") != null ? String.valueOf(payload.get("role")) : null;
        String targetRole = "employer".equalsIgnoreCase(requestedRole) ? "employer" : "candidate";

        try {
            KingsChatService.KingsChatProfile kc = (accessToken != null && !accessToken.isEmpty())
                    ? kingsChatService.authenticateWithAccessToken(accessToken)
                    : kingsChatService.authenticateWithCode(code);

            // Enrich display-only name/username/phone from client SDK payload if KingsChat omitted them (never trust unverified email)
            if (payload != null) {
                String pFirst = payload.get("firstName") != null ? String.valueOf(payload.get("firstName")).trim() : "";
                String pLast = payload.get("lastName") != null ? String.valueOf(payload.get("lastName")).trim() : "";
                if ("null".equalsIgnoreCase(pFirst)) pFirst = "";
                if ("null".equalsIgnoreCase(pLast)) pLast = "";
                String pName = (pFirst + " " + pLast).trim();
                String pUser = payload.get("username") != null ? String.valueOf(payload.get("username")).trim() : "";
                String pPhone = payload.get("phone") != null ? String.valueOf(payload.get("phone")).trim() : "";
                if ("null".equalsIgnoreCase(pUser)) pUser = "";
                if ("null".equalsIgnoreCase(pPhone)) pPhone = "";
                kc = new KingsChatService.KingsChatProfile(
                        kc.id(),
                        (kc.name() != null && !kc.name().isBlank()) ? kc.name() : pName,
                        (kc.username() != null && !kc.username().isBlank()) ? kc.username() : pUser,
                        kc.email(),
                        (kc.phoneNumber() != null && !kc.phoneNumber().isBlank()) ? kc.phoneNumber() : pPhone,
                        kc.avatar(),
                        kc.emailVerified()
                );
            }

            if ("employer".equals(targetRole)) {
                return completeEmployerKingsChatLogin(kc);
            }
            return completeCandidateKingsChatLogin(kc);
        } catch (KingsChatService.KingsChatException ex) {
            return ResponseEntity.status(ex.getStatus()).body(ApiResponse.error(ex.getMessage()));
        }
    }

    // 8. Complete Candidate KingsChat Login when KingsChat account had no email attached
    @PostMapping("/kingschat/complete")
    @Transactional
    public ResponseEntity<?> completeKingsChatRegistration(@RequestBody Map<String, String> payload) {
        String setupToken = payload != null ? payload.get("setupToken") : null;
        String rawEmail = payload != null ? payload.get("email") : null;
        String rawName = payload != null ? payload.get("fullName") : null;
        String rawPhone = payload != null ? payload.get("phone") : null;

        JwtService.TokenClaims claims = jwtService.validateToken(setupToken);
        if (claims == null || !"KINGSCHAT_SETUP".equals(claims.getRole())) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(ApiResponse.error("KingsChat verification session expired. Please sign in with KingsChat again."));
        }
        String kcId = claims.getSubject() != null ? claims.getSubject().trim() : "";
        if (kcId.isEmpty()) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(ApiResponse.error("Invalid KingsChat session."));
        }
        if (rawEmail == null || !rawEmail.trim().toLowerCase().matches(EMAIL_PATTERN)) {
            return ResponseEntity.badRequest().body(ApiResponse.error("Please provide a valid email address."));
        }

        String cleanEmail = rawEmail.trim().toLowerCase();
        Optional<Candidate> byKc = candidateRepository.findByKingschatId(kcId);
        if (byKc.isPresent()) {
            Candidate existing = byKc.get();
            String token = jwtService.generateToken(existing.getEmail(), "CANDIDATE", existing.getId(), existing.getTokenVersion());
            Map<String, Object> data = new HashMap<>();
            data.put("token", token);
            data.put("user", existing);
            data.put("role", "candidate");
            jwtService.revokeToken(setupToken);
            return ResponseEntity.ok(ApiResponse.success("Signed in with KingsChat.", data));
        }

        // Security: never link an unverified manual email into a pre-existing account
        if (candidateRepository.existsByEmail(cleanEmail)) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(ApiResponse.error("An account with this email already exists. Please sign in with your password or reset it first."));
        }

        Candidate created = new Candidate();
        created.setKingschatId(kcId);
        created.setEmail(cleanEmail);
        created.setFullName((rawName != null && !rawName.trim().isEmpty()) ? rawName.trim() : "LICHT Candidate");
        created.setPhone(rawPhone != null && !rawPhone.trim().isEmpty() ? rawPhone.trim() : null);
        created.setPassword(passwordUtil.hashPassword(UUID.randomUUID().toString() + UUID.randomUUID()));
        created.setTargetSector("Care homes");
        Candidate saved = candidateRepository.save(created);
        emailService.sendCandidateWelcomeEmail(saved);

        jwtService.revokeToken(setupToken);
        String token = jwtService.generateToken(saved.getEmail(), "CANDIDATE", saved.getId(), saved.getTokenVersion());
        Map<String, Object> data = new HashMap<>();
        data.put("token", token);
        data.put("user", saved);
        data.put("role", "candidate");
        data.put("isNewUser", true);
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(ApiResponse.success("Candidate profile created via KingsChat.", data));
    }

    private ResponseEntity<?> completeCandidateKingsChatLogin(KingsChatService.KingsChatProfile kc) {
        Optional<Candidate> candidateOpt = candidateRepository.findByKingschatId(kc.id());
        String cleanEmail = kc.email() != null ? kc.email().trim().toLowerCase() : "";

        // Only auto-link by email when KingsChat marks the email as verified
        if (candidateOpt.isEmpty() && !cleanEmail.isEmpty() && kc.emailVerified()) {
            candidateOpt = candidateRepository.findByEmail(cleanEmail);
        }

        if (candidateOpt.isPresent()) {
            Candidate candidate = candidateOpt.get();
            if (candidate.getKingschatId() == null || candidate.getKingschatId().isEmpty()) {
                candidate.setKingschatId(kc.id());
                candidate = candidateRepository.save(candidate);
            }
            String token = jwtService.generateToken(candidate.getEmail(), "CANDIDATE", candidate.getId(), candidate.getTokenVersion());
            Map<String, Object> data = new HashMap<>();
            data.put("token", token);
            data.put("user", candidate);
            data.put("role", "candidate");
            return ResponseEntity.ok(ApiResponse.success("Signed in with KingsChat.", data));
        }

        if (cleanEmail.isEmpty() || !cleanEmail.matches(EMAIL_PATTERN)) {
            String kcName = kc.name() != null ? kc.name().trim() : "";
            String kcUsername = kc.username() != null ? kc.username().trim() : "";
            String kcPhone = kc.phoneNumber() != null ? kc.phoneNumber().trim() : "";

            String setupToken = jwtService.generateToken(kc.id(), "KINGSCHAT_SETUP", 0L, 0, 10 * 60 * 1000L);
            Map<String, Object> data = new HashMap<>();
            data.put("needsEmail", true);
            data.put("setupToken", setupToken);
            data.put("role", "candidate");
            data.put("name", !kcName.isEmpty() ? kcName : kcUsername);
            data.put("username", kcUsername);
            data.put("phone", kcPhone);
            return ResponseEntity.ok(ApiResponse.success("Please provide an email address to complete your profile.", data));
        }

        if (candidateRepository.existsByEmail(cleanEmail)) {
            // Email existed without verified KingsChat match
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(ApiResponse.error("An account with this email already exists. Please sign in with your password first."));
        }

        Candidate created = new Candidate();
        created.setKingschatId(kc.id());
        created.setEmail(cleanEmail);
        String kcName = kc.name() != null ? kc.name().trim() : "";
        String kcUsername = kc.username() != null ? kc.username().trim() : "";
        String kcPhone = kc.phoneNumber() != null ? kc.phoneNumber().trim() : "";
        String displayName = !kcName.isEmpty() ? kcName : (!kcUsername.isEmpty() ? kcUsername : "LICHT Candidate");
        created.setFullName(displayName);
        if (!kcPhone.isEmpty()) {
            created.setPhone(kcPhone);
        }
        created.setPassword(passwordUtil.hashPassword(UUID.randomUUID().toString() + UUID.randomUUID()));
        created.setTargetSector("Care homes");
        Candidate saved = candidateRepository.save(created);
        emailService.sendCandidateWelcomeEmail(saved);

        String token = jwtService.generateToken(saved.getEmail(), "CANDIDATE", saved.getId(), saved.getTokenVersion());
        Map<String, Object> data = new HashMap<>();
        data.put("token", token);
        data.put("user", saved);
        data.put("role", "candidate");
        data.put("isNewUser", true);
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(ApiResponse.success("Account created via KingsChat.", data));
    }

    private ResponseEntity<?> completeEmployerKingsChatLogin(KingsChatService.KingsChatProfile kc) {
        Optional<Employer> empOpt = employerRepository.findByKingschatId(kc.id());
        String cleanEmail = kc.email() != null ? kc.email().trim().toLowerCase() : "";
        if (empOpt.isEmpty() && !cleanEmail.isEmpty() && kc.emailVerified()) {
            empOpt = employerRepository.findByEmail(cleanEmail);
        }

        if (empOpt.isEmpty()) {
            Map<String, Object> details = new HashMap<>();
            details.put("needsRegistration", true);
            details.put("redirectPath", "/employer/register");
            details.put("prefillEmail", cleanEmail);
            String empKcName = kc.name() != null ? kc.name().trim() : "";
            String empKcUser = kc.username() != null ? kc.username().trim() : "";
            details.put("prefillName", !empKcName.isEmpty() ? empKcName : empKcUser);
            Map<String, Object> body = new HashMap<>();
            body.put("success", false);
            body.put("message", "No verified employer account found for this KingsChat account. Please register your facility or sign in with your work email.");
            body.put("data", details);
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(body);
        }

        Employer employer = empOpt.get();
        if ("Rejected".equalsIgnoreCase(employer.getVerificationStatus())) {
            String reason = employer.getRejectionReason();
            String msg = (reason != null && !reason.isBlank())
                    ? "Your organisation's verification was declined: " + reason
                    : "Your organisation's verification was declined. Please contact LICHT Compliance.";
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error(msg));
        }
        if (!"Verified".equalsIgnoreCase(employer.getVerificationStatus())) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(ApiResponse.error("Your facility registration is pending admin compliance verification."));
        }

        if (employer.getKingschatId() == null || employer.getKingschatId().isEmpty()) {
            employer.setKingschatId(kc.id());
            employer = employerRepository.save(employer);
        }

        String token = jwtService.generateToken(employer.getEmail(), "EMPLOYER", employer.getId(), employer.getTokenVersion());
        Map<String, Object> data = new HashMap<>();
        data.put("token", token);
        data.put("employer", employer);
        data.put("role", "employer");
        return ResponseEntity.ok(ApiResponse.success("Employer signed in with KingsChat.", data));
    }
}
