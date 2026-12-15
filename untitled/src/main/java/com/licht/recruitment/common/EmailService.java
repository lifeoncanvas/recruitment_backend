package com.licht.recruitment.common;

import jakarta.annotation.PostConstruct;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import com.licht.recruitment.applications.Application;
import com.licht.recruitment.candidate.Candidate;
import com.licht.recruitment.candidate.CandidateRepository;
import com.licht.recruitment.employer.Employer;
import com.licht.recruitment.enquiries.Enquiry;
import com.licht.recruitment.jobs.Job;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Service;
import org.springframework.web.util.HtmlUtils;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Properties;

/**
 * Transactional email delivery service using the official LICHT Recruitment sender address.
 * Never logs OTP codes or email passwords.
 */
@Service
public class EmailService {

    private static final Logger log = LoggerFactory.getLogger(EmailService.class);

    @Autowired(required = false)
    private JavaMailSender mailSender;

    @Autowired(required = false)
    private CandidateRepository candidateRepository;

    @Value("${spring.mail.host:}")
    private String mailHost;

    @Value("${spring.mail.port:587}")
    private int mailPort;

    @Value("${spring.mail.username:}")
    private String mailUsername;

    @Value("${app.mail.from:info@lichtrecruitmentservices.com}")
    private String fromAddress;

    @Value("${app.mail.sender-name:LICHT Recruitment Services}")
    private String senderName;

    @Value("${app.mail.contact-recipient:info@lichtrecruitmentservices.com}")
    private String contactRecipient;

    @Value("${app.frontend-url:https://www.lichtrecruitmentservices.com}")
    private String frontendUrl;

    @PostConstruct
    void configureMailTransport() {
        if (mailSender instanceof JavaMailSenderImpl impl) {
            Properties props = impl.getJavaMailProperties();
            int port = impl.getPort() > 0 ? impl.getPort() : mailPort;
            props.put("mail.smtp.auth", "true");
            if (port == 587) {
                // Port 587 uses explicit STARTTLS; implicit SSL (ssl.enable=true) causes handshake failure
                props.put("mail.smtp.ssl.enable", "false");
                props.put("mail.smtp.starttls.enable", "true");
                props.put("mail.smtp.starttls.required", "true");
            } else if (port == 465) {
                props.put("mail.smtp.ssl.enable", "true");
                props.put("mail.smtp.starttls.enable", "false");
            }
            if (impl.getHost() != null && !impl.getHost().isBlank() && !props.containsKey("mail.smtp.ssl.trust")) {
                props.put("mail.smtp.ssl.trust", impl.getHost().trim());
            }
            boolean hasPassword = impl.getPassword() != null && !impl.getPassword().isBlank();
            log.info("SMTP transport initialized: host={}, port={}, username={}, credentialsPresent={}",
                    impl.getHost(), port, maskEmail(impl.getUsername()), hasPassword);
            if (!hasPassword) {
                log.warn("MAIL_PASSWORD is empty; outbound emails (OTPs, enquiries, interviews) will not be delivered until configured.");
            }
        }
    }

    public boolean isSmtpConfigured() {
        if (mailSender == null || mailHost == null || mailHost.isBlank()) {
            return false;
        }
        if (mailSender instanceof JavaMailSenderImpl impl) {
            return impl.getPassword() != null && !impl.getPassword().isBlank();
        }
        return true;
    }

    public void sendOtpEmail(String toEmail, String otp, String purpose) {
        if (!isSmtpConfigured()) {
            throw new IllegalStateException("Email service (SMTP) is not configured on the server.");
        }

        boolean isSignup = "SIGNUP".equalsIgnoreCase(purpose);
        String subject = isSignup
                ? "LICHT Recruitment – Verify Your Email Address"
                : "LICHT Recruitment – Password Reset Verification Code";

        String actionText = isSignup
                ? "confirm your email address and complete your candidate registration"
                : "reset your LICHT Recruitment account password";

        String htmlBody = """
                <div style="font-family: 'Segoe UI', Arial, sans-serif; max-width: 560px; margin: 0 auto; padding: 28px; color: #142128; background: #ffffff; border: 1px solid #e3ded5; border-radius: 12px;">
                  <div style="border-bottom: 2px solid #a88538; padding-bottom: 14px; margin-bottom: 20px;">
                    <h2 style="margin: 0; color: #142128; font-size: 20px;">LICHT Recruitment Services Limited</h2>
                  </div>
                  <p style="font-size: 15px; line-height: 1.6;">Hello,</p>
                  <p style="font-size: 15px; line-height: 1.6;">Use the following 6-digit one-time passcode (OTP) to %s:</p>
                  <div style="margin: 24px 0; text-align: center;">
                    <span style="display: inline-block; font-size: 28px; font-weight: 700; letter-spacing: 8px; padding: 14px 28px; background: #f6f5f0; border: 1px solid #d4cebe; border-radius: 10px; color: #0a222c; font-family: monospace;">%s</span>
                  </div>
                  <p style="font-size: 13px; color: #475467; line-height: 1.6;">
                    This code expires in <strong>10 minutes</strong> and can only be used once. If you did not request this code, please ignore this message or contact us at
                    <a href="mailto:info@lichtrecruitmentservices.com" style="color: #a88538;">info@lichtrecruitmentservices.com</a>.
                  </p>
                  <hr style="border: none; border-top: 1px solid #ebe6dd; margin: 20px 0;" />
                  <p style="font-size: 12px; color: #667085; margin: 0;">
                    LICHT Recruitment Services Limited · Reliable People. Professional Recruitment.
                  </p>
                </div>
                """.formatted(actionText, otp);

        try {
            MimeMessage message = mailSender.createMimeMessage();
            MimeMessageHelper helper = new MimeMessageHelper(message, false, StandardCharsets.UTF_8.name());
            helper.setFrom(new InternetAddress(fromAddress, senderName, StandardCharsets.UTF_8.name()));
            helper.setTo(toEmail);
            helper.setSubject(subject);
            helper.setText(htmlBody, true);
            mailSender.send(message);
            log.info("Dispatched {} OTP email via {} to {}", purpose, fromAddress, maskEmail(toEmail));
        } catch (Exception ex) {
            log.error("Failed to send {} OTP email to {}: {}", purpose, maskEmail(toEmail), ex.getMessage());
            throw new IllegalStateException("Unable to send verification email at this time. Please try again later.", ex);
        }
    }

    /**
     * Delivers a Contact Us form submission to the configured official inbox (info@lichtrecruitmentservices.com).
     */
    public void sendContactEnquiryEmail(Enquiry enquiry) {
        if (!isSmtpConfigured()) {
            throw new IllegalStateException("Email delivery service is not configured on the server.");
        }

        String safeRef = HtmlUtils.htmlEscape(nonBlank(enquiry.getReferenceCode(), "N/A"));
        String safeType = HtmlUtils.htmlEscape(nonBlank(enquiry.getEnquiryType(), "General Enquiry"));
        String safeName = HtmlUtils.htmlEscape(nonBlank(enquiry.getFullName(), "Visitor"));
        String rawSenderEmail = sanitizeHeaderValue(nonBlank(enquiry.getEmail(), ""));
        String safeEmail = HtmlUtils.htmlEscape(rawSenderEmail);
        String safePhone = HtmlUtils.htmlEscape(nonBlank(enquiry.getTelephone(), "Not provided"));
        String rawSubject = sanitizeHeaderValue(nonBlank(enquiry.getSubject(), nonBlank(enquiry.getEnquiryType(), "Website Contact Enquiry")));
        String safeSubject = HtmlUtils.htmlEscape(rawSubject);
        String safeMessage = HtmlUtils.htmlEscape(nonBlank(enquiry.getMessage(), "")).replace("\n", "<br/>");

        String emailSubject = "[LICHT Contact] " + rawSubject + " (" + nonBlank(enquiry.getReferenceCode(), "Enquiry") + ")";
        String htmlBody = """
                <div style="font-family: 'Segoe UI', Arial, sans-serif; max-width: 620px; margin: 0 auto; padding: 24px; color: #142128; background: #ffffff; border: 1px solid #e3ded5; border-radius: 12px;">
                  <div style="border-bottom: 2px solid #a88538; padding-bottom: 12px; margin-bottom: 18px;">
                    <h2 style="margin: 0; color: #142128; font-size: 19px;">New Website Contact Enquiry</h2>
                    <p style="margin: 4px 0 0; font-size: 13px; color: #667085;">Reference: <strong>%s</strong></p>
                  </div>
                  <table style="width: 100%%; border-collapse: collapse; font-size: 14px; margin-bottom: 18px;">
                    <tr><td style="padding: 6px 0; color: #667085; width: 150px;"><strong>Name:</strong></td><td style="padding: 6px 0;">%s</td></tr>
                    <tr><td style="padding: 6px 0; color: #667085;"><strong>Email:</strong></td><td style="padding: 6px 0;"><a href="mailto:%s" style="color: #0a222c;">%s</a></td></tr>
                    <tr><td style="padding: 6px 0; color: #667085;"><strong>Phone Number:</strong></td><td style="padding: 6px 0;">%s</td></tr>
                    <tr><td style="padding: 6px 0; color: #667085;"><strong>Category:</strong></td><td style="padding: 6px 0;">%s</td></tr>
                    <tr><td style="padding: 6px 0; color: #667085;"><strong>Subject:</strong></td><td style="padding: 6px 0;">%s</td></tr>
                  </table>
                  <div style="background: #f6f5f0; border: 1px solid #e3ded5; border-radius: 8px; padding: 14px 16px; font-size: 14px; line-height: 1.6;">
                    <div style="font-size: 12px; text-transform: uppercase; letter-spacing: 0.05em; color: #7d6023; font-weight: 700; margin-bottom: 6px;">Message</div>
                    <div>%s</div>
                  </div>
                </div>
                """.formatted(safeRef, safeName, safeEmail, safeEmail, safePhone, safeType, safeSubject, safeMessage);

        try {
            MimeMessage message = mailSender.createMimeMessage();
            MimeMessageHelper helper = new MimeMessageHelper(message, false, StandardCharsets.UTF_8.name());
            helper.setFrom(new InternetAddress(fromAddress, senderName, StandardCharsets.UTF_8.name()));
            helper.setTo(contactRecipient);
            if (!rawSenderEmail.isEmpty()) {
                helper.setReplyTo(rawSenderEmail);
            }
            helper.setSubject(emailSubject);
            helper.setText(htmlBody, true);
            mailSender.send(message);
            log.info("Delivered contact enquiry {} to {}", enquiry.getReferenceCode(), maskEmail(contactRecipient));
        } catch (Exception ex) {
            log.error("Failed to deliver contact enquiry {} email: {}", enquiry.getReferenceCode(), ex.getMessage());
            throw new IllegalStateException("We could not send your enquiry email right now. Please try again shortly or call 07831 082965.", ex);
        }
    }

    /** Outcome of an application status email, so callers can tell the employer/admin what happened. */
    public enum Delivery { SENT, NOT_NEEDED, NOT_CONFIGURED, FAILED }

    public record DeliveryResult(Delivery status, String message) {}

    private static final DateTimeFormatter INTERVIEW_FORMAT =
            DateTimeFormatter.ofPattern("EEEE d MMMM yyyy, h:mm a", Locale.UK);
    private static final DateTimeFormatter INTERVIEW_DATE_FORMAT =
            DateTimeFormatter.ofPattern("EEEE d MMMM yyyy", Locale.UK);
    private static final DateTimeFormatter INTERVIEW_TIME_FORMAT =
            DateTimeFormatter.ofPattern("h:mm a", Locale.UK);

    /** Formats a stored "yyyy-MM-ddTHH:mm" interview slot for people, e.g. "Monday 21 December 2026, 10:30 am". */
    public static String formatInterviewSlot(String slot) {
        try {
            return LocalDateTime.parse(slot.trim()).format(INTERVIEW_FORMAT);
        } catch (Exception ex) {
            return slot;
        }
    }

    private static String formatInterviewDateOnly(String slot) {
        try {
            return LocalDateTime.parse(slot.trim()).format(INTERVIEW_DATE_FORMAT);
        } catch (Exception ex) {
            return slot;
        }
    }

    private static String formatInterviewTimeOnly(String slot) {
        try {
            return LocalDateTime.parse(slot.trim()).format(INTERVIEW_TIME_FORMAT) + " (UK time)";
        } catch (Exception ex) {
            return "See details";
        }
    }

    /**
     * Tells the candidate their application status changed (Shortlisted, Interview Scheduled with the
     * interview options, Offer, Placed, Declined...). Sent from info@lichtrecruitmentservices.com.
     * Never throws: a mail problem must not undo the status change itself.
     */
    public Delivery sendApplicationStatusEmail(Application app) {
        return sendApplicationStatusEmailWithDetails(app).status();
    }

    public DeliveryResult sendApplicationStatusEmailWithDetails(Application app) {
        String status = nonBlank(app.getStatus(), "");
        Candidate dbCandidate = (candidateRepository != null && app.getCandidateId() != null)
                ? candidateRepository.findById(app.getCandidateId()).orElse(null)
                : null;
        String candidateRegisteredEmail = dbCandidate != null ? sanitizeHeaderValue(nonBlank(dbCandidate.getEmail(), "")) : "";
        String appEmail = sanitizeHeaderValue(nonBlank(app.getCandidateEmail(), ""));
        String to = !candidateRegisteredEmail.isEmpty() && candidateRegisteredEmail.contains("@")
                ? candidateRegisteredEmail
                : appEmail;
        String rawJob = sanitizeHeaderValue(nonBlank(app.getJobTitle(), "your application"));
        String job = HtmlUtils.htmlEscape(rawJob);
        String company = HtmlUtils.htmlEscape(nonBlank(app.getCompanyName(), "the employer"));
        String candidateDisplayName = dbCandidate != null
                ? nonBlank(dbCandidate.getFullName(), nonBlank(app.getCandidateName(), "Applicant"))
                : nonBlank(app.getCandidateName(), "Applicant");
        String greetingName = HtmlUtils.htmlEscape(firstName(candidateDisplayName));
        String fullSafeName = HtmlUtils.htmlEscape(candidateDisplayName);

        String subject;
        String heading;
        String body;
        switch (status) {
            case "Under Review" -> {
                subject = "Your application for " + rawJob + " is being reviewed";
                heading = "Your application is being reviewed";
                body = "<p>Thank you for applying for <strong>" + job + "</strong> with " + company + ". "
                        + "Your application is now being reviewed, and we will let you know as soon as there is an update.</p>";
            }
            case "Shortlisted" -> {
                subject = "You have been shortlisted for " + rawJob;
                heading = "You have been shortlisted";
                body = "<p>Good news: you have been shortlisted for <strong>" + job + "</strong> with " + company + ".</p>"
                        + "<p>We will be in touch about the next steps. Please keep an eye on your email and phone.</p>";
            }
            case "Interview Scheduled", "Interview" -> {
                subject = "Interview Confirmation: " + rawJob;
                heading = "Your Interview Has Been Scheduled";
                body = "<p>Great news, <strong>" + fullSafeName + "</strong> — your interview for <strong>" + job + "</strong> with <strong>" + company + "</strong> is confirmed.</p>"
                        + interviewBlock(app);
            }
            case "Offer Extended", "Selected" -> {
                subject = "Good news about your application for " + rawJob;
                heading = "You have been selected";
                body = "<p>Congratulations! " + company + " would like to offer you the role of <strong>" + job + "</strong>.</p>"
                        + "<p>Our team will contact you shortly with the details of the offer and the next steps.</p>";
            }
            case "Placed" -> {
                subject = "Congratulations on your new role: " + rawJob;
                heading = "Congratulations on your placement";
                body = "<p>You have been placed as <strong>" + job + "</strong> with " + company + ". "
                        + "We will be in touch about your start date and anything you need before you begin.</p>";
            }
            case "Declined", "Rejected" -> {
                subject = "Update on your application for " + rawJob;
                heading = "An update on your application";
                body = "<p>Thank you for your interest in <strong>" + job + "</strong> with " + company + ". "
                        + "After careful consideration, we will not be taking your application further on this occasion.</p>"
                        + "<p>Please do not be discouraged: your profile stays with LICHT, and we will let you know about other roles that suit you.</p>";
            }
            default -> {
                return new DeliveryResult(Delivery.NOT_NEEDED, null);
            }
        }

        if (to.isEmpty() || !to.contains("@")) {
            log.warn("No valid candidate email on application {} (candidateId={}); status email not sent", app.getId(), app.getCandidateId());
            return new DeliveryResult(Delivery.FAILED, "Applicant does not have a valid email address on record.");
        }
        if (!isSmtpConfigured()) {
            log.warn("SMTP not configured (host={}, username={}); '{}' status email for application {} not sent",
                    mailHost, maskEmail(mailUsername), status, app.getId());
            return new DeliveryResult(Delivery.NOT_CONFIGURED,
                    "SMTP email delivery is not configured on the server (check MAIL_HOST and MAIL_PASSWORD).");
        }

        String htmlBody = """
                <div style="font-family: 'Segoe UI', Arial, sans-serif; max-width: 580px; margin: 0 auto; padding: 28px; color: #142128; background: #ffffff; border: 1px solid #e3ded5; border-radius: 12px;">
                  <div style="border-bottom: 2px solid #a88538; padding-bottom: 14px; margin-bottom: 20px;">
                    <h2 style="margin: 0; color: #142128; font-size: 20px;">LICHT Recruitment Services Limited</h2>
                  </div>
                  <h3 style="margin: 0 0 14px; font-size: 18px; color: #0a222c;">%s</h3>
                  <div style="font-size: 15px; line-height: 1.6;">
                    <p>Hello %s,</p>
                    %s
                    <p>If you have any questions or need to reschedule, reply to this email or contact us at
                      <a href="mailto:info@lichtrecruitmentservices.com" style="color: #a88538;">info@lichtrecruitmentservices.com</a>.</p>
                    <p>Kind regards,<br/>The LICHT Recruitment team</p>
                  </div>
                  <hr style="border: none; border-top: 1px solid #ebe6dd; margin: 20px 0;" />
                  <p style="font-size: 12px; color: #667085; margin: 0;">
                    LICHT Recruitment Services Limited · Reliable People. Professional Recruitment.
                  </p>
                </div>
                """.formatted(heading, greetingName, body);

        try {
            MimeMessage message = mailSender.createMimeMessage();
            MimeMessageHelper helper = new MimeMessageHelper(message, false, StandardCharsets.UTF_8.name());
            helper.setFrom(new InternetAddress(fromAddress, senderName, StandardCharsets.UTF_8.name()));
            helper.setTo(to);
            helper.setSubject("LICHT Recruitment – " + subject);
            helper.setText(htmlBody, true);
            mailSender.send(message);
            log.info("Sent '{}' status email for application {} to {}", status, app.getId(), maskEmail(to));
            return new DeliveryResult(Delivery.SENT, "Notification email delivered to " + maskEmail(to) + ".");
        } catch (Exception ex) {
            String summary = describeMailFailure(ex);
            log.error("Failed to send '{}' status email for application {} to {}: {}", status, app.getId(), maskEmail(to), summary, ex);
            return new DeliveryResult(Delivery.FAILED, summary);
        }
    }

    private static String interviewBlock(Application app) {
        List<String> rawSlots = new ArrayList<>();
        for (String raw : nonBlank(app.getInterviewSlots(), "").split("\\R")) {
            if (!raw.isBlank()) rawSlots.add(raw.trim());
        }

        StringBuilder sb = new StringBuilder();
        sb.append("<div style=\"background: #f6f5f0; border: 1px solid #e3ded5; border-radius: 10px; padding: 16px 18px; margin: 16px 0;\">");
        sb.append("<table style=\"width: 100%; border-collapse: collapse; font-size: 14px;\">");

        if (rawSlots.isEmpty()) {
            sb.append("<tr><td style=\"padding: 5px 0; color: #667085; width: 150px;\"><strong>Interview Schedule:</strong></td>")
              .append("<td style=\"padding: 5px 0;\">We will confirm your date and time shortly.</td></tr>");
        } else if (rawSlots.size() == 1) {
            String slot = rawSlots.get(0);
            sb.append("<tr><td style=\"padding: 5px 0; color: #667085; width: 150px;\"><strong>Interview Date:</strong></td>")
              .append("<td style=\"padding: 5px 0;\"><strong>").append(HtmlUtils.htmlEscape(formatInterviewDateOnly(slot))).append("</strong></td></tr>");
            sb.append("<tr><td style=\"padding: 5px 0; color: #667085;\"><strong>Interview Time:</strong></td>")
              .append("<td style=\"padding: 5px 0;\"><strong>").append(HtmlUtils.htmlEscape(formatInterviewTimeOnly(slot))).append("</strong></td></tr>");
        } else {
            sb.append("<tr><td style=\"padding: 5px 0; color: #667085; width: 150px; vertical-align: top;\"><strong>Interview Options:</strong></td><td style=\"padding: 5px 0;\">");
            sb.append("<div>Please reply to confirm which date &amp; time suits you best:</div><ul style=\"padding-left: 18px; margin: 6px 0 0;\">");
            for (String slot : rawSlots) {
                sb.append("<li style=\"margin-bottom: 4px;\"><strong>")
                  .append(HtmlUtils.htmlEscape(formatInterviewDateOnly(slot)))
                  .append("</strong> at <strong>")
                  .append(HtmlUtils.htmlEscape(formatInterviewTimeOnly(slot)))
                  .append("</strong></li>");
            }
            sb.append("</ul></td></tr>");
        }

        String mode = nonBlank(app.getInterviewMode(), "");
        String locationOrLink = nonBlank(app.getInterviewLocation(), "");
        String details = nonBlank(app.getInterviewDetails(), "");

        if (!mode.isEmpty()) {
            sb.append("<tr><td style=\"padding: 5px 0; color: #667085;\"><strong>Interview Mode:</strong></td>")
              .append("<td style=\"padding: 5px 0;\">").append(HtmlUtils.htmlEscape(mode)).append("</td></tr>");
        }
        if (!locationOrLink.isEmpty()) {
            String label = "Online".equalsIgnoreCase(mode) ? "Meeting Link:" : "Interview Location:";
            String renderedValue;
            String lower = locationOrLink.toLowerCase(Locale.ROOT);
            if (lower.startsWith("https://") || lower.startsWith("http://")) {
                String safeHref = HtmlUtils.htmlEscape(locationOrLink);
                renderedValue = "<a href=\"" + safeHref + "\" style=\"color: #0a222c; font-weight: 600;\">" + safeHref + "</a>";
            } else {
                renderedValue = HtmlUtils.htmlEscape(locationOrLink);
            }
            sb.append("<tr><td style=\"padding: 5px 0; color: #667085; vertical-align: top;\"><strong>").append(label).append("</strong></td>")
              .append("<td style=\"padding: 5px 0;\">").append(renderedValue).append("</td></tr>");
        }
        if (!details.isEmpty()) {
            sb.append("<tr><td style=\"padding: 5px 0; color: #667085; vertical-align: top;\"><strong>Instructions:</strong></td>")
              .append("<td style=\"padding: 5px 0;\">").append(HtmlUtils.htmlEscape(details).replace("\n", "<br/>")).append("</td></tr>");
        }
        sb.append("</table></div>");
        return sb.toString();
    }

    private static String describeMailFailure(Throwable ex) {
        Throwable root = ex;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        String msg = root.getMessage() != null ? root.getMessage() : ex.getMessage();
        String cls = root.getClass().getSimpleName();
        if (msg == null || msg.isBlank()) {
            return "SMTP error (" + cls + ")";
        }
        String lower = msg.toLowerCase(Locale.ROOT);
        if (lower.contains("authentication") || lower.contains("535")) {
            return "SMTP authentication failed for info@lichtrecruitmentservices.com (verify MAIL_USERNAME and MAIL_PASSWORD).";
        }
        if (lower.contains("ssl") || lower.contains("tls") || lower.contains("handshake") || lower.contains("certificate")) {
            return "SMTP TLS/SSL handshake failed (" + cls + "). Ensure port 587 uses STARTTLS with ssl.enable=false.";
        }
        if (lower.contains("timeout") || lower.contains("connect")) {
            return "Unable to connect to SMTP server (" + cls + ").";
        }
        return "Email delivery failed (" + cls + ").";
    }

    public Delivery sendCandidateWelcomeEmail(Candidate candidate) {
        if (candidate == null) return Delivery.NOT_NEEDED;
        String portalUrl = HtmlUtils.htmlEscape(portalBaseUrl() + "/profile");
        String body = "<p>Welcome to <strong>LICHT Recruitment Services</strong>! Your candidate account has been created successfully.</p>"
                + "<p>You can now sign in to your Candidate Portal to upload your CV, complete your compliance details (DBS &amp; Right to Work), browse healthcare vacancies across the UK, and track your applications.</p>"
                + "<p><a href=\"" + portalUrl + "\" style=\"display: inline-block; padding: 10px 20px; background: #0a222c; color: #ffffff; text-decoration: none; border-radius: 999px; font-weight: 600;\">Open Candidate Portal</a></p>";
        return sendBrandedNotification(
                candidate.getEmail(),
                "Welcome to Your Candidate Account",
                "Welcome to LICHT Recruitment",
                firstName(candidate.getFullName()),
                body,
                "candidate-welcome:" + candidate.getId()
        );
    }

    public Delivery sendEmployerWelcomeEmail(Employer employer) {
        if (employer == null) return Delivery.NOT_NEEDED;
        String org = HtmlUtils.htmlEscape(nonBlank(employer.getOrganisationName(), "your organisation"));
        String portalUrl = HtmlUtils.htmlEscape(portalBaseUrl() + "/employer/login");
        String body = "<p>Thank you for registering <strong>" + org + "</strong> with LICHT Recruitment Services.</p>"
                + "<p>Your employer account is currently <strong>pending compliance verification</strong>. Once our compliance desk verifies your uploaded documents, you will be notified and can immediately post vacancies, review candidate CVs, and shortlist applicants.</p>"
                + "<p><a href=\"" + portalUrl + "\" style=\"display: inline-block; padding: 10px 20px; background: #0a222c; color: #ffffff; text-decoration: none; border-radius: 999px; font-weight: 600;\">Go to Employer Portal</a></p>";
        return sendBrandedNotification(
                employer.getEmail(),
                "Employer Registration Received – " + nonBlank(employer.getOrganisationName(), "LICHT Partner"),
                "Employer Registration Received",
                firstName(employer.getContactName()),
                body,
                "employer-welcome:" + employer.getId()
        );
    }

    public Delivery sendEmployerVerificationEmail(Employer employer, boolean approved) {
        if (employer == null) return Delivery.NOT_NEEDED;
        String org = HtmlUtils.htmlEscape(nonBlank(employer.getOrganisationName(), "your organisation"));
        String portalUrl = HtmlUtils.htmlEscape(portalBaseUrl() + "/employer/login");
        if (approved) {
            String body = "<p>Good news! <strong>" + org + "</strong> has been verified by the LICHT Recruitment compliance team.</p>"
                    + "<p>You can now sign in to your Employer Portal to post job vacancies, review verified candidate CVs, and manage applications.</p>"
                    + "<p><a href=\"" + portalUrl + "\" style=\"display: inline-block; padding: 10px 20px; background: #0a222c; color: #ffffff; text-decoration: none; border-radius: 999px; font-weight: 600;\">Sign In to Employer Portal</a></p>";
            return sendBrandedNotification(
                    employer.getEmail(),
                    "Employer Account Verified – " + nonBlank(employer.getOrganisationName(), "LICHT Partner"),
                    "Your Employer Account Is Verified",
                    firstName(employer.getContactName()),
                    body,
                    "employer-approved:" + employer.getId()
            );
        }
        String reason = HtmlUtils.htmlEscape(nonBlank(employer.getRejectionReason(), "Compliance requirements could not be verified at this time."));
        String body = "<p>Your employer registration for <strong>" + org + "</strong> was not approved following compliance review.</p>"
                + "<div style=\"background: #f6f5f0; border: 1px solid #e3ded5; border-radius: 8px; padding: 12px 14px; margin: 14px 0;\"><strong>Reason:</strong> " + reason + "</div>"
                + "<p>Please reply to this email or contact our team at info@lichtrecruitmentservices.com if you wish to provide updated documents.</p>";
        return sendBrandedNotification(
                employer.getEmail(),
                "Update on Your Employer Registration – " + nonBlank(employer.getOrganisationName(), "LICHT Partner"),
                "Employer Registration Update",
                firstName(employer.getContactName()),
                body,
                "employer-rejected:" + employer.getId()
        );
    }

    public Delivery sendPasswordResetConfirmationEmail(String toEmail) {
        String body = "<p>Your LICHT Recruitment account password was reset successfully.</p>"
                + "<p>If you did not make this change, please contact us immediately at <a href=\"mailto:info@lichtrecruitmentservices.com\" style=\"color: #a88538;\">info@lichtrecruitmentservices.com</a> or call 07831 082965.</p>";
        return sendBrandedNotification(
                toEmail,
                "Your Password Has Been Reset",
                "Password Updated Successfully",
                "there",
                body,
                "password-reset-confirm"
        );
    }

    public Delivery sendApplicationSubmittedCandidateEmail(Application app) {
        if (app == null) return Delivery.NOT_NEEDED;
        String jobTitle = HtmlUtils.htmlEscape(nonBlank(app.getJobTitle(), "the vacancy"));
        String company = HtmlUtils.htmlEscape(nonBlank(app.getCompanyName(), "the employer"));
        String location = HtmlUtils.htmlEscape(nonBlank(app.getLocation(), "UK"));
        String portalUrl = HtmlUtils.htmlEscape(portalBaseUrl() + "/profile");
        String body = "<p>Your application for <strong>" + jobTitle + "</strong> (" + location + ") with <strong>" + company + "</strong> has been received.</p>"
                + "<p>You can track live updates on your application inside your Candidate Portal.</p>"
                + "<p><a href=\"" + portalUrl + "\" style=\"display: inline-block; padding: 10px 20px; background: #0a222c; color: #ffffff; text-decoration: none; border-radius: 999px; font-weight: 600;\">Track Application</a></p>";
        return sendBrandedNotification(
                app.getCandidateEmail(),
                "Application Submitted: " + nonBlank(app.getJobTitle(), "Vacancy"),
                "Application Received",
                firstName(app.getCandidateName()),
                body,
                "application-candidate:" + app.getId()
        );
    }

    public Delivery sendNewApplicantEmployerEmail(Employer employer, Application app) {
        if (employer == null || app == null) return Delivery.NOT_NEEDED;
        String jobTitle = HtmlUtils.htmlEscape(nonBlank(app.getJobTitle(), "your vacancy"));
        String candName = HtmlUtils.htmlEscape(nonBlank(app.getCandidateName(), "A candidate"));
        String dbs = HtmlUtils.htmlEscape(nonBlank(app.getDbsStatus(), "Not provided"));
        String portalUrl = HtmlUtils.htmlEscape(portalBaseUrl() + "/employer");
        String body = "<p><strong>" + candName + "</strong> has applied for your vacancy <strong>" + jobTitle + "</strong>.</p>"
                + "<div style=\"background: #f6f5f0; border: 1px solid #e3ded5; border-radius: 8px; padding: 12px 14px; margin: 14px 0;\">"
                + "<div><strong>Applicant:</strong> " + candName + "</div>"
                + "<div><strong>DBS Status:</strong> " + dbs + "</div>"
                + "<div><strong>CV File:</strong> " + HtmlUtils.htmlEscape(nonBlank(app.getCvUsed(), "Attached")) + "</div>"
                + "</div>"
                + "<p><a href=\"" + portalUrl + "\" style=\"display: inline-block; padding: 10px 20px; background: #0a222c; color: #ffffff; text-decoration: none; border-radius: 999px; font-weight: 600;\">Review in Employer Portal</a></p>";
        return sendBrandedNotification(
                employer.getEmail(),
                "New Applicant for " + nonBlank(app.getJobTitle(), "Vacancy") + ": " + nonBlank(app.getCandidateName(), "Candidate"),
                "New Job Application Received",
                firstName(employer.getContactName()),
                body,
                "application-employer:" + app.getId()
        );
    }

    public Delivery sendJobPostedConfirmationEmail(Employer employer, Job job) {
        if (employer == null || job == null) return Delivery.NOT_NEEDED;
        String title = HtmlUtils.htmlEscape(nonBlank(job.getTitle(), "Vacancy"));
        String location = HtmlUtils.htmlEscape(nonBlank(job.getLocation(), "UK"));
        String code = HtmlUtils.htmlEscape(nonBlank(job.getCode(), ""));
        String portalUrl = HtmlUtils.htmlEscape(portalBaseUrl() + "/employer");
        String body = "<p>Your job vacancy <strong>" + title + "</strong> (" + location + (code.isEmpty() ? "" : " · Ref: " + code) + ") is now live on LICHT Recruitment Services.</p>"
                + "<p>Qualified healthcare candidates can now view and apply to this role. You will be notified as applications arrive.</p>"
                + "<p><a href=\"" + portalUrl + "\" style=\"display: inline-block; padding: 10px 20px; background: #0a222c; color: #ffffff; text-decoration: none; border-radius: 999px; font-weight: 600;\">Manage Vacancies</a></p>";
        return sendBrandedNotification(
                employer.getEmail(),
                "Job Vacancy Published: " + nonBlank(job.getTitle(), "Vacancy"),
                "Your Job Vacancy Is Live",
                firstName(employer.getContactName()),
                body,
                "job-posted:" + job.getId()
        );
    }

    public int sendNewJobAlertToCandidates(Job job, List<Candidate> candidates) {
        if (job == null || candidates == null || candidates.isEmpty() || !isSmtpConfigured()) {
            return 0;
        }
        String rawTitle = nonBlank(job.getTitle(), "Healthcare Role");
        String rawLoc = nonBlank(job.getLocation(), "UK");
        String title = HtmlUtils.htmlEscape(rawTitle);
        String company = HtmlUtils.htmlEscape(nonBlank(job.getCompanyName(), "LICHT Partner"));
        String location = HtmlUtils.htmlEscape(rawLoc);
        String sector = HtmlUtils.htmlEscape(nonBlank(job.getSector(), "Healthcare"));
        String pay = HtmlUtils.htmlEscape(nonBlank(job.getPay(), "Competitive"));
        String jobUrl = HtmlUtils.htmlEscape(portalBaseUrl() + "/opportunities/" + job.getId());
        int sent = 0;
        for (Candidate cand : candidates) {
            if (cand == null || cand.getEmail() == null || !cand.getEmail().contains("@")) continue;
            String body = "<p>A new <strong>" + sector + "</strong> opportunity matching your profile has just been posted on LICHT Recruitment:</p>"
                    + "<div style=\"background: #f6f5f0; border: 1px solid #e3ded5; border-radius: 8px; padding: 12px 14px; margin: 14px 0;\">"
                    + "<div><strong>Role:</strong> " + title + "</div>"
                    + "<div><strong>Employer:</strong> " + company + "</div>"
                    + "<div><strong>Location:</strong> " + location + "</div>"
                    + "<div><strong>Pay:</strong> " + pay + "</div>"
                    + "</div>"
                    + "<p><a href=\"" + jobUrl + "\" style=\"display: inline-block; padding: 10px 20px; background: #0a222c; color: #ffffff; text-decoration: none; border-radius: 999px; font-weight: 600;\">View Vacancy &amp; Apply</a></p>";
            if (sendBrandedNotification(
                    cand.getEmail(),
                    "New Job Alert: " + rawTitle + " (" + rawLoc + ")",
                    "New Job Opportunity For You",
                    firstName(cand.getFullName()),
                    body,
                    "job-alert:" + job.getId() + ":cand:" + cand.getId()) == Delivery.SENT) {
                sent++;
            }
        }
        return sent;
    }

    private Delivery sendBrandedNotification(
            String rawTo,
            String rawSubject,
            String heading,
            String greetingName,
            String bodyHtml,
            String logContext) {
        String to = sanitizeHeaderValue(nonBlank(rawTo, ""));
        if (to.isEmpty() || !to.contains("@")) {
            return Delivery.FAILED;
        }
        if (!isSmtpConfigured()) {
            log.debug("SMTP not configured; skipping {} email", logContext);
            return Delivery.NOT_CONFIGURED;
        }

        String safeHeading = HtmlUtils.htmlEscape(nonBlank(heading, "LICHT Recruitment Notification"));
        String safeGreeting = HtmlUtils.htmlEscape(nonBlank(greetingName, "there"));
        String safeSubject = sanitizeHeaderValue(nonBlank(rawSubject, "Notification"));
        String htmlBody = """
                <div style="font-family: 'Segoe UI', Arial, sans-serif; max-width: 580px; margin: 0 auto; padding: 28px; color: #142128; background: #ffffff; border: 1px solid #e3ded5; border-radius: 12px;">
                  <div style="border-bottom: 2px solid #a88538; padding-bottom: 14px; margin-bottom: 20px;">
                    <h2 style="margin: 0; color: #142128; font-size: 20px;">LICHT Recruitment Services Limited</h2>
                  </div>
                  <h3 style="margin: 0 0 14px; font-size: 18px; color: #0a222c;">%s</h3>
                  <div style="font-size: 15px; line-height: 1.6;">
                    <p>Hello %s,</p>
                    %s
                    <p>If you have any questions, reply to this email or contact us at
                      <a href="mailto:info@lichtrecruitmentservices.com" style="color: #a88538;">info@lichtrecruitmentservices.com</a>.</p>
                    <p>Kind regards,<br/>The LICHT Recruitment team</p>
                  </div>
                  <hr style="border: none; border-top: 1px solid #ebe6dd; margin: 20px 0;" />
                  <p style="font-size: 12px; color: #667085; margin: 0;">
                    LICHT Recruitment Services Limited · Reliable People. Professional Recruitment.
                  </p>
                </div>
                """.formatted(safeHeading, safeGreeting, bodyHtml);

        try {
            MimeMessage message = mailSender.createMimeMessage();
            MimeMessageHelper helper = new MimeMessageHelper(message, false, StandardCharsets.UTF_8.name());
            helper.setFrom(new InternetAddress(fromAddress, senderName, StandardCharsets.UTF_8.name()));
            helper.setTo(to);
            helper.setSubject("LICHT Recruitment – " + safeSubject);
            helper.setText(htmlBody, true);
            mailSender.send(message);
            log.info("Sent {} email via {} to {}", logContext, fromAddress, maskEmail(to));
            return Delivery.SENT;
        } catch (Exception ex) {
            log.error("Failed to send {} email to {}: {}", logContext, maskEmail(to), describeMailFailure(ex));
            return Delivery.FAILED;
        }
    }

    private String portalBaseUrl() {
        String base = nonBlank(frontendUrl, "https://www.lichtrecruitmentservices.com");
        return base.replaceAll("/+$", "");
    }

    private static String firstName(String fullName) {
        String n = nonBlank(fullName, "there");
        int space = n.indexOf(' ');
        return space > 0 ? n.substring(0, space) : n;
    }

    private static String nonBlank(String val, String fallback) {
        return (val != null && !val.trim().isEmpty()) ? val.trim() : fallback;
    }

    private static String sanitizeHeaderValue(String val) {
        return val != null ? val.replaceAll("[\\r\\n]+", " ").trim() : "";
    }

    private static String maskEmail(String email) {
        if (email == null || !email.contains("@")) return "***";
        int at = email.indexOf('@');
        if (at <= 2) return "***" + email.substring(at);
        return email.substring(0, 2) + "***" + email.substring(at);
    }
}
