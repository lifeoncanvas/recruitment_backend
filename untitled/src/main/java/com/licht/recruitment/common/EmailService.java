package com.licht.recruitment.common;

import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import com.licht.recruitment.applications.Application;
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
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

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

    /** Outcome of an application status email, so callers can tell the employer/admin what happened. */
    public enum Delivery { SENT, NOT_NEEDED, NOT_CONFIGURED, FAILED }

    private static final DateTimeFormatter INTERVIEW_FORMAT =
            DateTimeFormatter.ofPattern("EEEE d MMMM yyyy, h:mm a", Locale.UK);

    /** Formats a stored "yyyy-MM-ddTHH:mm" interview slot for people, e.g. "Monday 21 December 2026, 10:30 am". */
    public static String formatInterviewSlot(String slot) {
        try {
            return LocalDateTime.parse(slot.trim()).format(INTERVIEW_FORMAT);
        } catch (Exception ex) {
            return slot;
        }
    }

    /**
     * Tells the candidate their application status changed (Shortlisted, Interview Scheduled with the
     * interview options, Offer, Placed, Declined...). Sent from info@lichtrecruitmentservices.com.
     * Never throws: a mail problem must not undo the status change itself.
     */
    public Delivery sendApplicationStatusEmail(Application app) {
        String status = nonBlank(app.getStatus(), "");
        String to = sanitizeHeaderValue(nonBlank(app.getCandidateEmail(), ""));
        String rawJob = sanitizeHeaderValue(nonBlank(app.getJobTitle(), "your application"));
        String job = HtmlUtils.htmlEscape(rawJob);
        String company = HtmlUtils.htmlEscape(nonBlank(app.getCompanyName(), "the employer"));
        String name = HtmlUtils.htmlEscape(firstName(app.getCandidateName()));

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
                subject = "Interview invitation: " + rawJob;
                heading = "You are invited to an interview";
                body = "<p>" + company + " would like to interview you for <strong>" + job + "</strong>.</p>"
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
                return Delivery.NOT_NEEDED; // e.g. "Application Received" / "New": nothing to tell the candidate
            }
        }

        if (to.isEmpty() || !to.contains("@")) {
            log.warn("No valid candidate email on application {}; status email not sent", app.getId());
            return Delivery.FAILED;
        }
        if (!isSmtpConfigured()) {
            log.warn("SMTP not configured; '{}' status email for application {} not sent", status, app.getId());
            return Delivery.NOT_CONFIGURED;
        }

        String htmlBody = """
                <div style="font-family: 'Segoe UI', Arial, sans-serif; max-width: 560px; margin: 0 auto; padding: 28px; color: #142128; background: #ffffff; border: 1px solid #e3ded5; border-radius: 12px;">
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
                """.formatted(heading, name, body);

        try {
            MimeMessage message = mailSender.createMimeMessage();
            MimeMessageHelper helper = new MimeMessageHelper(message, false, StandardCharsets.UTF_8.name());
            helper.setFrom(new InternetAddress(fromAddress, senderName, StandardCharsets.UTF_8.name()));
            helper.setTo(to);
            helper.setSubject("LICHT Recruitment – " + subject);
            helper.setText(htmlBody, true);
            mailSender.send(message);
            log.info("Sent '{}' status email for application {} to {}", status, app.getId(), maskEmail(to));
            return Delivery.SENT;
        } catch (Exception ex) {
            log.error("Failed to send '{}' status email for application {}: {}", status, app.getId(), ex.getMessage());
            return Delivery.FAILED;
        }
    }

    private static String interviewBlock(Application app) {
        List<String> slots = new ArrayList<>();
        for (String raw : nonBlank(app.getInterviewSlots(), "").split("\\R")) {
            if (!raw.isBlank()) slots.add(HtmlUtils.htmlEscape(formatInterviewSlot(raw)) + " (UK time)");
        }
        StringBuilder sb = new StringBuilder();
        if (slots.isEmpty()) {
            sb.append("<p>We will contact you shortly to arrange a date and time.</p>");
        } else {
            sb.append("<p>").append(slots.size() == 1
                    ? "Your interview is on:"
                    : "Please reply to this email to confirm which of these times suits you:").append("</p>");
            sb.append("<ul style=\"padding-left: 20px; margin: 0 0 16px;\">");
            for (String slot : slots) sb.append("<li style=\"margin-bottom: 6px;\"><strong>").append(slot).append("</strong></li>");
            sb.append("</ul>");
        }
        String details = nonBlank(app.getInterviewDetails(), "");
        if (!details.isEmpty()) {
            sb.append("<div style=\"background: #f6f5f0; border: 1px solid #e3ded5; border-radius: 8px; padding: 12px 14px; margin-bottom: 16px;\">")
              .append("<div style=\"font-size: 12px; text-transform: uppercase; letter-spacing: 0.05em; color: #7d6023; font-weight: 700; margin-bottom: 4px;\">Interview details</div>")
              .append(HtmlUtils.htmlEscape(details).replace("\n", "<br/>"))
              .append("</div>");
        }
        return sb.toString();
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
