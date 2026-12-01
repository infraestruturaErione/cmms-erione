package com.grash.controller;


import com.grash.advancedsearch.FilterField;
import com.grash.advancedsearch.SearchCriteria;
import com.grash.dto.FilePatchDTO;
import com.grash.dto.FileCleanupRequestDTO;
import com.grash.dto.FileCleanupResponseDTO;
import com.grash.dto.FileShowDTO;
import com.grash.dto.SuccessResponse;
import com.grash.dto.license.LicenseEntitlement;
import com.grash.exception.CustomException;
import com.grash.factory.StorageServiceFactory;
import com.grash.mapper.FileMapper;
import com.grash.mapper.CommentMapper;
import com.grash.model.File;
import com.grash.model.Comment;
import com.grash.model.User;
import com.grash.model.RequestPortal;
import com.grash.model.Task;
import com.grash.model.WorkOrder;
import com.grash.model.enums.*;
import com.grash.service.FileService;
import com.grash.service.CommentService;
import com.grash.service.LicenseService;
import com.grash.service.RateLimiterService;
import com.grash.service.RequestPortalService;
import com.grash.service.StorageService;
import com.grash.service.TaskService;
import com.grash.service.UserService;
import com.grash.service.WorkOrderService;
import com.grash.utils.Helper;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;

import java.util.*;
import java.util.stream.Collectors;


@RestController
@Tag(name = "Files", description = "Operations on files")
@RequestMapping("/files")
@RequiredArgsConstructor
@Slf4j
public class FileController {
    private final StorageServiceFactory storageServiceFactory;
    private final FileService fileService;
    private final UserService userService;
    private final TaskService taskService;
    private final WorkOrderService workOrderService;
    private final FileMapper fileMapper;
    private final LicenseService licenseService;
    private final RequestPortalService requestPortalService;
    private final RateLimiterService rateLimiterService;
    private final com.grash.repository.CommentRepository commentRepository;
    private CommentService commentService;
    private CommentMapper commentMapper;

    @Autowired
    public void setCompletedEvidenceDependencies(CommentService commentService, CommentMapper commentMapper) {
        this.commentService = commentService;
        this.commentMapper = commentMapper;
    }

    private void checkOperationalFileWrite(File file, User user) {
        if (file.getTask() != null) validateTaskAccess(file.getTask(), user);
        commentRepository.findByFiles_IdAndContentStartingWith(file.getId(), "[Relato em campo]").stream()
                .map(comment -> comment.getWorkOrder().getId()).distinct().sorted()
                .forEach(id -> workOrderService.checkOperationalWriteAccess(id, user));
    }

    @PostMapping(value = "/upload", produces = "application/json")
    @jakarta.transaction.Transactional
    public List<FileShowDTO> handleFileUpload(@Parameter(description = "Files to upload") @RequestParam("files") MultipartFile[] filesReq,
                                              @Parameter(description = "Folder path to store files") @RequestParam(
                                                      "folder") String folder,
                                              @Parameter(description = "Whether files should be hidden (true/false)") @RequestParam("hidden") String hidden, HttpServletRequest req,
                                              @Parameter(description = "Type of file") @RequestParam("type") FileType fileType,
                                              @Parameter(description = "Optional task ID to associate files with") @RequestParam(value = "taskId", required = false) Integer taskId) {
        if (!licenseService.hasEntitlement(LicenseEntitlement.FILE_ATTACHMENTS))
            throw new CustomException("You need a license to add a file", HttpStatus.FORBIDDEN);
        User user = userService.whoami(req);
        if (user.getRole().getCreatePermissions().contains(PermissionEntity.FILES) &&
                user.getCompany().getSubscription().getSubscriptionPlan().getFeatures().contains(PlanFeatures.FILE)) {
            // Valida todos os arquivos ANTES de enviar qualquer um: evita que um
            // arquivo invalido no meio do lote deixe os anteriores ja enviados
            // orfaos no banco/storage (sem serem retornados pro cliente).
            Arrays.asList(filesReq).forEach(fileReq -> validateFileForUpload(fileReq, fileType));

            Task associatedTask = null;
            if (taskId != null) {
                associatedTask = taskService.findById(taskId.longValue())
                        .orElseThrow(() -> new CustomException("Task not found", HttpStatus.NOT_FOUND));
                validateTaskAccess(associatedTask, user);
            }

            List<File> result = new ArrayList<>();
            List<String> uploadedPaths = new ArrayList<>();
            Task finalAssociatedTask = associatedTask;
            String safeFolder = "company " + user.getCompany().getId();
            StorageService storageService = storageServiceFactory.getStorageService();
            try {
                for (MultipartFile fileReq : filesReq) {
                    String filePath = storageService.upload(fileReq, safeFolder);
                    uploadedPaths.add(filePath);
                    result.add(fileService.create(new File(fileReq.getOriginalFilename(), filePath, fileType,
                            finalAssociatedTask, hidden.equals("true"))));
                }
                return result.stream().map(fileMapper::toShowDto).collect(Collectors.toList());
            } catch (RuntimeException uploadFailure) {
                rollbackCreatedUploads(result, uploadedPaths, storageService, uploadFailure);
                throw uploadFailure;
            }
        } else throw new CustomException("Access Denied", HttpStatus.FORBIDDEN);
    }

    @PostMapping(value = "/upload/work-order/{workOrderId}/completed-evidence", produces = "application/json")
    @PreAuthorize("hasRole('ROLE_CLIENT')")
    public com.grash.dto.comment.CommentShowDTO uploadCompletedWorkOrderEvidence(
            @PathVariable Long workOrderId,
            @RequestParam("files") MultipartFile[] filesReq,
            HttpServletRequest req) {
        User user = userService.whoami(req);
        if (user.getRole() == null || !RoleCode.ADMIN.equals(user.getRole().getCode())) {
            throw new CustomException("Access denied", HttpStatus.FORBIDDEN);
        }
        WorkOrder workOrder = workOrderService.checkAccessToWorkOrderId(workOrderId, user);
        if (workOrder.getStatus() != Status.COMPLETE) {
            throw new CustomException("Work order must be completed", HttpStatus.CONFLICT);
        }
        if (!licenseService.hasEntitlement(LicenseEntitlement.FILE_ATTACHMENTS)
                || !user.getRole().getCreatePermissions().contains(PermissionEntity.FILES)
                || !user.getCompany().getSubscription().getSubscriptionPlan().getFeatures().contains(PlanFeatures.FILE)) {
            throw new CustomException("Access Denied", HttpStatus.FORBIDDEN);
        }
        if (filesReq == null || filesReq.length == 0 || filesReq.length > 10) {
            throw new CustomException("Select between 1 and 10 images", HttpStatus.BAD_REQUEST);
        }
        Arrays.asList(filesReq).forEach(fileReq -> validateFileForUpload(fileReq, FileType.IMAGE));

        List<File> createdFiles = new ArrayList<>();
        List<String> uploadedPaths = new ArrayList<>();
        StorageService storageService = storageServiceFactory.getStorageService();
        String folder = "company " + user.getCompany().getId();
        try {
            for (MultipartFile fileReq : filesReq) {
                String filePath = storageService.upload(fileReq, folder);
                uploadedPaths.add(filePath);
                createdFiles.add(fileService.create(new File(
                        fileReq.getOriginalFilename(), filePath, FileType.IMAGE, null, false)));
            }
            Comment comment = commentService.createCompletedEvidence(
                    workOrderId, createdFiles.stream().map(File::getId).toList(), user);
            return commentMapper.toShowDto(comment);
        } catch (RuntimeException failure) {
            rollbackCreatedUploads(createdFiles, uploadedPaths, storageService, failure);
            throw failure;
        }
    }

    private void rollbackCreatedUploads(List<File> createdFiles, List<String> uploadedPaths,
                                        StorageService storageService, RuntimeException uploadFailure) {
        Set<String> pathsSafeToDelete = new LinkedHashSet<>(uploadedPaths);

        for (File createdFile : createdFiles) {
            if (createdFile.getId() == null) {
                pathsSafeToDelete.remove(createdFile.getPath());
                continue;
            }
            try {
                fileService.delete(createdFile.getId());
            } catch (RuntimeException cleanupFailure) {
                // Preserve the object if its DB row could not be removed, avoiding a
                // persisted File that points to content already deleted from storage.
                pathsSafeToDelete.remove(createdFile.getPath());
                uploadFailure.addSuppressed(cleanupFailure);
                log.warn("Failed to roll back File {} after upload failure", createdFile.getId(), cleanupFailure);
            }
        }

        for (String uploadedPath : pathsSafeToDelete) {
            try {
                storageService.delete(uploadedPath);
            } catch (RuntimeException cleanupFailure) {
                uploadFailure.addSuppressed(cleanupFailure);
                log.warn("Failed to roll back storage object after upload failure: {}", uploadedPath,
                        cleanupFailure);
            }
        }
    }

    @PostMapping(value = "/cleanup-unused", produces = "application/json")
    @PreAuthorize("isAuthenticated()")
    public FileCleanupResponseDTO cleanupUnused(@Valid @RequestBody FileCleanupRequestDTO cleanupRequest,
                                                HttpServletRequest req) {
        User user = userService.whoami(req);
        List<Long> removed = new ArrayList<>();
        List<FileCleanupResponseDTO.SkippedFile> skipped = new ArrayList<>();
        StorageService storageService = storageServiceFactory.getStorageService();

        for (Long fileId : new LinkedHashSet<>(cleanupRequest.getFileIds())) {
            FileService.CleanupOutcome outcome = fileService.cleanupUnused(
                    fileId, user.getCompany().getId(), user.getId());
            if (!outcome.removed()) {
                skipped.add(new FileCleanupResponseDTO.SkippedFile(fileId, outcome.skipReason()));
                continue;
            }

            removed.add(fileId);
            try {
                // cleanupUnused committed the DB deletion before this storage
                // operation. If storage fails, keep the safer storage orphan
                // and never recreate a File row that could become referenced.
                storageService.delete(outcome.path());
            } catch (RuntimeException storageFailure) {
                log.warn("File {} was removed from the database, but its storage object could not be removed",
                        fileId, storageFailure);
            }
        }

        return new FileCleanupResponseDTO(removed, skipped);
    }

    private void validateTaskAccess(Task task, User user) {
        if (task.getWorkOrder() != null) {
            WorkOrder workOrder = workOrderService.checkOperationalWriteAccess(task.getWorkOrder().getId(), user);
            if (!workOrder.canBeEditedBy(user)) {
                throw new CustomException("Access denied", HttpStatus.FORBIDDEN);
            }
            return;
        }
        if (task.getCompany() == null || !task.getCompany().getId().equals(user.getCompany().getId())
                || task.getPreventiveMaintenance() != null
                && !task.getPreventiveMaintenance().canBeEditedBy(user)) {
            throw new CustomException("Access denied", HttpStatus.FORBIDDEN);
        }
    }

    private static final Map<String, byte[]> IMAGE_MAGIC_BYTES = new LinkedHashMap<String, byte[]>() {{
        put("JPEG", new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF});
        put("PNG", new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47});
        put("GIF", new byte[]{0x47, 0x49, 0x46, 0x38});
        put("BMP", new byte[]{0x42, 0x4D});
        put("WEBP_RIFF", new byte[]{0x52, 0x49, 0x46, 0x46});
    }};

    // Bloqueado pra QUALQUER tipo de upload (nao so IMAGE) - anexo administrativo
    // (type=OTHER) tambem passa por aqui e nao tinha nenhuma validacao de
    // conteudo antes, so a de imagem. Extensao continua sendo o sinal mais
    // pratico pra executavel/script disfarcado; nao tentamos cobrir todo tipo
    // de documento legitimo (pdf, docx, xlsx, etc. continuam livres).
    private static final Set<String> DANGEROUS_EXTENSIONS = Set.of(
            "exe", "dll", "bat", "cmd", "com", "scr", "msi", "msp", "jar", "sh", "ps1", "psm1",
            "vbs", "vbe", "js", "jse", "wsf", "wsh", "app", "apk", "deb", "rpm", "gadget"
    );

    private void validateFileForUpload(MultipartFile fileReq, FileType fileType) {
        if (fileReq == null || fileReq.isEmpty()) {
            throw new CustomException("Arquivo vazio ou inválido: " + (fileReq == null ? "" :
                    fileReq.getOriginalFilename()), HttpStatus.BAD_REQUEST);
        }
        String originalName = fileReq.getOriginalFilename();
        String extension = originalName != null && originalName.contains(".")
                ? originalName.substring(originalName.lastIndexOf('.') + 1).toLowerCase()
                : "";
        if (DANGEROUS_EXTENSIONS.contains(extension)) {
            throw new CustomException("Tipo de arquivo não permitido: \"" + originalName + "\".",
                    HttpStatus.BAD_REQUEST);
        }
        if (fileType == FileType.IMAGE) {
            byte[] header;
            try (java.io.InputStream inputStream = fileReq.getInputStream()) {
                header = inputStream.readNBytes(12);
            } catch (Exception e) {
                throw new CustomException("Não foi possível ler o arquivo: " + fileReq.getOriginalFilename(),
                        HttpStatus.BAD_REQUEST);
            }
            boolean matchesKnownImage = IMAGE_MAGIC_BYTES.values().stream()
                    .anyMatch(signature -> startsWith(header, signature));
            if (!matchesKnownImage) {
                throw new CustomException("O arquivo \"" + fileReq.getOriginalFilename() + "\" não é uma imagem " +
                        "válida.", HttpStatus.BAD_REQUEST);
            }
        }
    }

    private static boolean startsWith(byte[] data, byte[] prefix) {
        if (data.length < prefix.length) return false;
        for (int i = 0; i < prefix.length; i++) {
            if (data[i] != prefix[i]) return false;
        }
        return true;
    }

    @PostMapping(value = "/upload/request-portal/{uuid}", produces = "application/json")
    public ResponseEntity<List<FileShowDTO>> uploadToRequestPortal(@Parameter(description = "Request portal UUID") @PathVariable("uuid") String uuid,
                                                                   @Parameter(description = "Files to upload") @RequestParam("files") MultipartFile[] filesReq,
                                                                   @Parameter(description = "Type of file") @RequestParam("type") FileType fileType,
                                                                   HttpServletRequest req) {
        String clientIp = Helper.extractClientIp(req);
        if (!rateLimiterService.resolveFileUploadBucket(clientIp).tryConsume(1)) {
            throw new CustomException("Rate limit exceeded. Try again later.", HttpStatus.TOO_MANY_REQUESTS);
        }

        RequestPortal requestPortal = requestPortalService.findByUuidByUser(uuid).orElseThrow(() -> new CustomException(
                "Request Portal not found", HttpStatus.NOT_FOUND));

        String folder = "company " + requestPortal.getCompany().getId() + "/request-portal/" + requestPortal.getUuid();

        Collection<File> result = new ArrayList<>();
        Arrays.asList(filesReq).forEach(fileReq -> {
            String filePath = storageServiceFactory.getStorageService().upload(fileReq, folder);
            File file = new File(fileReq.getOriginalFilename(), filePath, fileType, null, true);
            file.setCompany(requestPortal.getCompany());
            result.add(fileService.create(file));
        });
        List<FileShowDTO> response = result.stream().map(fileMapper::toShowDto).collect(Collectors.toList());
        return ResponseEntity.ok(response);
    }

    @PostMapping("/search")
    @PreAuthorize("permitAll()")
    public ResponseEntity<Page<FileShowDTO>> search(@Parameter(description = "Search criteria for filtering files") @RequestBody SearchCriteria searchCriteria,
                                                    HttpServletRequest req) {
        User user = userService.whoami(req);
        if (user.getRole().getRoleType().equals(RoleType.ROLE_CLIENT)) {
            if (user.getRole().getViewPermissions().contains(PermissionEntity.FILES)) {
                searchCriteria.filterCompany(user);
                boolean canViewOthers = user.getRole().getViewOtherPermissions().contains(PermissionEntity.FILES);
                if (!canViewOthers) {
                    searchCriteria.filterCreatedBy(user);
                }
                searchCriteria.getFilterFields().add(FilterField.builder()
                        .field("hidden")
                        .value(false)
                        .operation("eq")
                        .values(new ArrayList<>())
                        .alternatives(new ArrayList<>()).build());
            } else throw new CustomException("Access Denied", HttpStatus.FORBIDDEN);
        }
        return ResponseEntity.ok(fileService.findBySearchCriteria(searchCriteria).map(fileMapper::toShowDto));
    }

    @GetMapping("/{id}")
    @PreAuthorize("permitAll()")

    public FileShowDTO getById(@PathVariable("id") Long id, HttpServletRequest req) {
        User user = userService.whoami(req);
        Optional<File> optionalFile = fileService.findById(id);
        if (optionalFile.isPresent()) {
            File savedFile = optionalFile.get();
            if (user.getRole().getViewPermissions().contains(PermissionEntity.FILES) &&
                    (user.getRole().getViewOtherPermissions().contains(PermissionEntity.FILES) || savedFile.getCreatedBy().equals(user.getId()))) {
                return fileMapper.toShowDto(savedFile);
            } else throw new CustomException("Access denied", HttpStatus.FORBIDDEN);
        } else throw new CustomException("Not found", HttpStatus.NOT_FOUND);
    }

    @PatchMapping("/{id}")
    @PreAuthorize("hasRole('ROLE_CLIENT')")
    @jakarta.transaction.Transactional

    public FileShowDTO patch(@Parameter(description = "File fields to update") @Valid @RequestBody FilePatchDTO file,
                             @PathVariable("id") Long id,
                             HttpServletRequest req) {
        User user = userService.whoami(req);
        Optional<File> optionalFile = fileService.findById(id);

        if (optionalFile.isPresent()) {
            File savedFile = optionalFile.get();
            if (user.getRole().getEditOtherPermissions().contains(PermissionEntity.FILES) || savedFile.getCreatedBy().equals(user.getId())) {
                checkOperationalFileWrite(savedFile, user);
                savedFile.setName(file.getName());
                return fileMapper.toShowDto(fileService.update(savedFile));
            } else throw new CustomException("Forbidden", HttpStatus.FORBIDDEN);
        } else throw new CustomException("File not found", HttpStatus.NOT_FOUND);
    }

    @DeleteMapping("/{id}")
    @PreAuthorize("hasRole('ROLE_CLIENT')")
    @jakarta.transaction.Transactional

    public ResponseEntity<SuccessResponse> delete(@PathVariable("id") Long id, HttpServletRequest req) {
        User user = userService.whoami(req);

        Optional<File> optionalFile = fileService.findById(id);
        if (optionalFile.isPresent()) {
            File savedFile = optionalFile.get();
            if (user.getId().equals(savedFile.getCreatedBy())
                    || user.getRole().getDeleteOtherPermissions().contains(PermissionEntity.FILES)) {
                checkOperationalFileWrite(savedFile, user);
                fileService.delete(id);
                return new ResponseEntity<>(new SuccessResponse(true, "Deleted successfully"),
                        HttpStatus.OK);
            } else throw new CustomException("Forbidden", HttpStatus.FORBIDDEN);
        } else throw new CustomException("File not found", HttpStatus.NOT_FOUND);
    }

//    @GetMapping("/download/tos")
//    public byte[] downloadTOS() {
//        return storageServiceFactory.getStorageService().download("terms and privacy/Atlas CMMS Terms of service
//        .pdf");
//    }
//
//    @GetMapping("/download/privacy-policy")
//    public byte[] downloadPrivacyPolicy() {
//        return storageServiceFactory.getStorageService().download("terms and privacy/Atlas CMMS privacy policy.pdf");
//    }
}


