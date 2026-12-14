package com.licht.recruitment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.licht.recruitment.auth.KingsChatService;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.charset.StandardCharsets;
import java.util.Properties;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
class EndToEndIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @MockitoBean
    private JavaMailSender mailSender;

    @MockitoBean
    private KingsChatService kingsChatService;

    @BeforeEach
    void setupMailer() {
        reset(mailSender);
        when(mailSender.createMimeMessage()).thenAnswer(inv -> new MimeMessage(Session.getInstance(new Properties())));
    }

    private String captureLastOtpFromMail() throws Exception {
        ArgumentCaptor<MimeMessage> captor = ArgumentCaptor.forClass(MimeMessage.class);
        verify(mailSender, atLeastOnce()).send(captor.capture());
        MimeMessage msg = captor.getValue();
        String content = msg.getContent().toString();
        Matcher m = Pattern.compile(">(\\d{6})<").matcher(content);
        assertTrue(m.find(), "Expected 6-digit OTP inside email HTML body");
        return m.group(1);
    }

    @Test
    void testOtpSignupPasswordResetLogoutAndJwtInvalidation() throws Exception {
        String email = "alice.nurse@example.co.uk";

        // 1. Registering without verifying OTP must fail when SMTP is active
        mockMvc.perform(post("/api/auth/candidate/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"fullName":"Alice Nurse","email":"%s","password":"Password123"}
                                """.formatted(email)))
                .andExpect(status().isBadRequest());

        // 2. Send signup OTP
        mockMvc.perform(post("/api/auth/otp/send")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"%s","purpose":"signup"}
                                """.formatted(email)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));

        String signupOtp = captureLastOtpFromMail();

        // 3. Resend immediately must trigger 60s cooldown (429)
        mockMvc.perform(post("/api/auth/otp/send")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"%s","purpose":"signup"}
                                """.formatted(email)))
                .andExpect(status().isTooManyRequests());

        // 4. Wrong OTP fails
        mockMvc.perform(post("/api/auth/otp/verify")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"%s","otp":"000000","purpose":"signup"}
                                """.formatted(email)))
                .andExpect(status().isBadRequest());

        // 5. Correct OTP verifies
        mockMvc.perform(post("/api/auth/otp/verify")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"%s","otp":"%s","purpose":"signup"}
                                """.formatted(email, signupOtp)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));

        // 6. Complete registration
        MvcResult regRes = mockMvc.perform(post("/api/auth/candidate/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"fullName":"Alice Nurse","email":"%s","password":"Password123","phone":"07700900111","location":"London","targetSector":"Healthcare"}
                                """.formatted(email)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.token").isNotEmpty())
                .andExpect(jsonPath("$.data.user.password").doesNotExist())
                .andExpect(jsonPath("$.data.user.savedCvFileUrl").doesNotExist())
                .andReturn();

        String token1 = objectMapper.readTree(regRes.getResponse().getContentAsString()).path("data").path("token").asText();

        // 7. Profile works with token1
        mockMvc.perform(get("/api/candidate/profile").header("Authorization", "Bearer " + token1))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.email").value(email));

        // 8. RBAC check: candidate cannot access admin or employer endpoints
        mockMvc.perform(get("/api/admin/candidates").header("Authorization", "Bearer " + token1))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/employer/profile").header("Authorization", "Bearer " + token1))
                .andExpect(status().isUnauthorized());

        // 9. Forgot password OTP flow
        reset(mailSender);
        when(mailSender.createMimeMessage()).thenAnswer(inv -> new MimeMessage(Session.getInstance(new Properties())));

        mockMvc.perform(post("/api/auth/otp/send")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"%s","purpose":"forgot-password"}
                                """.formatted(email)))
                .andExpect(status().isOk());

        String resetOtp = captureLastOtpFromMail();

        mockMvc.perform(post("/api/auth/password/reset")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"%s","otp":"%s","newPassword":"NewPassword456"}
                                """.formatted(email, resetOtp)))
                .andExpect(status().isOk());

        // 10. Old OTP cannot be reused
        mockMvc.perform(post("/api/auth/password/reset")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"%s","otp":"%s","newPassword":"AnotherPass789"}
                                """.formatted(email, resetOtp)))
                .andExpect(status().isBadRequest());

        // 11. Old token1 is invalidated after password reset
        mockMvc.perform(get("/api/candidate/profile").header("Authorization", "Bearer " + token1))
                .andExpect(status().isUnauthorized());

        // 12. Old password fails, new password succeeds
        mockMvc.perform(post("/api/auth/candidate/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"%s","password":"Password123"}
                                """.formatted(email)))
                .andExpect(status().isUnauthorized());

        MvcResult loginRes = mockMvc.perform(post("/api/auth/candidate/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"%s","password":"NewPassword456"}
                                """.formatted(email)))
                .andExpect(status().isOk())
                .andReturn();

        String token2 = objectMapper.readTree(loginRes.getResponse().getContentAsString()).path("data").path("token").asText();

        // 13. Logout invalidates token2
        mockMvc.perform(post("/api/auth/candidate/logout").header("Authorization", "Bearer " + token2))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/candidate/profile").header("Authorization", "Bearer " + token2))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void testFullEmployerApprovalJobApplicationCvSecurityAndEnquiries() throws Exception {
        // Use a distinct client IP for this test method so the 15 req/min auth rate-limit bucket is isolated
        var ip2 = (org.springframework.test.web.servlet.request.RequestPostProcessor) req -> {
            req.setRemoteAddr("10.0.0.2");
            return req;
        };

        // 1. Register candidate via signup OTP
        String candEmail = "bob.carer@example.co.uk";
        mockMvc.perform(post("/api/auth/otp/send").with(ip2)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + candEmail + "\",\"purpose\":\"signup\"}"))
                .andExpect(status().isOk());
        String candOtp = captureLastOtpFromMail();
        mockMvc.perform(post("/api/auth/otp/verify").with(ip2)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + candEmail + "\",\"otp\":\"" + candOtp + "\",\"purpose\":\"signup\"}"))
                .andExpect(status().isOk());
        MvcResult candReg = mockMvc.perform(post("/api/auth/candidate/register").with(ip2)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"fullName\":\"Bob Carer\",\"email\":\"" + candEmail + "\",\"password\":\"CarerPass123\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        String candToken = objectMapper.readTree(candReg.getResponse().getContentAsString()).path("data").path("token").asText();

        // 2. Fake PDF upload rejected by magic bytes check
        MockMultipartFile fakePdf = new MockMultipartFile("file", "fake.pdf", "application/pdf", "not-a-pdf".getBytes(StandardCharsets.UTF_8));
        mockMvc.perform(multipart("/api/candidate/upload-cv").file(fakePdf).with(ip2).header("Authorization", "Bearer " + candToken))
                .andExpect(status().isBadRequest());

        // 3. Valid PDF upload succeeds
        MockMultipartFile realPdf = new MockMultipartFile("file", "bob_cv.pdf", "application/pdf", "%PDF-1.4\n%test\n".getBytes(StandardCharsets.UTF_8));
        mockMvc.perform(multipart("/api/candidate/upload-cv").file(realPdf).with(ip2).header("Authorization", "Bearer " + candToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.fileName").value("bob_cv.pdf"));

        // 4. Employer registration rejects javascript: URL (XSS prevention)
        mockMvc.perform(post("/api/employer/register").with(ip2)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"organisationName":"Care Plus","contactName":"Jane Manager","email":"jane@careplus.co.uk","password":"EmpPassword123","website":"javascript:alert(1)"}
                                """))
                .andExpect(status().isBadRequest());

        // 5. Valid employer registration
        MvcResult empReg = mockMvc.perform(post("/api/employer/register").with(ip2)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"organisationName":"Care Plus","contactName":"Jane Manager","email":"jane@careplus.co.uk","password":"EmpPassword123","website":"https://careplus.co.uk"}
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode empRegJson = objectMapper.readTree(empReg.getResponse().getContentAsString()).path("data");
        long empId = empRegJson.path("employer").path("id").asLong();
        String uploadToken = empRegJson.path("documentUploadToken").asText();

        // 6. Pending employer cannot log in (403)
        mockMvc.perform(post("/api/employer/login").with(ip2)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"jane@careplus.co.uk\",\"password\":\"EmpPassword123\"}"))
                .andExpect(status().isForbidden());

        // 7. Upload compliance doc with one-time registration token
        MockMultipartFile docPdf = new MockMultipartFile("file", "cqc.pdf", "application/pdf", "%PDF-1.4\n%cqc\n".getBytes(StandardCharsets.UTF_8));
        mockMvc.perform(multipart("/api/employer/documents").file(docPdf).param("docType", "CQC Registration").with(ip2)
                        .header("Authorization", "Bearer " + uploadToken))
                .andExpect(status().isCreated());

        // 8. Admin login & approve employer
        MvcResult adminLogin = mockMvc.perform(post("/api/auth/admin/login").with(ip2)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"admin@lichtrecruitmentservices.com\",\"password\":\"TestAdminSecret123!\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String adminToken = objectMapper.readTree(adminLogin.getResponse().getContentAsString()).path("data").path("token").asText();

        mockMvc.perform(patch("/api/admin/employers/" + empId + "/approve").with(ip2)
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk());

        // 9. Approved employer logs in & posts a job
        MvcResult empLogin = mockMvc.perform(post("/api/employer/login").with(ip2)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"jane@careplus.co.uk\",\"password\":\"EmpPassword123\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String empToken = objectMapper.readTree(empLogin.getResponse().getContentAsString()).path("data").path("token").asText();

        MvcResult jobRes = mockMvc.perform(post("/api/employer/jobs").with(ip2)
                        .header("Authorization", "Bearer " + empToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"Senior Carer\",\"sector\":\"Care homes\",\"location\":\"Leeds\",\"contract\":\"Permanent\",\"type\":\"Permanent\",\"pay\":\"£15/hr\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        long jobId = objectMapper.readTree(jobRes.getResponse().getContentAsString()).path("data").path("id").asLong();

        // 10. Candidate applies & duplicate apply is blocked
        MvcResult appRes = mockMvc.perform(post("/api/candidate/applications").with(ip2)
                        .header("Authorization", "Bearer " + candToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jobId\":" + jobId + ",\"notes\":\"Available immediately\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.cvUsed").value("bob_cv.pdf"))
                .andReturn();
        long appId = objectMapper.readTree(appRes.getResponse().getContentAsString()).path("data").path("id").asLong();

        mockMvc.perform(post("/api/candidate/applications").with(ip2)
                        .header("Authorization", "Bearer " + candToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jobId\":" + jobId + "}"))
                .andExpect(status().isBadRequest());

        // 11. Employer views applicants and downloads CV
        mockMvc.perform(get("/api/employer/jobs/" + jobId + "/applicants").with(ip2)
                        .header("Authorization", "Bearer " + empToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].id").value(appId));

        mockMvc.perform(get("/api/employer/jobs/" + jobId + "/applicants/" + appId + "/cv").with(ip2)
                        .header("Authorization", "Bearer " + empToken))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string("X-Frame-Options", "DENY"));

        // 12. EmployerEnquiryForm field mapping (contactPerson, businessEmail, additionalNotes)
        mockMvc.perform(post("/api/enquiries/employer").with(ip2)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"organisationName":"Oak Care","contactPerson":"Sam Director","businessEmail":"sam@oakcare.co.uk","telephone":"07831082965","sector":"Care Homes","jobTitle":"Carer","workLocation":"London","additionalNotes":"Need 2 night carers","privacyConsent":true}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.referenceCode").isNotEmpty())
                .andExpect(jsonPath("$.data.cvFileUrl").doesNotExist());

        // 13. Admin can list enquiries & logout revokes admin token
        mockMvc.perform(get("/api/admin/enquiries").with(ip2).header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].email").value("sam@oakcare.co.uk"));

        mockMvc.perform(post("/api/auth/admin/logout").with(ip2).header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/admin/enquiries").with(ip2).header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void testKingsChatOAuthLoginFormPostCallbackAndSecurity() throws Exception {
        var ip3 = (org.springframework.test.web.servlet.request.RequestPostProcessor) req -> {
            req.setRemoteAddr("10.0.0.3");
            return req;
        };

        // 1. Form POST callback redirects browser cleanly with URL fragment
        mockMvc.perform(post("/api/auth/kingschat/callback").with(ip3)
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("code", "kc-code-123")
                        .param("origin", "nonce-abc"))
                .andExpect(status().isSeeOther())
                .andExpect(header().string("Location", "https://www.lichtrecruitmentservices.com/kingschat/callback#code=kc-code-123&origin=nonce-abc"));

        // 2. Verified KingsChat email creates candidate account & returns JWT
        when(kingsChatService.authenticateWithCode("kc-verified-code")).thenReturn(
                new KingsChatService.KingsChatProfile(
                        "kc-user-101", "Grace Nurse", "gracen", "grace.kc@example.co.uk", "+447700900555", "", true
                )
        );
        MvcResult kcLogin1 = mockMvc.perform(post("/api/auth/kingschat/login").with(ip3)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"kc-verified-code\",\"role\":\"candidate\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.token").isNotEmpty())
                .andExpect(jsonPath("$.data.user.email").value("grace.kc@example.co.uk"))
                .andExpect(jsonPath("$.data.user.kingschatId").doesNotExist())
                .andReturn();

        String graceToken = objectMapper.readTree(kcLogin1.getResponse().getContentAsString()).path("data").path("token").asText();
        mockMvc.perform(get("/api/candidate/profile").with(ip3).header("Authorization", "Bearer " + graceToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.fullName").value("Grace Nurse"));

        // 3. Phone-only KingsChat account (no email) returns needsEmail + setupToken, and blocks taking over existing email
        when(kingsChatService.authenticateWithCode("kc-noemail-code")).thenReturn(
                new KingsChatService.KingsChatProfile(
                        "kc-user-202", "Sam Carer", "samc", "", "+447700900666", "", false
                )
        );
        MvcResult needsEmailRes = mockMvc.perform(post("/api/auth/kingschat/login").with(ip3)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"kc-noemail-code\",\"role\":\"candidate\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.needsEmail").value(true))
                .andExpect(jsonPath("$.data.setupToken").isNotEmpty())
                .andReturn();
        String setupToken = objectMapper.readTree(needsEmailRes.getResponse().getContentAsString()).path("data").path("setupToken").asText();

        // Attempting to claim Grace's existing email must fail with 409 Conflict
        mockMvc.perform(post("/api/auth/kingschat/complete").with(ip3)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"setupToken\":\"" + setupToken + "\",\"email\":\"grace.kc@example.co.uk\",\"fullName\":\"Sam Carer\"}"))
                .andExpect(status().isConflict());

        // New unused email succeeds and invalidates setupToken reuse
        mockMvc.perform(post("/api/auth/kingschat/complete").with(ip3)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"setupToken\":\"" + setupToken + "\",\"email\":\"sam.kc@example.co.uk\",\"fullName\":\"Sam Carer\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.token").isNotEmpty());

        mockMvc.perform(post("/api/auth/kingschat/complete").with(ip3)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"setupToken\":\"" + setupToken + "\",\"email\":\"sam2.kc@example.co.uk\"}"))
                .andExpect(status().isUnauthorized());

        // 4. Employer login via KingsChat requires an approved employer account
        when(kingsChatService.authenticateWithCode("kc-emp-unknown")).thenReturn(
                new KingsChatService.KingsChatProfile(
                        "kc-emp-999", "Unknown Mgr", "mgr", "unknown.mgr@caregroup.co.uk", "", "", true
                )
        );
        mockMvc.perform(post("/api/auth/kingschat/login").with(ip3)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"kc-emp-unknown\",\"role\":\"employer\"}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.data.redirectPath").value("/employer/register"));
    }
}
