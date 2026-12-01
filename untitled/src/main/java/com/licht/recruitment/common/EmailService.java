package com.licht.recruitment.common;

import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Service;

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

    private static String maskEmail(String email) {
        if (email == null || !email.contains("@")) return "***";
        int at = email.indexOf('@');
        if (at <= 2) return "***" + email.substring(at);
        return email.substring(0, 2) + "***" + email.substring(at);
    }
}
