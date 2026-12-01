package com.grash.service;

import com.grash.dto.comment.CommentCriteria;
import com.grash.dto.comment.CommentPatchDTO;
import com.grash.dto.comment.CommentPostDTO;
import com.grash.exception.CustomException;
import com.grash.factory.MailServiceFactory;
import com.grash.mapper.CommentMapper;
import com.grash.model.*;
import com.grash.model.enums.NotificationType;
import com.grash.model.enums.FileType;
import com.grash.repository.CommentRepository;
import com.grash.repository.UserRepository;
import com.grash.utils.Helper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.criteria.Predicate;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.MessageSource;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;
import java.util.stream.Collectors;
import java.util.stream.Stream;

@Service
@Transactional
@RequiredArgsConstructor
public class CommentService {
    private final CommentRepository commentRepository;
    private final CommentMapper commentMapper;
    private final WorkOrderService workOrderService;
    private final EntityManager em;
    private final UserRepository userRepository;
    private final NotificationService notificationService;
    private final MessageSource messageSource;
    private final MailServiceFactory mailServiceFactory;
    private FileService fileService;

    @Autowired
    public void setFileService(FileService fileService) {
        this.fileService = fileService;
    }

    @Value("${frontend.url}")
    private String frontendUrl;

    private static final long DUPLICATE_COMMENT_WINDOW_MS = 8000;
    private static final int MAX_COMPLETED_EVIDENCE_FILES = 10;
    private static final String FIELD_REPORT_PREFIX = "[Relato em campo]";
    private static final String ADMIN_EVIDENCE_TEXT = "Evidência fotográfica registrada.";

    public Comment create(@Valid CommentPostDTO commentReq, User user) {
        WorkOrder workOrder = workOrderService.checkAccessToWorkOrderId(commentReq.getWorkOrder().getId(), user);
        if (isFieldReport(commentReq.getContent())) {
            workOrderService.checkOperationalWriteAccess(workOrder.getId(), user);
        }

        // Reenvio duplicado (retry de rede, duplo clique que escapou do loading
        // do botao) do MESMO conteudo pelo mesmo usuario/OS numa janela curta:
        // devolve o comentario ja existente em vez de criar um relato repetido.
        if (commentReq.getContent() != null) {
            Date recentCutoff = new Date(System.currentTimeMillis() - DUPLICATE_COMMENT_WINDOW_MS);
            Optional<Comment> recentDuplicate = commentRepository
                    .findByWorkOrder_IdAndUser_IdAndContentAndCreatedAtAfterOrderByCreatedAtDesc(
                            workOrder.getId(), user.getId(), commentReq.getContent(), recentCutoff)
                    .stream()
                    .filter(candidate -> haveSameFileIds(candidate.getFiles(), commentReq.getFiles()))
                    .findFirst();
            if (recentDuplicate.isPresent()) return recentDuplicate.get();
        }

        Comment comment = commentMapper.fromPostDto(commentReq);
        comment.setUser(user);
        Comment savedComment = commentRepository.saveAndFlush(comment);
        em.refresh(savedComment);

        Set<User> notifiedUsers = getNotifiedUsers(savedComment, workOrder, user);
        sendCommentNotifications(savedComment, workOrder, notifiedUsers, user, false);

        return savedComment;
    }

    public Comment createCompletedEvidence(Long workOrderId, List<Long> requestedFileIds, User user) {
        WorkOrder workOrder = workOrderService.checkCompletedEvidenceWriteAccess(workOrderId, user);
        List<Long> fileIds = requestedFileIds == null
                ? Collections.emptyList()
                : requestedFileIds.stream().filter(Objects::nonNull).distinct().toList();
        if (fileIds.isEmpty() || fileIds.size() > MAX_COMPLETED_EVIDENCE_FILES) {
            throw new CustomException("Select between 1 and 10 images", HttpStatus.BAD_REQUEST);
        }

        List<File> files = fileService.findByIds(fileIds);
        boolean validFiles = files.size() == fileIds.size() && files.stream().allMatch(file ->
                file.getCompany() != null
                        && file.getCompany().getId().equals(user.getCompany().getId())
                        && Objects.equals(file.getCreatedBy(), user.getId())
                        && FileType.IMAGE.equals(file.getType())
                        && file.getTask() == null);
        if (!validFiles) {
            throw new CustomException("Invalid evidence images", HttpStatus.BAD_REQUEST);
        }

        Comment comment = new Comment();
        comment.setWorkOrder(workOrder);
        comment.setUser(user);
        comment.setContent(FIELD_REPORT_PREFIX + " " + ADMIN_EVIDENCE_TEXT);
        comment.setFiles(files);
        Comment savedComment = commentRepository.saveAndFlush(comment);
        em.refresh(savedComment);

        Set<User> notifiedUsers = getNotifiedUsers(savedComment, workOrder, user);
        sendCommentNotifications(savedComment, workOrder, notifiedUsers, user, false);
        return savedComment;
    }

    private boolean haveSameFileIds(Collection<File> existingFiles, Collection<File> incomingFiles) {
        Collection<File> safeExistingFiles = existingFiles == null ? Collections.emptyList() : existingFiles;
        Collection<File> safeIncomingFiles = incomingFiles == null ? Collections.emptyList() : incomingFiles;
        if (safeExistingFiles.isEmpty() || safeIncomingFiles.isEmpty()) {
            return safeExistingFiles.isEmpty() && safeIncomingFiles.isEmpty();
        }

        Set<Long> existingIds = safeExistingFiles.stream().map(File::getId).collect(Collectors.toSet());
        Set<Long> incomingIds = safeIncomingFiles.stream().map(File::getId).collect(Collectors.toSet());
        return !existingIds.contains(null) && !incomingIds.contains(null) && existingIds.equals(incomingIds);
    }


    public List<Comment> getAll() {
        return commentRepository.findAll();
    }

    public void delete(Long id) {
        commentRepository.deleteById(id);
    }

    public Optional<Comment> findById(Long id) {
        return commentRepository.findById(id);
    }

    public Comment update(Long id, CommentPatchDTO commentPatchDTO, User user) {
        Comment savedComment =
                commentRepository.findById(id).orElseThrow(() -> new CustomException("Not found",
                        HttpStatus.NOT_FOUND));
        if (!savedComment.getUser().getId().equals(user.getId()))
            throw new CustomException("Access denied", HttpStatus.FORBIDDEN);

        WorkOrder workOrder = savedComment.getWorkOrder();
        if (isFieldReport(savedComment.getContent()) || isFieldReport(commentPatchDTO.getContent())) {
            workOrderService.checkOperationalWriteAccess(workOrder.getId(), user);
        } else {
            workOrderService.checkAccessToWorkOrderId(workOrder.getId(), user);
        }

        Comment updatedComment = commentRepository.saveAndFlush(commentMapper.updateComment(savedComment,
                commentPatchDTO));
        em.refresh(updatedComment);

        Set<User> notifiedUsers = getNotifiedUsers(updatedComment, workOrder, user);
        sendCommentNotifications(updatedComment, workOrder, notifiedUsers, user, true);

        return updatedComment;
    }

    public List<Comment> findByCriteria(CommentCriteria criteria, User user) {
        Specification<Comment> specification = (root, query, cb) -> {
            List<Predicate> predicates = new ArrayList<>();
            predicates.add(cb.equal(root.get(Comment_.company).get("id"), user.getCompany().getId()));
            predicates.add(cb.equal(root.get(Comment_.workOrder).get("id"), criteria.getWorkOrderId()));
            return cb.and(predicates.toArray(new Predicate[0]));
        };

        return commentRepository.findAll(specification);
    }

    private boolean isFieldReport(String content) {
        return content != null && content.startsWith(FIELD_REPORT_PREFIX);
    }

    public void deleteByUser(Long id, User user) {
        Comment comment = findById(id).orElseThrow(() -> new CustomException("Not found", HttpStatus.NOT_FOUND));
        if (!comment.getUser().getId().equals(user.getId())) {
            throw new CustomException("Access denied", HttpStatus.FORBIDDEN);
        }
        if (isFieldReport(comment.getContent())) {
            workOrderService.checkOperationalWriteAccess(comment.getWorkOrder().getId(), user);
        } else {
            workOrderService.checkAccessToWorkOrderId(comment.getWorkOrder().getId(), user);
        }
        delete(id);
    }

    public long countByWorkOrderId(Long workOrderId, User user) {
        workOrderService.checkAccessToWorkOrderId(workOrderId, user);
        return commentRepository.countByWorkOrderId(workOrderId);
    }

    private Set<User> getNotifiedUsers(Comment comment, WorkOrder workOrder, User user) {
        Stream<User> workOrderUsers = workOrder.getUsers().stream();
        Stream<User> creatorStream = workOrder.getCreatedBy() == null
                ? Stream.empty()
                : userRepository.findByIdAndCompany_Id(workOrder.getCreatedBy(), user.getCompany().getId()).stream();
        Stream<User> taggedUsers = userRepository
                .findByIdInAndCompany_Id(comment.extractTaggedUserIds(), user.getCompany().getId())
                .stream();

        return Stream.of(workOrderUsers, creatorStream, taggedUsers)
                .flatMap(s -> s)
                .filter(u -> !u.getId().equals(user.getId()))
                .collect(Collectors.toCollection(() -> new TreeSet<>(Comparator.comparing(User::getId))));
    }

    private String formatCommentContent(String content) {
        // Convert @[name](user:id) mentions to clickable links
        return content.replaceAll("@\\[(.*?)\\]\\(user:(\\d+)\\)",
                "<a href=\"" + frontendUrl + "/app/people-teams/people/$2\">@$1</a>");
    }

    @Async
    public void sendCommentNotifications(Comment comment, WorkOrder workOrder, Set<User> notifiedUsers, User actor,
                                         boolean isUpdate) {
        Locale locale = Helper.getLocale(actor);
        String notificationKey = isUpdate ? "notification_comment_updated" : "notification_new_comment";
        String emailTitleKey = isUpdate ? "comment_updated" : "new_comment";
        String emailTemplate = isUpdate ? "comment-updated.html" : "new-comment.html";

        String message = messageSource.getMessage(notificationKey,
                new String[]{actor.getFullName(), workOrder.getTitle()}, locale);

        List<Notification> notifications = notifiedUsers.stream()
                .map(notifiedUser -> new Notification(message, notifiedUser, NotificationType.WORK_ORDER,
                        workOrder.getId()))
                .toList();

        notificationService.createMultiple(notifications, true,
                messageSource.getMessage(emailTitleKey, null, locale));

        sendCommentEmail(comment, workOrder, notifiedUsers, actor, locale, emailTitleKey, emailTemplate);
    }

    private void sendCommentEmail(Comment comment, WorkOrder workOrder, Set<User> notifiedUsers, User actor,
                                  Locale locale, String emailTitleKey, String emailTemplate) {
        String commentContent = formatCommentContent(comment.getContent());
        String commentLink =
                frontendUrl + "/app/work-orders/" + workOrder.getId() + "?commentId=" + comment.getId();

        Map<String, Object> mailVariables = new HashMap<>();
        mailVariables.put("userFullName", actor.getFullName());
        mailVariables.put("workOrderTitle", workOrder.getTitle());
        mailVariables.put("commentContent", commentContent);
        mailVariables.put("commentLink", commentLink);

        Collection<User> usersToMail = notifiedUsers.stream()
                .filter(u -> u.isEnabled() && u.getUserSettings() != null
                        && u.getUserSettings().shouldEmailUpdatesForWorkOrders())
                .collect(Collectors.toList());

        if (!usersToMail.isEmpty()) {
            mailServiceFactory.getMailService().sendMessageUsingThymeleafTemplate(
                    usersToMail.stream().map(User::getEmail).toArray(String[]::new),
                    messageSource.getMessage(emailTitleKey, null, locale),
                    mailVariables,
                    emailTemplate,
                    Helper.getLocale(usersToMail.stream().findFirst().get())
            );
        }
    }
}
