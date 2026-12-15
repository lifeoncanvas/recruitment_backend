package com.licht.recruitment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.licht.recruitment.auth.KingsChatService;
import jakarta.mail.Session;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.mail.MailSendException;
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

    private MimeMessage lastSentMail() {
        ArgumentCaptor<MimeMessage> captor = ArgumentCaptor.forClass(MimeMessage.class);
        verify(mailSender, atLeastOnce()).send(captor.capture());
        return captor.getValue();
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

        clearInvocations(mailSender);
        mockMvc.perform(post("/api/auth/password/reset")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"%s","otp":"%s","newPassword":"NewPassword456"}
                                """.formatted(email, resetOtp)))
                .andExpect(status().isOk());
        ArgumentCaptor<MimeMessage> resetMailCaptor = ArgumentCaptor.forClass(MimeMessage.class);
        verify(mailSender, times(1)).send(resetMailCaptor.capture());
        assertTrue(resetMailCaptor.getValue().getSubject().toLowerCase().contains("password"));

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
        clearInvocations(mailSender);
        MvcResult candReg = mockMvc.perform(post("/api/auth/candidate/register").with(ip2)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"fullName\":\"Bob Carer\",\"email\":\"" + candEmail + "\",\"password\":\"CarerPass123\",\"targetSector\":\"Care homes\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        ArgumentCaptor<MimeMessage> candWelcomeCaptor = ArgumentCaptor.forClass(MimeMessage.class);
        verify(mailSender, times(1)).send(candWelcomeCaptor.capture());
        assertTrue(candWelcomeCaptor.getValue().getSubject().toLowerCase().contains("welcome"));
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
        clearInvocations(mailSender);
        MvcResult empReg = mockMvc.perform(post("/api/employer/register").with(ip2)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"organisationName":"Care Plus","contactName":"Jane Manager","email":"jane@careplus.co.uk","password":"EmpPassword123","website":"https://careplus.co.uk"}
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        ArgumentCaptor<MimeMessage> empWelcomeCaptor = ArgumentCaptor.forClass(MimeMessage.class);
        verify(mailSender, times(1)).send(empWelcomeCaptor.capture());
        assertTrue(empWelcomeCaptor.getValue().getSubject().toLowerCase().contains("employer registration"));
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

        clearInvocations(mailSender);
        mockMvc.perform(patch("/api/admin/employers/" + empId + "/approve").with(ip2)
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk());
        ArgumentCaptor<MimeMessage> empApprovedCaptor = ArgumentCaptor.forClass(MimeMessage.class);
        verify(mailSender, times(1)).send(empApprovedCaptor.capture());
        assertTrue(empApprovedCaptor.getValue().getSubject().toLowerCase().contains("verified"));

        // 9. Approved employer logs in & posts a job
        MvcResult empLogin = mockMvc.perform(post("/api/employer/login").with(ip2)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"jane@careplus.co.uk\",\"password\":\"EmpPassword123\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String empToken = objectMapper.readTree(empLogin.getResponse().getContentAsString()).path("data").path("token").asText();

        clearInvocations(mailSender);
        MvcResult jobRes = mockMvc.perform(post("/api/employer/jobs").with(ip2)
                        .header("Authorization", "Bearer " + empToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"Senior Carer\",\"sector\":\"Care homes\",\"location\":\"Leeds\",\"contract\":\"Permanent\",\"type\":\"Permanent\",\"pay\":\"£15/hr\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        long jobId = objectMapper.readTree(jobRes.getResponse().getContentAsString()).path("data").path("id").asLong();
        // 1 email to employer confirming live vacancy + 1 job alert email to matching-sector candidate (Bob)
        verify(mailSender, times(2)).send(any(MimeMessage.class));

        // 10. Candidate applies & duplicate apply is blocked
        clearInvocations(mailSender);
        MvcResult appRes = mockMvc.perform(post("/api/candidate/applications").with(ip2)
                        .header("Authorization", "Bearer " + candToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jobId\":" + jobId + ",\"notes\":\"Available immediately\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.cvUsed").value("bob_cv.pdf"))
                .andReturn();
        long appId = objectMapper.readTree(appRes.getResponse().getContentAsString()).path("data").path("id").asLong();
        // 1 confirmation email to candidate + 1 new applicant alert to employer
        verify(mailSender, times(2)).send(any(MimeMessage.class));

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

        // 11b. Status changes send candidate notification email; interview scheduling notifies in-app without sending SMTP emails
        clearInvocations(mailSender);
        mockMvc.perform(patch("/api/employer/jobs/" + jobId + "/applicants/" + appId).with(ip2)
                        .header("Authorization", "Bearer " + empToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"Shortlisted\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.inAppNotified").value(true))
                .andExpect(jsonPath("$.data.application.status").value("Shortlisted"));
        ArgumentCaptor<MimeMessage> shortlistCaptor = ArgumentCaptor.forClass(MimeMessage.class);
        verify(mailSender, times(1)).send(shortlistCaptor.capture());
        assertTrue(shortlistCaptor.getValue().getSubject().toLowerCase().contains("shortlisted"));

        mockMvc.perform(patch("/api/employer/jobs/" + jobId + "/applicants/" + appId).with(ip2)
                        .header("Authorization", "Bearer " + empToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"Interview Scheduled\"}"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(patch("/api/employer/jobs/" + jobId + "/applicants/" + appId).with(ip2)
                        .header("Authorization", "Bearer " + empToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"Interview Scheduled\",\"interviewSlots\":[\"2020-01-01T10:00\"]}"))
                .andExpect(status().isBadRequest());

        String slot = java.time.LocalDate.now().plusDays(10) + "T10:30";
        String interviewBody = "{\"status\":\"Interview Scheduled\",\"interviewSlots\":[\"" + slot + "\"],\"interviewMode\":\"Online\",\"interviewLocation\":\"https://teams.microsoft.com/l/meetup-join/licht-test\",\"interviewDetails\":\"Ask for Jane at reception\"}";
        clearInvocations(mailSender);
        mockMvc.perform(patch("/api/employer/jobs/" + jobId + "/applicants/" + appId).with(ip2)
                        .header("Authorization", "Bearer " + empToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(interviewBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.inAppNotified").value(true))
                .andExpect(jsonPath("$.data.adminNotificationRef").isNotEmpty())
                .andExpect(jsonPath("$.data.application.status").value("Interview Scheduled"))
                .andExpect(jsonPath("$.data.application.interviewSlots").value(slot))
                .andExpect(jsonPath("$.data.application.interviewMode").value("Online"))
                .andExpect(jsonPath("$.data.application.interviewLocation").value("https://teams.microsoft.com/l/meetup-join/licht-test"));
        verify(mailSender, never()).send(any(MimeMessage.class));

        // Candidate sees scheduled interview details directly in their portal API
        mockMvc.perform(get("/api/candidate/applications").with(ip2).header("Authorization", "Bearer " + candToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].status").value("Interview Scheduled"))
                .andExpect(jsonPath("$[0].interviewSlots").value(slot))
                .andExpect(jsonPath("$[0].interviewMode").value("Online"))
                .andExpect(jsonPath("$[0].interviewLocation").value("https://teams.microsoft.com/l/meetup-join/licht-test"))
                .andExpect(jsonPath("$[0].interviewDetails").value("Ask for Jane at reception"));

        // Admin receives an INTERVIEW_SCHEDULED notification record in the Admin Portal API
        mockMvc.perform(get("/api/admin/enquiries?type=INTERVIEW_SCHEDULED").with(ip2)
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].fullName").value("Bob Carer"))
                .andExpect(jsonPath("$[0].organisationName").value("Care Plus"))
                .andExpect(jsonPath("$[0].jobTitle").value("Senior Carer"));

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

        // Admin updates application to Interview -> Selected with internal remarks, and candidate API must not expose adminRemarks
        mockMvc.perform(patch("/api/admin/applications/" + appId + "/status").with(ip2)
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"Interview\",\"adminRemarks\":\"Strong care home references\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("Interview"))
                .andExpect(jsonPath("$.data.adminRemarks").value("Strong care home references"));

        mockMvc.perform(patch("/api/admin/applications/" + appId + "/remarks").with(ip2)
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"adminRemarks\":\"Selected for placement\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.adminRemarks").value("Selected for placement"));

        mockMvc.perform(get("/api/candidate/applications").with(ip2).header("Authorization", "Bearer " + candToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].adminRemarks").doesNotExist());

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

        // 1. Form POST callback redirects browser cleanly with URL fragment, and verification ping passes
        mockMvc.perform(post("/api/auth/kingschat/callback").with(ip3)
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("origin", "kingschat-redirect-url-test"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("success"));

        mockMvc.perform(post("/api/auth/kingschat/callback").with(ip3)
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("code", "kc-code-123")
                        .param("origin", "nonce-abc"))
                .andExpect(status().isSeeOther())
                .andExpect(header().string("Location", "https://www.lichtrecruitmentservices.com/kingschat/callback#code=kc-code-123&origin=nonce-abc"));

        // 1b. Verify nested KingsChat /api/profile JSON shape ({ profile: { user: { user_id, name, username }, email, phone_number } })
        KingsChatService realKcParser = new KingsChatService(objectMapper, "https://connect.kingsch.at", "3c807cd0-2ea4-46f2-968c-5f6e111a00a5", "");
        JsonNode nestedKcJson = objectMapper.readTree("""
                {"profile":{"user":{"user_id":"kc-nested-1","name":"Zoe Dalvi","username":"zoedalvi"},"gender":"FEMALE","email":"zoedalvi1902@gmail.com","phone_number":"+919309547634"}}
                """);
        KingsChatService.KingsChatProfile parsedNested = realKcParser.parseProfileJson(nestedKcJson);
        assertNotNull(parsedNested);
        assertEquals("kc-nested-1", parsedNested.id());
        assertEquals("Zoe Dalvi", parsedNested.name());
        assertEquals("zoedalvi", parsedNested.username());
        assertEquals("zoedalvi1902@gmail.com", parsedNested.email());
        assertEquals("+919309547634", parsedNested.phoneNumber());
        assertTrue(parsedNested.emailVerified());

        // 1c. Direct kingschat-web-sdk accessToken flow
        when(kingsChatService.authenticateWithAccessToken("kc-sdk-access-token")).thenReturn(
                new KingsChatService.KingsChatProfile(
                        "kc-sdk-100", "Mary Carer", "maryc", "mary.sdk@example.co.uk", "+447700900444", "", true
                )
        );
        mockMvc.perform(post("/api/auth/kingschat/login").with(ip3)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"accessToken\":\"kc-sdk-access-token\",\"role\":\"candidate\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.token").isNotEmpty())
                .andExpect(jsonPath("$.data.user.email").value("mary.sdk@example.co.uk"));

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

    @Test
    void testContactFormEmailDeliveryAndFullAdminOperations() throws Exception {
        var ip4 = (org.springframework.test.web.servlet.request.RequestPostProcessor) req -> {
            req.setRemoteAddr("10.0.0.4");
            return req;
        };

        // 1. Contact Us form delivers email to info@lichtrecruitmentservices.com with Reply-To & body fields
        mockMvc.perform(post("/api/enquiries/contact").with(ip4)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"fullName":"Clara Visitor","email":"clara@visitor.co.uk","telephone":"07831082965","enquiryType":"Candidate question","subject":"Shift availability","message":"Hello, looking for weekend shifts in Leeds.","privacyConsent":true}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.referenceCode").isNotEmpty());

        ArgumentCaptor<MimeMessage> mailCaptor = ArgumentCaptor.forClass(MimeMessage.class);
        verify(mailSender, times(1)).send(mailCaptor.capture());
        MimeMessage sentMsg = mailCaptor.getValue();
        assertEquals("info@lichtrecruitmentservices.com", sentMsg.getAllRecipients()[0].toString());
        assertEquals("clara@visitor.co.uk", sentMsg.getReplyTo()[0].toString());
        assertTrue(sentMsg.getSubject().contains("Shift availability"));
        String bodyHtml = sentMsg.getContent().toString();
        assertTrue(bodyHtml.contains("Clara Visitor"));
        assertTrue(bodyHtml.contains("07831082965"));
        assertTrue(bodyHtml.contains("weekend shifts in Leeds"));

        // 2. Email delivery failure returns 503 error cleanly instead of fake success
        doThrow(new MailSendException("SMTP down")).when(mailSender).send(any(MimeMessage.class));
        mockMvc.perform(post("/api/enquiries/contact").with(ip4)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"fullName":"Failed Mail","email":"fail@visitor.co.uk","enquiryType":"Other","subject":"Test fail","message":"Testing failure handling path.","privacyConsent":true}
                                """))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.success").value(false));

        // Reset mailSender for remaining steps
        reset(mailSender);
        when(mailSender.createMimeMessage()).thenAnswer(inv -> new MimeMessage(Session.getInstance(new Properties())));

        // 3. Unauthorized access to admin endpoints is rejected
        mockMvc.perform(get("/api/admin/dashboard").with(ip4)).andExpect(status().isUnauthorized());

        // 4. Admin login
        MvcResult adminLogin = mockMvc.perform(post("/api/auth/admin/login").with(ip4)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"admin@lichtrecruitmentservices.com\",\"password\":\"TestAdminSecret123!\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String adminToken = objectMapper.readTree(adminLogin.getResponse().getContentAsString()).path("data").path("token").asText();

        // 5. Admin Job Management: Create -> Edit -> Unpublish (Paused) -> Publish (Active) -> Delete
        MvcResult createdJob = mockMvc.perform(post("/api/admin/jobs").with(ip4)
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"title":"Registered Mental Health Nurse","sector":"Healthcare","location":"Manchester","contract":"Permanent","type":"Permanent","pay":"£21/hr","summary":"RMN role","whatYouBring":["Active NMC PIN"]}
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.status").value("Active"))
                .andReturn();
        long adminJobId = objectMapper.readTree(createdJob.getResponse().getContentAsString()).path("data").path("id").asLong();

        mockMvc.perform(put("/api/admin/jobs/" + adminJobId).with(ip4)
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"title":"Lead RMN","sector":"Healthcare","location":"Manchester","contract":"Permanent","pay":"£23/hr","summary":"Updated description"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.title").value("Lead RMN"));

        // Unpublish -> public /api/jobs/{id} returns 404
        mockMvc.perform(patch("/api/admin/jobs/" + adminJobId + "/status").with(ip4)
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"Paused\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/jobs/" + adminJobId).with(ip4)).andExpect(status().isNotFound());

        // Republish -> public /api/jobs/{id} returns 200
        mockMvc.perform(patch("/api/admin/jobs/" + adminJobId + "/status").with(ip4)
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"Active\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/jobs/" + adminJobId).with(ip4)).andExpect(status().isOk());

        // 6. Admin Contact Enquiry status & notes update + Dashboard summary
        MvcResult enqListRes = mockMvc.perform(get("/api/admin/enquiries?type=CONTACT").with(ip4)
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andReturn();
        long enqId = objectMapper.readTree(enqListRes.getResponse().getContentAsString()).get(0).path("id").asLong();

        mockMvc.perform(patch("/api/admin/enquiries/" + enqId).with(ip4)
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"Contacted\",\"adminNotes\":\"Called Clara at 10:30\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("Contacted"))
                .andExpect(jsonPath("$.data.adminNotes").value("Called Clara at 10:30"));

        mockMvc.perform(get("/api/admin/dashboard").with(ip4)
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalJobs").isNumber())
                .andExpect(jsonPath("$.recentEnquiries").isArray());

        // Delete job
        mockMvc.perform(delete("/api/admin/jobs/" + adminJobId).with(ip4)
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk());
    }
}
