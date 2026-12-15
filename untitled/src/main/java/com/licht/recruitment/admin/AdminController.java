package com.licht.recruitment.admin;

import com.licht.recruitment.common.ApiResponse;
import com.licht.recruitment.common.CvStorageService;
import com.licht.recruitment.common.EmailService;
import com.licht.recruitment.common.JwtService;
import com.licht.recruitment.employer.Employer;
import com.licht.recruitment.employer.EmployerDocument;
import com.licht.recruitment.employer.EmployerDocumentRepository;
import com.licht.recruitment.employer.EmployerRepository;
import com.licht.recruitment.candidate.Candidate;
import com.licht.recruitment.candidate.CandidateRepository;
import com.licht.recruitment.applications.Application;
import com.licht.recruitment.applications.ApplicationRepository;
import com.licht.recruitment.enquiries.Enquiry;
import com.licht.recruitment.enquiries.EnquiryRepository;
import com.licht.recruitment.jobs.Job;
import com.licht.recruitment.jobs.JobRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@RestController
@RequestMapping("/api/admin")
public class AdminController {

    private static final Set<String> ADMIN_APPLICATION_STATUSES = Set.of(
            "New", "Under Review", "Shortlisted", "Interview", "Selected", "Rejected",
            "Application Received", "Interview Scheduled", "Offer Extended", "Placed", "Declined");

    private static final Set<String> ADMIN_ENQUIRY_STATUSES = Set.of(
            "New", "In Progress", "Contacted", "Resolved", "Closed");

    private static final Set<String> ADMIN_JOB_STATUSES = Set.of("Active", "Paused", "Filled");

    @Autowired
    private EmployerRepository employerRepository;

    @Autowired
    private CandidateRepository candidateRepository;

    @Autowired
    private ApplicationRepository applicationRepository;

    @Autowired
    private EnquiryRepository enquiryRepository;

    @Autowired
    private JobRepository jobRepository;

    @Autowired
    private JwtService jwtService;

    @Autowired
    private CvStorageService cvStorageService;

    @Autowired
    private EmployerDocumentRepository documentRepository;

    @Autowired
    private EmailService emailService;

    private boolean verifyAdminAccess(String authHeader) {
        if (authHeader == null || authHeader.trim().isEmpty()) {
            return false;
        }
        JwtService.TokenClaims claims = jwtService.validateToken(authHeader);
        return claims != null && "ADMIN".equalsIgnoreCase(claims.getRole());
    }

    private <T> ResponseEntity<ApiResponse<T>> unauthorizedResponse() {
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                .body(ApiResponse.error("Unauthorized: Valid administrator authorization token is required."));
    }

    @GetMapping("/dashboard")
    public ResponseEntity<?> getDashboardSummary(
            @RequestHeader(value = "Authorization", required = false) String authHeader) {
        if (!verifyAdminAccess(authHeader)) return unauthorizedResponse();

        long totalJobSeekers = candidateRepository.count();
        long totalEmployerEnquiries = enquiryRepository.findByTypeOrderByCreatedAtDesc("EMPLOYER_STAFFING").size();
        long totalContactEnquiries = enquiryRepository.findByTypeOrderByCreatedAtDesc("CONTACT").size();
        List<Job> jobs = jobRepository.findAll();
        long activeJobs = jobs.stream().filter(j -> "Active".equalsIgnoreCase(j.getStatus())).count();
        List<Application> apps = applicationRepository.findAll();
        long pendingApplications = apps.stream()
                .filter(a -> {
                    String s = a.getStatus() != null ? a.getStatus() : "";
                    return !("Selected".equalsIgnoreCase(s) || "Placed".equalsIgnoreCase(s)
                            || "Rejected".equalsIgnoreCase(s) || "Declined".equalsIgnoreCase(s));
                })
                .count();
        List<Enquiry> recentEnquiries = enquiryRepository.findAll(Sort.by(Sort.Direction.DESC, "createdAt"));
        if (recentEnquiries.size() > 10) {
            recentEnquiries = recentEnquiries.subList(0, 10);
        }

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("totalJobSeekers", totalJobSeekers);
        summary.put("totalEmployerEnquiries", totalEmployerEnquiries);
        summary.put("totalContactEnquiries", totalContactEnquiries);
        summary.put("totalJobs", jobs.size());
        summary.put("activeJobs", activeJobs);
        summary.put("totalApplications", apps.size());
        summary.put("pendingApplications", pendingApplications);
        summary.put("recentEnquiries", recentEnquiries);
        return ResponseEntity.ok(summary);
    }

    @GetMapping("/employers")
    public ResponseEntity<?> getEmployers(
            @RequestParam(required = false) String status,
            @RequestHeader(value = "Authorization", required = false) String authHeader) {
        if (!verifyAdminAccess(authHeader)) return unauthorizedResponse();

        if (status != null && !status.isBlank() && !"all".equalsIgnoreCase(status)) {
            String formattedStatus = status.substring(0, 1).toUpperCase() + status.substring(1).toLowerCase();
            return ResponseEntity.ok(employerRepository.findByVerificationStatus(formattedStatus));
        }
        return ResponseEntity.ok(employerRepository.findAll());
    }

    @PatchMapping("/employers/{id}/approve")
    public ResponseEntity<?> approveEmployer(
            @PathVariable Long id,
            @RequestHeader(value = "Authorization", required = false) String authHeader) {
        if (!verifyAdminAccess(authHeader)) return unauthorizedResponse();

        Optional<Employer> empOpt = employerRepository.findById(id);
        if (empOpt.isEmpty()) return ResponseEntity.status(404).body(ApiResponse.error("Employer not found"));

        Employer emp = empOpt.get();
        emp.setVerificationStatus("Verified");
        emp.setDocumentsVerified(true);
        emp.setRejectionReason(null);
        employerRepository.save(emp);
        emailService.sendEmployerVerificationEmail(emp, true);

        return ResponseEntity.ok(ApiResponse.success("Employer approved and verified successfully", emp));
    }

    @PatchMapping("/employers/{id}/reject")
    public ResponseEntity<?> rejectEmployer(
            @PathVariable Long id,
            @RequestBody(required = false) Map<String, String> payload,
            @RequestHeader(value = "Authorization", required = false) String authHeader) {
        if (!verifyAdminAccess(authHeader)) return unauthorizedResponse();

        Optional<Employer> empOpt = employerRepository.findById(id);
        if (empOpt.isEmpty()) return ResponseEntity.status(404).body(ApiResponse.error("Employer not found"));

        Employer emp = empOpt.get();
        emp.setVerificationStatus("Rejected");
        emp.setDocumentsVerified(false);
        emp.setTokenVersion(emp.getTokenVersion() + 1);
        if (payload != null && payload.containsKey("reason")) {
            emp.setRejectionReason(payload.get("reason"));
        }
        employerRepository.save(emp);
        emailService.sendEmployerVerificationEmail(emp, false);

        return ResponseEntity.ok(ApiResponse.success("Employer status set to Rejected", emp));
    }

    @DeleteMapping("/employers/{id}")
    @Transactional
    public ResponseEntity<?> deleteEmployer(
            @PathVariable Long id,
            @RequestHeader(value = "Authorization", required = false) String authHeader) {
        if (!verifyAdminAccess(authHeader)) return unauthorizedResponse();

        if (!employerRepository.existsById(id)) {
            return ResponseEntity.status(404).body(ApiResponse.error("Employer not found"));
        }
        // Take the deleted employer's vacancies off the public board instead of leaving orphans live
        for (Job job : jobRepository.findByEmployerId(id)) {
            job.setStatus("Filled");
            jobRepository.save(job);
        }
        List<EmployerDocument> docs = documentRepository.findByEmployerId(id);
        for (EmployerDocument doc : docs) {
            cvStorageService.deleteQuietly(doc.getStorageKey());
        }
        documentRepository.deleteAll(docs);
        employerRepository.deleteById(id);
        return ResponseEntity.ok(ApiResponse.success("Employer deleted successfully", null));
    }

    @GetMapping("/employers/{id}/documents")
    public ResponseEntity<?> getEmployerDocuments(
            @PathVariable Long id,
            @RequestHeader(value = "Authorization", required = false) String authHeader) {
        if (!verifyAdminAccess(authHeader)) return unauthorizedResponse();
        return ResponseEntity.ok(documentRepository.findByEmployerId(id));
    }

    @GetMapping("/employers/{id}/documents/{docId}/file")
    public ResponseEntity<?> downloadEmployerDocument(
            @PathVariable Long id,
            @PathVariable Long docId,
            @RequestHeader(value = "Authorization", required = false) String authHeader) {
        if (!verifyAdminAccess(authHeader)) return unauthorizedResponse();

        Optional<EmployerDocument> doc = documentRepository.findByIdAndEmployerId(docId, id);
        if (doc.isEmpty()) return ResponseEntity.status(404).body(ApiResponse.error("Document not found"));
        return cvStorageService.download(doc.get().getStorageKey(), doc.get().getFileName());
    }

    @GetMapping("/jobs")
    public ResponseEntity<?> getAllJobs(
            @RequestHeader(value = "Authorization", required = false) String authHeader) {
        if (!verifyAdminAccess(authHeader)) return unauthorizedResponse();
        return ResponseEntity.ok(jobRepository.findAll(Sort.by(Sort.Direction.DESC, "id")));
    }

    @PostMapping("/jobs")
    @Transactional
    public ResponseEntity<?> createAdminJob(
            @RequestBody Map<String, Object> payload,
            @RequestHeader(value = "Authorization", required = false) String authHeader) {
        if (!verifyAdminAccess(authHeader)) return unauthorizedResponse();

        String title = strVal(payload.get("title"));
        String location = strVal(payload.get("location"));
        if (title.isEmpty() || location.isEmpty()) {
            return ResponseEntity.badRequest().body(ApiResponse.error("Job title and location are required."));
        }

        Job job = new Job();
        applyJobPayload(job, payload);
        if (job.getCode() == null || job.getCode().isBlank()) {
            job.setCode("LIC-" + UUID.randomUUID().toString().substring(0, 6).toUpperCase());
        }
        String requestedStatus = strVal(payload.get("status"));
        job.setStatus(ADMIN_JOB_STATUSES.contains(requestedStatus) ? requestedStatus : "Active");
        job.setPostedDate(LocalDate.now().toString());
        if (job.getCompanyName() == null || job.getCompanyName().isBlank()) {
            job.setCompanyName("LICHT Recruitment Partner");
        }

        Job saved = jobRepository.save(job);
        if ("Active".equalsIgnoreCase(saved.getStatus()) && saved.getSector() != null && !saved.getSector().isBlank()) {
            emailService.sendNewJobAlertToCandidates(saved, candidateRepository.findByTargetSectorIgnoreCase(saved.getSector().trim()));
        }
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.success("Job vacancy created successfully.", saved));
    }

    @PutMapping("/jobs/{id}")
    @Transactional
    public ResponseEntity<?> updateAdminJob(
            @PathVariable Long id,
            @RequestBody Map<String, Object> payload,
            @RequestHeader(value = "Authorization", required = false) String authHeader) {
        if (!verifyAdminAccess(authHeader)) return unauthorizedResponse();

        Optional<Job> jobOpt = jobRepository.findById(id);
        if (jobOpt.isEmpty()) return ResponseEntity.status(404).body(ApiResponse.error("Job vacancy not found."));

        String title = strVal(payload.get("title"));
        String location = strVal(payload.get("location"));
        if (title.isEmpty() || location.isEmpty()) {
            return ResponseEntity.badRequest().body(ApiResponse.error("Job title and location are required."));
        }

        Job job = jobOpt.get();
        applyJobPayload(job, payload);
        String requestedStatus = strVal(payload.get("status"));
        if (ADMIN_JOB_STATUSES.contains(requestedStatus)) {
            job.setStatus(requestedStatus);
        }

        Job saved = jobRepository.save(job);
        return ResponseEntity.ok(ApiResponse.success("Job vacancy updated successfully.", saved));
    }

    @PatchMapping("/jobs/{id}/status")
    @Transactional
    public ResponseEntity<?> updateAdminJobStatus(
            @PathVariable Long id,
            @RequestBody Map<String, String> payload,
            @RequestHeader(value = "Authorization", required = false) String authHeader) {
        if (!verifyAdminAccess(authHeader)) return unauthorizedResponse();

        Optional<Job> jobOpt = jobRepository.findById(id);
        if (jobOpt.isEmpty()) return ResponseEntity.status(404).body(ApiResponse.error("Job vacancy not found."));

        String status = payload != null ? payload.get("status") : null;
        if (status == null || !ADMIN_JOB_STATUSES.contains(status)) {
            return ResponseEntity.badRequest().body(ApiResponse.error("Status must be Active, Paused, or Filled."));
        }

        Job job = jobOpt.get();
        job.setStatus(status);
        Job saved = jobRepository.save(job);
        return ResponseEntity.ok(ApiResponse.success("Job status updated to " + status + ".", saved));
    }

    @DeleteMapping("/jobs/{id}")
    @Transactional
    public ResponseEntity<?> deleteAdminJob(
            @PathVariable Long id,
            @RequestHeader(value = "Authorization", required = false) String authHeader) {
        if (!verifyAdminAccess(authHeader)) return unauthorizedResponse();

        if (!jobRepository.existsById(id)) {
            return ResponseEntity.status(404).body(ApiResponse.error("Job vacancy not found."));
        }
        jobRepository.deleteById(id);
        return ResponseEntity.ok(ApiResponse.success("Job vacancy deleted.", null));
    }

    @GetMapping("/candidates")
    public ResponseEntity<?> getCandidates(
            @RequestHeader(value = "Authorization", required = false) String authHeader) {
        if (!verifyAdminAccess(authHeader)) return unauthorizedResponse();

        return ResponseEntity.ok(candidateRepository.findAll());
    }

    @GetMapping("/candidates/{id}/cv")
    public ResponseEntity<?> downloadCandidateCv(
            @PathVariable Long id,
            @RequestHeader(value = "Authorization", required = false) String authHeader) {
        if (!verifyAdminAccess(authHeader)) return unauthorizedResponse();

        Optional<Candidate> cand = candidateRepository.findById(id);
        if (cand.isEmpty()) return ResponseEntity.status(404).body(ApiResponse.error("Candidate not found"));
        return cvStorageService.download(cand.get().getSavedCvFileUrl(), cand.get().getSavedCvFileName());
    }

    @PatchMapping("/candidates/{id}/compliance")
    public ResponseEntity<?> updateCompliance(
            @PathVariable Long id,
            @RequestBody Map<String, Boolean> payload,
            @RequestHeader(value = "Authorization", required = false) String authHeader) {
        if (!verifyAdminAccess(authHeader)) return unauthorizedResponse();

        Optional<Candidate> candOpt = candidateRepository.findById(id);
        if (candOpt.isEmpty()) return ResponseEntity.status(404).body(ApiResponse.error("Candidate not found"));

        Candidate candidate = candOpt.get();
        if (payload.get("dbsVerified") != null) {
            candidate.setDbsVerified(payload.get("dbsVerified"));
        }
        if (payload.get("rightToWorkVerified") != null) {
            candidate.setRightToWorkVerified(payload.get("rightToWorkVerified"));
        }
        if (payload.get("nmcPinVerified") != null) {
            candidate.setNmcPinVerified(payload.get("nmcPinVerified"));
        }

        candidateRepository.save(candidate);
        return ResponseEntity.ok(ApiResponse.success("Candidate compliance checks updated", candidate));
    }

    @GetMapping("/applications")
    public ResponseEntity<?> getAllApplications(
            @RequestHeader(value = "Authorization", required = false) String authHeader) {
        if (!verifyAdminAccess(authHeader)) return unauthorizedResponse();

        List<Map<String, Object>> result = applicationRepository.findAll(Sort.by(Sort.Direction.DESC, "id"))
                .stream()
                .map(AdminController::toAdminApplicationMap)
                .toList();
        return ResponseEntity.ok(result);
    }

    @PatchMapping("/applications/{id}/status")
    @Transactional
    public ResponseEntity<?> updateApplicationStatus(
            @PathVariable Long id,
            @RequestBody Map<String, String> payload,
            @RequestHeader(value = "Authorization", required = false) String authHeader) {
        if (!verifyAdminAccess(authHeader)) return unauthorizedResponse();

        Optional<Application> appOpt = applicationRepository.findById(id);
        if (appOpt.isEmpty()) return ResponseEntity.status(404).body(ApiResponse.error("Application not found"));

        String status = payload != null ? payload.get("status") : null;
        if (status == null || !ADMIN_APPLICATION_STATUSES.contains(status)) {
            return ResponseEntity.badRequest().body(ApiResponse.error("Invalid application status."));
        }
        Application app = appOpt.get();
        app.setStatus(status);
        if (payload.containsKey("adminRemarks")) {
            app.setAdminRemarks(payload.get("adminRemarks"));
        }
        Application saved = applicationRepository.save(app);

        Map<String, Object> data = toAdminApplicationMap(saved);
        data.put("inAppNotified", true);
        return ResponseEntity.ok(ApiResponse.success("Application status updated", data));
    }

    @PatchMapping("/applications/{id}/remarks")
    @Transactional
    public ResponseEntity<?> updateApplicationRemarks(
            @PathVariable Long id,
            @RequestBody Map<String, String> payload,
            @RequestHeader(value = "Authorization", required = false) String authHeader) {
        if (!verifyAdminAccess(authHeader)) return unauthorizedResponse();

        Optional<Application> appOpt = applicationRepository.findById(id);
        if (appOpt.isEmpty()) return ResponseEntity.status(404).body(ApiResponse.error("Application not found"));

        Application app = appOpt.get();
        app.setAdminRemarks(payload != null ? payload.get("adminRemarks") : null);
        Application saved = applicationRepository.save(app);
        return ResponseEntity.ok(ApiResponse.success("Internal remarks saved.", toAdminApplicationMap(saved)));
    }

    @PatchMapping("/enquiries/{id}")
    @Transactional
    public ResponseEntity<?> updateEnquiry(
            @PathVariable Long id,
            @RequestBody Map<String, String> payload,
            @RequestHeader(value = "Authorization", required = false) String authHeader) {
        if (!verifyAdminAccess(authHeader)) return unauthorizedResponse();

        Optional<Enquiry> enqOpt = enquiryRepository.findById(id);
        if (enqOpt.isEmpty()) return ResponseEntity.status(404).body(ApiResponse.error("Enquiry not found"));

        Enquiry enq = enqOpt.get();
        if (payload != null && payload.containsKey("status")) {
            String nextStatus = payload.get("status");
            if (nextStatus == null || !ADMIN_ENQUIRY_STATUSES.contains(nextStatus)) {
                return ResponseEntity.badRequest().body(ApiResponse.error("Invalid enquiry status."));
            }
            enq.setStatus(nextStatus);
        }
        if (payload != null && payload.containsKey("adminNotes")) {
            enq.setAdminNotes(payload.get("adminNotes"));
        }
        Enquiry saved = enquiryRepository.save(enq);
        return ResponseEntity.ok(ApiResponse.success("Enquiry updated successfully.", saved));
    }

    private static String strVal(Object v) {
        return v == null ? "" : v.toString().trim();
    }

    private static List<String> stringListVal(Object v) {
        List<String> out = new ArrayList<>();
        if (v instanceof List<?> items) {
            for (Object item : items) {
                String s = strVal(item);
                if (!s.isEmpty()) out.add(s);
            }
        } else if (v instanceof String s && !s.isBlank()) {
            for (String line : s.split("\\r?\\n")) {
                if (!line.trim().isEmpty()) out.add(line.trim());
            }
        }
        return out;
    }

    private static void applyJobPayload(Job job, Map<String, Object> payload) {
        job.setTitle(strVal(payload.get("title")));
        String sector = strVal(payload.get("sector"));
        job.setSector(!sector.isEmpty() ? sector : "Care homes");
        job.setLocation(strVal(payload.get("location")));
        String contract = strVal(payload.get("contract"));
        if (contract.isEmpty()) contract = strVal(payload.get("contractType"));
        job.setContract(!contract.isEmpty() ? contract : "Permanent");
        String type = strVal(payload.get("type"));
        job.setType(!type.isEmpty() ? type : job.getContract());
        String pay = strVal(payload.get("pay"));
        if (pay.isEmpty()) pay = strVal(payload.get("payRate"));
        job.setPay(!pay.isEmpty() ? pay : "Competitive");
        String workingPattern = strVal(payload.get("workingPattern"));
        job.setWorkingPattern(!workingPattern.isEmpty() ? workingPattern : "Full-time");
        String shift = strVal(payload.get("shift"));
        job.setShift(!shift.isEmpty() ? shift : job.getWorkingPattern());
        String companyName = strVal(payload.get("companyName"));
        if (!companyName.isEmpty()) job.setCompanyName(companyName);
        job.setSummary(strVal(payload.get("summary")));
        job.setRoleMeaning(strVal(payload.get("roleMeaning")));
        job.setBeforeYouApply(strVal(payload.get("beforeYouApply")));
        if (payload.containsKey("whatRoleInvolves")) {
            job.setWhatRoleInvolves(stringListVal(payload.get("whatRoleInvolves")));
        }
        if (payload.containsKey("whatYouBring")) {
            job.setWhatYouBring(stringListVal(payload.get("whatYouBring")));
        }
        if (payload.containsKey("urgentCover")) {
            job.setUrgentCover(Boolean.TRUE.equals(payload.get("urgentCover")));
        }
        String code = strVal(payload.get("code"));
        if (!code.isEmpty()) job.setCode(code);
    }

    private static Map<String, Object> toAdminApplicationMap(Application app) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", app.getId());
        m.put("candidateId", app.getCandidateId());
        m.put("candidateName", app.getCandidateName());
        m.put("candidateEmail", app.getCandidateEmail());
        m.put("candidatePhone", app.getCandidatePhone());
        m.put("candidateLocation", app.getCandidateLocation());
        m.put("dbsStatus", app.getDbsStatus());
        m.put("experienceYears", app.getExperienceYears());
        m.put("currentRole", app.getCurrentRole());
        m.put("jobId", app.getJobId());
        m.put("jobTitle", app.getJobTitle());
        m.put("companyName", app.getCompanyName());
        m.put("sector", app.getSector());
        m.put("location", app.getLocation());
        m.put("contractType", app.getContractType());
        m.put("pay", app.getPay());
        m.put("employerId", app.getEmployerId());
        m.put("status", app.getStatus());
        m.put("cvUsed", app.getCvUsed());
        m.put("notes", app.getNotes());
        m.put("adminRemarks", app.getAdminRemarks());
        m.put("interviewSlots", app.getInterviewSlots());
        m.put("interviewMode", app.getInterviewMode());
        m.put("interviewLocation", app.getInterviewLocation());
        m.put("interviewDetails", app.getInterviewDetails());
        m.put("matchScore", app.getMatchScore());
        m.put("appliedDate", app.getAppliedDate());
        return m;
    }

    @GetMapping("/enquiries")
    public ResponseEntity<?> getEnquiries(
            @RequestParam(required = false) String type,
            @RequestHeader(value = "Authorization", required = false) String authHeader) {
        if (!verifyAdminAccess(authHeader)) return unauthorizedResponse();

        if (type != null && !type.isBlank()) {
            return ResponseEntity.ok(enquiryRepository.findByTypeOrderByCreatedAtDesc(type.toUpperCase()));
        }
        List<Enquiry> all = enquiryRepository.findAll(Sort.by(Sort.Direction.DESC, "createdAt"));
        return ResponseEntity.ok(all);
    }

    @GetMapping("/enquiries/{id}/cv")
    public ResponseEntity<?> downloadEnquiryCv(
            @PathVariable Long id,
            @RequestHeader(value = "Authorization", required = false) String authHeader) {
        if (!verifyAdminAccess(authHeader)) return unauthorizedResponse();

        Optional<Enquiry> enq = enquiryRepository.findById(id);
        if (enq.isEmpty()) return ResponseEntity.status(404).body(ApiResponse.error("Enquiry not found"));
        return cvStorageService.download(enq.get().getCvFileUrl(), enq.get().getCvFileName());
    }
}
