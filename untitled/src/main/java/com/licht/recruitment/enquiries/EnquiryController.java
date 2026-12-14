package com.licht.recruitment.enquiries;

import com.licht.recruitment.common.ApiResponse;
import com.licht.recruitment.common.CvStorageService;
import com.licht.recruitment.common.EmailService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.util.Map;

@RestController
@RequestMapping("/api/enquiries")
public class EnquiryController {

    private static final String EMAIL_PATTERN = "^[A-Za-z0-9+_.-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}$";

    @Autowired
    private EnquiryRepository enquiryRepository;

    @Autowired
    private CvStorageService cvStorageService;

    @Autowired
    private EmailService emailService;

    private static final SecureRandom RANDOM = new SecureRandom();

    private String newReferenceCode(String prefix) {
        String code;
        do {
            code = prefix + (10000 + RANDOM.nextInt(90000));
        } while (enquiryRepository.findByReferenceCode(code).isPresent());
        return code;
    }

    private static void resetServerFields(Enquiry enquiry) {
        enquiry.setId(null);
        enquiry.setCvFileName(null);
        enquiry.setCvFileUrl(null);
        enquiry.setStatus("New");
        enquiry.setAdminNotes(null);
        enquiry.setCreatedAt(LocalDateTime.now());
    }

    private static String firstNonBlank(Map<String, Object> body, String... keys) {
        if (body == null) return null;
        for (String key : keys) {
            Object val = body.get(key);
            if (val != null) {
                String s = val.toString().trim();
                if (!s.isEmpty()) return s;
            }
        }
        return null;
    }

    @PostMapping("/contact")
    @Transactional(rollbackFor = Exception.class)
    public ResponseEntity<ApiResponse<Enquiry>> submitContact(@RequestBody Enquiry enquiry) {
        if (enquiry.getFullName() == null || enquiry.getFullName().trim().isEmpty()) {
            return ResponseEntity.badRequest().body(ApiResponse.error("Please provide your full name."));
        }
        if (enquiry.getEmail() == null || !enquiry.getEmail().trim().toLowerCase().matches(EMAIL_PATTERN)) {
            return ResponseEntity.badRequest().body(ApiResponse.error("Please provide a valid email address."));
        }
        String resolvedSubject = (enquiry.getSubject() != null && !enquiry.getSubject().trim().isEmpty())
                ? enquiry.getSubject().trim()
                : (enquiry.getEnquiryType() != null ? enquiry.getEnquiryType().trim() : "");
        if (resolvedSubject.isEmpty()) {
            return ResponseEntity.badRequest().body(ApiResponse.error("Please provide an enquiry subject."));
        }
        if (enquiry.getMessage() == null || enquiry.getMessage().trim().length() < 5) {
            return ResponseEntity.badRequest().body(ApiResponse.error("Please provide a descriptive message (at least 5 characters)."));
        }
        if (!enquiry.isPrivacyConsent()) {
            return ResponseEntity.badRequest().body(ApiResponse.error("Please accept the UK GDPR privacy consent to submit."));
        }

        resetServerFields(enquiry);
        enquiry.setFullName(enquiry.getFullName().trim());
        enquiry.setEmail(enquiry.getEmail().trim().toLowerCase());
        enquiry.setSubject(resolvedSubject);
        enquiry.setMessage(enquiry.getMessage().trim());
        String refCode = newReferenceCode("LICHT-CON-");
        enquiry.setReferenceCode(refCode);
        enquiry.setType("CONTACT");

        Enquiry saved = enquiryRepository.save(enquiry);
        try {
            emailService.sendContactEnquiryEmail(saved);
        } catch (IllegalStateException ex) {
            // Surface real email delivery error without falsely claiming success
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(ApiResponse.error(ex.getMessage()));
        }

        ApiResponse<Enquiry> response = new ApiResponse<>(
            true,
            "Your enquiry has been sent to info@lichtrecruitmentservices.com successfully. A consultant will respond shortly.",
            refCode,
            saved
        );
        return ResponseEntity.ok(response);
    }

    @PostMapping("/employer")
    public ResponseEntity<ApiResponse<Enquiry>> submitEmployerEnquiry(@RequestBody Map<String, Object> body) {
        String organisationName = firstNonBlank(body, "organisationName");
        String fullName = firstNonBlank(body, "fullName", "contactPerson");
        String email = firstNonBlank(body, "email", "businessEmail");
        String telephone = firstNonBlank(body, "telephone");
        boolean privacyConsent = body != null && Boolean.TRUE.equals(body.get("privacyConsent"));

        if (organisationName == null) {
            return ResponseEntity.badRequest().body(ApiResponse.error("Company / Organisation name is required."));
        }
        if (fullName == null) {
            return ResponseEntity.badRequest().body(ApiResponse.error("Primary contact person name is required."));
        }
        if (email == null || !email.toLowerCase().matches(EMAIL_PATTERN)) {
            return ResponseEntity.badRequest().body(ApiResponse.error("Valid work email address is required."));
        }
        if (telephone == null) {
            return ResponseEntity.badRequest().body(ApiResponse.error("Contact telephone number is required."));
        }
        if (!privacyConsent) {
            return ResponseEntity.badRequest().body(ApiResponse.error("Please accept the UK GDPR privacy consent to submit."));
        }

        Enquiry enquiry = new Enquiry();
        enquiry.setOrganisationName(organisationName);
        enquiry.setFullName(fullName);
        enquiry.setEmail(email.toLowerCase());
        enquiry.setTelephone(telephone);
        enquiry.setSector(firstNonBlank(body, "sector"));
        enquiry.setJobTitle(firstNonBlank(body, "jobTitle"));
        enquiry.setNumberOfVacancies(firstNonBlank(body, "numberOfVacancies"));
        enquiry.setWorkLocation(firstNonBlank(body, "workLocation"));
        enquiry.setRecruitmentType(firstNonBlank(body, "recruitmentType"));
        enquiry.setRequiredExperience(firstNonBlank(body, "requiredExperience"));
        enquiry.setExpectedStartDate(firstNonBlank(body, "expectedStartDate"));
        enquiry.setMessage(firstNonBlank(body, "message", "additionalNotes"));
        enquiry.setPrivacyConsent(true);

        String refCode = newReferenceCode("LICHT-EMP-");
        enquiry.setReferenceCode(refCode);
        enquiry.setType("EMPLOYER_STAFFING");

        Enquiry saved = enquiryRepository.save(enquiry);
        ApiResponse<Enquiry> response = new ApiResponse<>(
            true,
            "Staffing enquiry registered. A consultant will contact you shortly.",
            refCode,
            saved
        );
        return ResponseEntity.ok(response);
    }

    @PostMapping(value = "/cv-drop", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<ApiResponse<Enquiry>> submitCvDrop(
            @RequestParam("fullName") String fullName,
            @RequestParam("email") String email,
            @RequestParam("telephone") String telephone,
            @RequestParam(value = "preferredSector", defaultValue = "Care Homes") String preferredSector,
            @RequestParam(value = "targetRole", required = false) String targetRole,
            @RequestParam(value = "preferredLocation", required = false) String preferredLocation,
            @RequestParam(value = "message", required = false) String message,
            @RequestParam(value = "privacyConsent", defaultValue = "false") boolean privacyConsent,
            @RequestParam("file") MultipartFile file) {

        if (fullName == null || fullName.trim().isEmpty()) {
            return ResponseEntity.badRequest().body(ApiResponse.error("Full name is required."));
        }
        if (email == null || !email.trim().toLowerCase().matches(EMAIL_PATTERN)) {
            return ResponseEntity.badRequest().body(ApiResponse.error("Valid email address is required."));
        }
        if (telephone == null || telephone.trim().isEmpty()) {
            return ResponseEntity.badRequest().body(ApiResponse.error("Telephone number is required."));
        }
        if (!privacyConsent) {
            return ResponseEntity.badRequest().body(ApiResponse.error("Please accept the UK GDPR privacy consent to submit."));
        }

        String rawName = file.getOriginalFilename() != null ? file.getOriginalFilename() : "cv.pdf";
        String sanitizedName = rawName.replaceAll("[^a-zA-Z0-9._-]", "_");

        String storageKey;
        try {
            storageKey = cvStorageService.store(file, "cvs");
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        } catch (IOException e) {
            return ResponseEntity.status(500).body(ApiResponse.error("Could not save CV file. Please try again."));
        }

        String refCode = newReferenceCode("LICHT-CAN-");
        Enquiry enquiry = new Enquiry();
        enquiry.setReferenceCode(refCode);
        enquiry.setType("CV_DROP");
        enquiry.setFullName(fullName.trim());
        enquiry.setEmail(email.trim().toLowerCase());
        enquiry.setTelephone(telephone.trim());
        enquiry.setSector(preferredSector);
        enquiry.setTargetRole(targetRole);
        enquiry.setPreferredLocation(preferredLocation);
        enquiry.setMessage(message);
        enquiry.setPrivacyConsent(privacyConsent);

        enquiry.setCvFileName(sanitizedName);
        enquiry.setCvFileUrl(storageKey);

        Enquiry saved = enquiryRepository.save(enquiry);
        ApiResponse<Enquiry> response = new ApiResponse<>(
            true,
            "CV received successfully. Our placement team will review your credentials.",
            refCode,
            saved
        );
        return ResponseEntity.ok(response);
    }
}
