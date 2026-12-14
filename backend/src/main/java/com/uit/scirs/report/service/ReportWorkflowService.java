package com.uit.scirs.report.service;

import com.uit.scirs.audit.entity.AuditAction;
import com.uit.scirs.audit.service.AuditService;
import com.uit.scirs.common.config.CacheConfig;
import com.uit.scirs.common.exception.BusinessRuleException;
import com.uit.scirs.common.exception.InvalidStatusTransitionException;
import com.uit.scirs.common.exception.ResourceNotFoundException;
import com.uit.scirs.common.security.CurrentUser;
import com.uit.scirs.notification.service.NotificationService;
import com.uit.scirs.department.entity.Department;
import com.uit.scirs.department.repository.DepartmentRepository;
import com.uit.scirs.report.dto.AiTriageResultDTO;
import com.uit.scirs.report.dto.OverrideAiDecisionDTO;
import com.uit.scirs.report.dto.ReportDTO;
import com.uit.scirs.report.dto.UpdateReportPriorityDTO;
import com.uit.scirs.report.dto.UpdateReportStatusDTO;
import com.uit.scirs.report.entity.AiTriageDecision;
import com.uit.scirs.report.entity.ImageType;
import com.uit.scirs.report.entity.Report;
import com.uit.scirs.report.entity.ReportPriority;
import com.uit.scirs.report.entity.ReportStatus;
import com.uit.scirs.report.mapper.ReportMapper;
import com.uit.scirs.report.repository.ReportImageRepository;
import com.uit.scirs.report.repository.ReportConfirmationRepository;
import com.uit.scirs.report.repository.ReportRepository;
import com.uit.scirs.score.entity.PointReason;
import com.uit.scirs.score.service.ScoreService;
import com.uit.scirs.user.entity.RoleName;
import com.uit.scirs.user.entity.User;
import com.uit.scirs.user.repository.UserRepository;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Caching;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The only place {@code report.status} is mutated (see code-standards.md's
 * anti-pattern rule) — every transition here writes history, awards points
 * where the scoring rules apply, and notifies the reporter.
 */
@Service
public class ReportWorkflowService {

    // Transitions reachable via /status. PENDING_APPROVAL is deliberately
    // excluded — that source status can only be left via /approve or /reject,
    // which carry their own auto-routing / reason requirements.
    private static final Map<ReportStatus, Set<ReportStatus>> ALLOWED_STATUS_CHANGES = Map.of(
            ReportStatus.ASSIGNED, Set.of(ReportStatus.IN_PROGRESS, ReportStatus.RESOLVED),
            ReportStatus.IN_PROGRESS, Set.of(ReportStatus.RESOLVED),
            ReportStatus.RESOLVED, Set.of(ReportStatus.CLOSED, ReportStatus.IN_PROGRESS),
            ReportStatus.CLOSED, Set.of());

    private final ReportRepository reportRepository;
    private final ReportImageRepository reportImageRepository;
    private final UserRepository userRepository;
    private final ReportMapper reportMapper;
    private final StatusHistoryService statusHistoryService;
    private final ScoreService scoreService;
    private final NotificationService notificationService;
    private final PriorityService priorityService;
    private final AuditService auditService;
    private final DepartmentRepository departmentRepository;
    private final ReportConfirmationRepository reportConfirmationRepository;

    public ReportWorkflowService(ReportRepository reportRepository,
                                  ReportImageRepository reportImageRepository,
                                  UserRepository userRepository,
                                  ReportMapper reportMapper,
                                  StatusHistoryService statusHistoryService,
                                  ScoreService scoreService,
                                  NotificationService notificationService,
                                  PriorityService priorityService,
                                  AuditService auditService,
                                  DepartmentRepository departmentRepository,
                                  ReportConfirmationRepository reportConfirmationRepository) {
        this.reportRepository = reportRepository;
        this.reportImageRepository = reportImageRepository;
        this.userRepository = userRepository;
        this.reportMapper = reportMapper;
        this.statusHistoryService = statusHistoryService;
        this.scoreService = scoreService;
        this.notificationService = notificationService;
        this.priorityService = priorityService;
        this.auditService = auditService;
        this.departmentRepository = departmentRepository;
        this.reportConfirmationRepository = reportConfirmationRepository;
    }

    /** "RPT-2026-0007 — Broken streetlight" — the target snapshot used in the audit trail. */
    private static String reportLabel(Report report) {
        return report.getReportCode() + " — " + report.getTitle();
    }

    // Newly visible on the public map (leaves PENDING_APPROVAL) and enters
    // the open-report bucket the department performance stats aggregate.
    @Caching(evict = {
            @CacheEvict(value = CacheConfig.PUBLIC_MAP, allEntries = true),
            @CacheEvict(value = CacheConfig.DEPT_STATS, allEntries = true)
    })
    @Transactional
    public ReportDTO approve(Long reportId, CurrentUser admin) {
        Report report = findEntity(reportId);
        if (report.getStatus() != ReportStatus.PENDING_APPROVAL) {
            throw new InvalidStatusTransitionException("Cannot approve a report in status " + report.getStatus());
        }

        User adminUser = findUser(admin.getId());
        ReportStatus oldStatus = report.getStatus();

        // An admin may have already routed this to a specific department while
        // it was still pending (see ReportAssignmentService#assign) — respect
        // that instead of stomping it with the category's default routing.
        if (report.getDepartment() == null) {
            report.setDepartment(report.getCategory().getDepartment());
        }
        report.setStatus(ReportStatus.ASSIGNED);
        report.setApprovedAt(LocalDateTime.now());
        report.setApprovedBy(adminUser);

        PriorityService.PriorityResult priorityResult =
                priorityService.calculate(report.getCategory(),
                        (int) Math.min(reportConfirmationRepository.countByReportId(report.getId()), Integer.MAX_VALUE),
                        report.getCreatedAt());
        if (!report.isPriorityOverridden()) {
            report.setPriority(priorityResult.priority());
        }
        report.setPriorityScore(priorityResult.score());

        Report saved = reportRepository.save(report);
        statusHistoryService.record(saved, oldStatus, ReportStatus.ASSIGNED, adminUser, null);
        scoreService.award(saved.getReporter(), PointReason.REPORT_APPROVED, saved);
        notificationService.notifyStatusChange(saved);
        auditService.record(AuditAction.REPORT_APPROVED, "REPORT", saved.getId(), reportLabel(saved),
                oldStatus + " → ASSIGNED · routed to " + saved.getDepartment().getName());

        return reportMapper.toDTO(saved);
    }

    // REJECTED reports were never on the public map (HIDDEN_FROM_CITIZENS)
    // and aren't counted in deptStats, but evict anyway so an admin who
    // rejects right after browsing the map doesn't see a stale pin flicker.
    @CacheEvict(value = CacheConfig.PUBLIC_MAP, allEntries = true)
    @Transactional
    public ReportDTO reject(Long reportId, String rejectionReason, CurrentUser admin) {
        Report report = findEntity(reportId);
        if (report.getStatus() != ReportStatus.PENDING_APPROVAL) {
            throw new InvalidStatusTransitionException("Cannot reject a report in status " + report.getStatus());
        }

        User adminUser = findUser(admin.getId());
        ReportStatus oldStatus = report.getStatus();

        report.setStatus(ReportStatus.REJECTED);
        report.setRejectionReason(rejectionReason);

        Report saved = reportRepository.save(report);
        statusHistoryService.record(saved, oldStatus, ReportStatus.REJECTED, adminUser, rejectionReason);
        scoreService.award(saved.getReporter(), PointReason.REPORT_REJECTED, saved);
        notificationService.notifyStatusChange(saved);
        auditService.record(AuditAction.REPORT_REJECTED, "REPORT", saved.getId(), reportLabel(saved),
                rejectionReason != null && !rejectionReason.isBlank()
                        ? oldStatus + " → REJECTED · Reason: " + rejectionReason
                        : oldStatus + " → REJECTED");

        return reportMapper.toDTO(saved);
    }

    // Every reachable transition here changes either the map pin's status
    // color or the open/resolved bucket deptStats aggregates over.
    @Caching(evict = {
            @CacheEvict(value = CacheConfig.PUBLIC_MAP, allEntries = true),
            @CacheEvict(value = CacheConfig.DEPT_STATS, allEntries = true)
    })
    @Transactional
    public ReportDTO changeStatus(Long reportId, UpdateReportStatusDTO dto, CurrentUser currentUser) {
        Report report = findEntity(reportId);
        assertStaffOwnsDepartment(report, currentUser);

        ReportStatus newStatus = parseStatus(dto.getStatus());
        ReportStatus oldStatus = report.getStatus();

        Set<ReportStatus> allowed = ALLOWED_STATUS_CHANGES.getOrDefault(oldStatus, Set.of());
        if (!allowed.contains(newStatus)) {
            throw new InvalidStatusTransitionException("Cannot change status from " + oldStatus + " to " + newStatus);
        }

        if (newStatus == ReportStatus.RESOLVED
                && reportImageRepository.findByReportIdAndImageType(reportId, ImageType.RESOLUTION_PHOTO).isEmpty()) {
            throw new BusinessRuleException(
                    "At least one completion photo is required before a report can be marked resolved.");
        }

        User changedBy = findUser(currentUser.getId());
        report.setStatus(newStatus);

        if (newStatus == ReportStatus.IN_PROGRESS
                && report.getAssignedStaff() == null
                && currentUser.getRole() == RoleName.STAFF) {
            report.setAssignedStaff(changedBy);
        }

        if (newStatus == ReportStatus.RESOLVED) {
            report.setResolvedAt(LocalDateTime.now());
        } else if (newStatus == ReportStatus.CLOSED) {
            report.setClosedAt(LocalDateTime.now());
        } else if (oldStatus == ReportStatus.RESOLVED && newStatus == ReportStatus.IN_PROGRESS) {
            report.setResolvedAt(null);
            report.setClosedAt(null);
        }

        Report saved = reportRepository.save(report);
        statusHistoryService.record(saved, oldStatus, newStatus, changedBy, dto.getRemarks());

        if (newStatus == ReportStatus.RESOLVED) {
            scoreService.award(saved.getReporter(), PointReason.REPORT_RESOLVED, saved);
        }

        notificationService.notifyStatusChange(saved);
        auditService.record(AuditAction.REPORT_STATUS_CHANGED, "REPORT", saved.getId(), reportLabel(saved),
                dto.getRemarks() != null && !dto.getRemarks().isBlank()
                        ? oldStatus + " → " + newStatus + " · " + dto.getRemarks()
                        : oldStatus + " → " + newStatus);

        return reportMapper.toDTO(saved);
    }

    // Priority is rendered on the public map pins too.
    @CacheEvict(value = CacheConfig.PUBLIC_MAP, allEntries = true)
    @Transactional
    public ReportDTO updatePriority(Long reportId, UpdateReportPriorityDTO dto, CurrentUser currentUser) {
        Report report = findEntity(reportId);
        assertStaffOwnsDepartment(report, currentUser);

        ReportPriority newPriority = parsePriority(dto.getPriority());
        ReportPriority oldPriority = report.getPriority();
        report.setPriority(newPriority);
        report.setPriorityOverridden(true);
        Report saved = reportRepository.save(report);
        auditService.record(AuditAction.REPORT_PRIORITY_CHANGED, "REPORT", saved.getId(), reportLabel(saved),
                (oldPriority != null ? oldPriority : "—") + " → " + newPriority);
        return reportMapper.toDTO(saved);
    }

    @Caching(evict = {
            @CacheEvict(value = CacheConfig.PUBLIC_MAP, allEntries = true),
            @CacheEvict(value = CacheConfig.DEPT_STATS, allEntries = true)
    })
    @Transactional
    public ReportDTO autoApproveByAi(Report report, AiTriageResultDTO aiResult) {
        if (report.getStatus() != ReportStatus.PENDING_APPROVAL) {
            return reportMapper.toDTO(report);
        }

        ReportStatus oldStatus = report.getStatus();
        if (report.getDepartment() == null && report.getCategory() != null) {
            report.setDepartment(report.getCategory().getDepartment());
        }
        report.setStatus(ReportStatus.ASSIGNED);
        report.setApprovedAt(LocalDateTime.now());
        report.setAiConfidenceScore(aiResult.getConfidenceScore());
        report.setAiTriageDecision(AiTriageDecision.AUTO_ROUTED);
        report.setAiImageQuality(aiResult.getImageQuality());
        report.setAiReasoning(aiResult.getReasoning());
        report.setAiFlags(String.join(",", aiResult.getFlags()));
        report.setAiTriaged(true);

        PriorityService.PriorityResult priorityResult =
                priorityService.calculate(report.getCategory(),
                        (int) Math.min(reportConfirmationRepository.countByReportId(report.getId()), Integer.MAX_VALUE),
                        report.getCreatedAt());
        if (!report.isPriorityOverridden()) {
            report.setPriority(priorityResult.priority());
        }
        report.setPriorityScore(priorityResult.score());

        User systemAdmin = userRepository.findByEmail("admin@scirs.gov")
                .or(() -> userRepository.findByRoleName(RoleName.ADMIN).stream().findFirst())
                .or(() -> Optional.ofNullable(report.getReporter()))
                .or(() -> userRepository.findAll().stream().findFirst())
                .orElse(null);
        if (systemAdmin != null) {
            report.setApprovedBy(systemAdmin);
        }

        Report saved = reportRepository.save(report);
        User actor = systemAdmin != null ? systemAdmin : saved.getReporter();
        if (actor != null) {
            statusHistoryService.record(saved, oldStatus, ReportStatus.ASSIGNED, actor,
                    "Auto-approved & routed by AI Triage Engine (" + aiResult.getConfidenceScore() + "% confidence)");
        }
        scoreService.award(saved.getReporter(), PointReason.REPORT_APPROVED, saved);
        notificationService.notifyStatusChange(saved);
        auditService.record(AuditAction.REPORT_APPROVED, "REPORT", saved.getId(), reportLabel(saved),
                "Auto-routed by AI to " + (saved.getDepartment() != null ? saved.getDepartment().getName() : "Department")
                        + " · Confidence: " + aiResult.getConfidenceScore() + "% · " + aiResult.getReasoning());

        return reportMapper.toDTO(saved);
    }

    @Transactional
    public ReportDTO recordAiTriageAssessment(Report report, AiTriageResultDTO aiResult) {
        report.setAiConfidenceScore(aiResult.getConfidenceScore());
        report.setAiTriageDecision(aiResult.getDecision());
        report.setAiImageQuality(aiResult.getImageQuality());
        report.setAiReasoning(aiResult.getReasoning());
        report.setAiFlags(String.join(",", aiResult.getFlags()));
        report.setAiTriaged(true);
        Report saved = reportRepository.save(report);
        return reportMapper.toDTO(saved);
    }

    @Caching(evict = {
            @CacheEvict(value = CacheConfig.PUBLIC_MAP, allEntries = true),
            @CacheEvict(value = CacheConfig.DEPT_STATS, allEntries = true)
    })
    @Transactional
    public ReportDTO overrideAiDecision(Long reportId, OverrideAiDecisionDTO dto, CurrentUser admin) {
        Report report = findEntity(reportId);
        Department newDept = departmentRepository.findById(dto.getNewDepartmentId())
                .orElseThrow(() -> new ResourceNotFoundException("Department not found with id: " + dto.getNewDepartmentId()));
        if (!newDept.isActive()) {
            throw new BusinessRuleException("Cannot reassign to an inactive department.");
        }

        Department oldDept = report.getDepartment();
        report.setDepartment(newDept);
        if (report.getAssignedStaff() != null
                && !newDept.getId().equals(report.getAssignedStaff().getDepartmentId())) {
            report.setAssignedStaff(null);
        }
        report.setAiTriageDecision(AiTriageDecision.MANUALLY_OVERRIDDEN);

        User adminUser = findUser(admin.getId());
        ReportStatus oldStatus = report.getStatus();

        if (report.getStatus() == ReportStatus.PENDING_APPROVAL) {
            report.setStatus(ReportStatus.ASSIGNED);
            report.setApprovedAt(LocalDateTime.now());
            report.setApprovedBy(adminUser);
            PriorityService.PriorityResult priorityResult =
                    priorityService.calculate(report.getCategory(),
                        (int) Math.min(reportConfirmationRepository.countByReportId(report.getId()), Integer.MAX_VALUE),
                        report.getCreatedAt());
            if (!report.isPriorityOverridden()) {
                report.setPriority(priorityResult.priority());
            }
            report.setPriorityScore(priorityResult.score());
            scoreService.award(report.getReporter(), PointReason.REPORT_APPROVED, report);
            notificationService.notifyStatusChange(report);
        }

        Report saved = reportRepository.save(report);

        String remarks = "AI routing overridden by " + adminUser.getFullName() + ": " + dto.getReason()
                + " (Rerouted from " + (oldDept != null ? oldDept.getName() : "Pending") + " to " + newDept.getName() + ")";
        statusHistoryService.record(saved, oldStatus, saved.getStatus(), adminUser, remarks);

        auditService.record(AuditAction.REPORT_ASSIGNED, "REPORT", saved.getId(), reportLabel(saved), remarks);

        return reportMapper.toDTO(saved);
    }

    /** Confirmations arrive after approval, so update the automatic priority then too. */
    @CacheEvict(value = CacheConfig.PUBLIC_MAP, allEntries = true)
    @Transactional
    public void refreshConfirmedPriority(Report report) {
        if (report.getStatus() != ReportStatus.ASSIGNED && report.getStatus() != ReportStatus.IN_PROGRESS) {
            return;
        }
        PriorityService.PriorityResult result = priorityService.calculate(report.getCategory(),
                (int) Math.min(reportConfirmationRepository.countByReportId(report.getId()), Integer.MAX_VALUE),
                report.getCreatedAt());
        // Confirmation can escalate urgency, but must not lower a manual override.
        if (report.getPriority() == null || result.priority().ordinal() > report.getPriority().ordinal()) {
            report.setPriority(result.priority());
        }
        report.setPriorityScore(result.score());
        reportRepository.save(report);
    }

    private ReportPriority parsePriority(String priority) {
        try {
            return ReportPriority.valueOf(priority);
        } catch (IllegalArgumentException ex) {
            throw new BusinessRuleException("Unknown report priority: " + priority);
        }
    }

    private void assertStaffOwnsDepartment(Report report, CurrentUser currentUser) {
        if (currentUser.getRole() == RoleName.STAFF) {
            Long staffDepartmentId = currentUser.getDepartmentId();
            Long reportDepartmentId = report.getDepartment() != null ? report.getDepartment().getId() : null;
            if (staffDepartmentId == null || !staffDepartmentId.equals(reportDepartmentId)) {
                throw new AccessDeniedException("This report belongs to another department.");
            }
        }
    }

    private ReportStatus parseStatus(String status) {
        try {
            return ReportStatus.valueOf(status);
        } catch (IllegalArgumentException ex) {
            throw new BusinessRuleException("Unknown report status: " + status);
        }
    }

    private Report findEntity(Long id) {
        return reportRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Report not found with id: " + id));
    }

    private User findUser(Long id) {
        return userRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("User not found with id: " + id));
    }
}
