package com.licht.recruitment.common;

import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import com.licht.recruitment.enquiries.Enquiry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Service;
import org.springframework.web.util.HtmlUtils;

import java.nio.charset.StandardCharsets;

/**
 * Transactional email delivery service using the official LICHT Recruitment sender address.
 * Never logs OTP codes or email passwords.
 */
@Service
public class EmailService {

    private static final Logger log = LoggerFactory.getLogger(EmailService.class);

    @Autowired(required = false)
    private JavaMailSender mailSender;

    @Value("${spring.mail.host:}")
    private String mailHost;

    @Value("${app.mail.from:info@lichtrecruitmentservices.com}")
    private String fromAddress;

    @Value("${app.mail.sender-name:LICHT Recruitment Services}")
    private String senderName;

    @Value("${app.mail.contact-recipient:info@lichtrecruitmentservices.com}")
    private String contactRecipient;

    public boolean isSmtpConfigured() {
        return mailSender != null && mailHost != null && !mailHost.isBlank();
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
