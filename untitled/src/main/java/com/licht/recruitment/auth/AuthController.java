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
import jakarta.validation.Valid;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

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
}
