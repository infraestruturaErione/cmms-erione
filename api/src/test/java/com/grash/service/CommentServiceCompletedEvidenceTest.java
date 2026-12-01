package com.grash.service;

import com.grash.exception.CustomException;
import com.grash.factory.MailServiceFactory;
import com.grash.model.Comment;
import com.grash.model.Company;
import com.grash.model.File;
import com.grash.model.User;
import com.grash.model.WorkOrder;
import com.grash.model.enums.FileType;
import com.grash.repository.CommentRepository;
import com.grash.repository.UserRepository;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.MessageSource;
import org.springframework.http.HttpStatus;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class CommentServiceCompletedEvidenceTest {
    @Mock
    private CommentRepository commentRepository;
    @Mock
    private com.grash.mapper.CommentMapper commentMapper;
    @Mock
    private WorkOrderService workOrderService;
    @Mock
    private EntityManager entityManager;
    @Mock
    private UserRepository userRepository;
    @Mock
    private NotificationService notificationService;
    @Mock
    private MessageSource messageSource;
    @Mock
    private MailServiceFactory mailServiceFactory;
    @Mock
    private FileService fileService;

    @InjectMocks
    private CommentService commentService;

    private Company company;
    private User admin;
    private WorkOrder workOrder;

    @BeforeEach
    void setUp() {
        company = new Company();
        company.setId(2L);
        admin = new User();
        admin.setId(20L);
        admin.setCompany(company);
        workOrder = new WorkOrder();
        workOrder.setId(1357L);
        workOrder.setCompany(company);
        when(workOrderService.checkCompletedEvidenceWriteAccess(1357L, admin)).thenReturn(workOrder);
        commentService.setFileService(fileService);
    }

    @Test
    void createsPhotoOnlyFieldEvidenceWithoutChangingTheWorkOrder() {
        File first = image(1037L, admin.getId(), company);
        File second = image(1038L, admin.getId(), company);
        when(fileService.findByIds(List.of(1037L, 1038L))).thenReturn(List.of(first, second));
        when(messageSource.getMessage(any(), any(), any())).thenReturn("message");
        when(commentRepository.saveAndFlush(any(Comment.class))).thenAnswer(invocation -> invocation.getArgument(0));

        Comment result = commentService.createCompletedEvidence(1357L, List.of(1037L, 1038L), admin);

        ArgumentCaptor<Comment> saved = ArgumentCaptor.forClass(Comment.class);
        verify(commentRepository).saveAndFlush(saved.capture());
        assertSame(result, saved.getValue());
        assertSame(workOrder, result.getWorkOrder());
        assertSame(admin, result.getUser());
        assertEquals("[Relato em campo] Evidência fotográfica registrada.", result.getContent());
        assertEquals(List.of(first, second), result.getFiles());
    }

    @Test
    void rejectsFilesFromAnotherUploaderOrTenantBeforeCreatingEvidence() {
        Company otherCompany = new Company();
        otherCompany.setId(99L);
        File foreign = image(1037L, 999L, otherCompany);
        when(fileService.findByIds(List.of(1037L))).thenReturn(List.of(foreign));

        CustomException exception = assertThrows(CustomException.class,
                () -> commentService.createCompletedEvidence(1357L, List.of(1037L), admin));

        assertEquals(HttpStatus.BAD_REQUEST, exception.getHttpStatus());
        verify(commentRepository, never()).saveAndFlush(any());
    }

    @Test
    void rejectsNonImageAndMoreThanTenFiles() {
        File document = image(1037L, admin.getId(), company);
        document.setType(FileType.OTHER);
        when(fileService.findByIds(List.of(1037L))).thenReturn(List.of(document));

        assertEquals(HttpStatus.BAD_REQUEST,
                assertThrows(CustomException.class,
                        () -> commentService.createCompletedEvidence(1357L, List.of(1037L), admin))
                        .getHttpStatus());
        assertEquals(HttpStatus.BAD_REQUEST,
                assertThrows(CustomException.class,
                        () -> commentService.createCompletedEvidence(1357L,
                                java.util.stream.LongStream.rangeClosed(1, 11).boxed().toList(), admin))
                        .getHttpStatus());
        verify(commentRepository, never()).saveAndFlush(any());
    }

    private File image(Long id, Long createdBy, Company owner) {
        File file = new File("evidence-" + id + ".jpg", "company 2/evidence-" + id + ".jpg",
                FileType.IMAGE, null, false);
        file.setId(id);
        file.setCreatedBy(createdBy);
        file.setCompany(owner);
        return file;
    }
}
