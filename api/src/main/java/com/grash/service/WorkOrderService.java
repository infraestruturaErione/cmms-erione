package com.grash.service;

import com.grash.advancedsearch.FilterField;
import com.grash.advancedsearch.SearchCriteria;
import com.grash.advancedsearch.SpecificationBuilder;
import com.grash.dto.cutomField.CustomFieldValuePostDTO;
import com.grash.dto.workOrder.WorkOrderPatchDTO;
import com.grash.dto.imports.WorkOrderImportDTO;
import com.grash.dto.license.LicenseEntitlement;
import com.grash.dto.workOrder.WorkOrderPostDTO;
import com.grash.exception.CustomException;
import com.grash.mapper.WorkOrderMapper;
import com.grash.factory.MailServiceFactory;
import com.grash.model.*;
import com.grash.model.abstracts.Cost;
import com.grash.model.abstracts.WorkOrderBase;
import com.grash.model.enums.*;
import com.grash.model.enums.webhook.WOField;
import com.grash.model.enums.webhook.WebhookEvent;
import com.grash.model.enums.workflow.WFMainCondition;

import com.grash.repository.WorkOrderHistoryRepository;
import com.grash.repository.WorkOrderRepository;
import com.grash.utils.Helper;
import jakarta.transaction.Transactional;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.MessageSource;
import org.springframework.context.annotation.Lazy;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.data.util.Pair;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import jakarta.persistence.EntityManager;
import jakarta.persistence.criteria.JoinType;

import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

import static com.grash.utils.Consts.usageBasedLicenseLimits;

@Service
@RequiredArgsConstructor
public class WorkOrderService {
    private final WorkOrderRepository workOrderRepository;
    private final WorkOrderHistoryRepository workOrderHistoryRepository;
    private final LocationService locationService;
    private final CustomerService customerService;
    private final TeamService teamService;
    private final AssetService assetService;
    private final UserService userService;
    private final CompanyService companyService;
    private LaborService laborService;
    private AdditionalCostService additionalCostService;
    private PartQuantityService partQuantityService;
    private final NotificationService notificationService;
    private final WorkOrderMapper workOrderMapper;
    private final EntityManager em;
    private final MailServiceFactory mailServiceFactory;
    private final WorkOrderCategoryService workOrderCategoryService;
    private final TaskBaseService taskBaseService;
    private final WorkOrderCompletionValidator workOrderCompletionValidator;
    private TaskService taskService;
    private WorkflowService workflowService;
    private final MessageSource messageSource;
    private final CustomSequenceService customSequenceService;

    @Value("${frontend.url}")
    private String frontendUrl;
    private final LicenseService licenseService;
    private WebhookDispatchService webhookDispatchService;
    private final CustomFieldValueService customFieldValueService;
    private CustomerScopeService customerScopeService;

    @Autowired
    public void setDeps(@Lazy WorkflowService workflowService,
                        @Lazy CustomerScopeService customerScopeService,
                        @Lazy TaskService taskService
    ) {
        this.workflowService = workflowService;
        this.customerScopeService = customerScopeService;
        this.taskService = taskService;
    }

    @Transactional
    public WorkOrder create(WorkOrder workOrder, Company company) {
        checkUsageBasedLimit(company);
        if (workOrder instanceof WorkOrderPostDTO workOrderPostDTO) {
            workOrder = workOrderMapper.fromPostDto(workOrderPostDTO);
            workOrder.setCustomFieldValues(new ArrayList<>());
            if (workOrderPostDTO.getAsset() != null && workOrderPostDTO.getAssetStatus() != null) {
                Asset asset = assetService.findById(workOrderPostDTO.getAsset().getId()).get();
                asset.setStatus(workOrderPostDTO.getAssetStatus());
                assetService.save(asset);
            }
            if (!workOrderPostDTO.getCustomFields().isEmpty()) {
                setWOCustomFields(workOrder, workOrderPostDTO.getCustomFields(), company);
            }
        }
        customerScopeService.validateWorkOrderAssociations(workOrder, company.getId());
        workOrder.setCustomId(getWorkOrderNumber(company));

        WorkOrder savedWorkOrder = workOrderRepository.saveAndFlush(workOrder);
        em.refresh(savedWorkOrder);
        applyCategoryDefaults(savedWorkOrder, company);
        // Fecha o caminho administrativo que deixava POST /work-orders criar
        // uma OS ja "COMPLETE" sem assinatura/foto/checklist/relato - so'
        // valida quando o proprio payload pede status=COMPLETE
        // explicitamente (mesma regra de WorkOrderController.changeStatus,
        // reaproveitando o WorkOrderCompletionValidator ja existente, nao
        // uma regra nova). Nao afeta os outros 3 callers de create()
        // (WorkOrderCreationJob/PM, RequestService/Request aprovada,
        // ReadingController/meter trigger): todos passam por
        // getWorkOrderFromWorkOrderBase, que nunca copia "status" - nasce
        // sempre no default OPEN. Import historico (ImportController) usa
        // um metodo totalmente separado (importWorkOrder), decisao
        // explicita e ja documentada da Sprint 3B - tambem nao afetado.
        if (savedWorkOrder.getStatus() == Status.COMPLETE) {
            workOrderCompletionValidator.validate(savedWorkOrder, company);
        }
        notify(savedWorkOrder, Helper.getLocale(company));
        Collection<Workflow> workflows =
                workflowService.findByMainConditionAndCompany(WFMainCondition.WORK_ORDER_CREATED, company.getId());
        workflows.forEach(workflow -> workflowService.runWorkOrder(workflow, savedWorkOrder));
        Map<String, Object> webhookPayload = new HashMap<>();
        webhookPayload.put("workOrderId", savedWorkOrder.getId());
        Object serializedWorkOrder = workOrderMapper.toShowDto(savedWorkOrder);
        webhookDispatchService.dispatchWebhook(company, WebhookEvent.NEW_WORK_ORDER, webhookPayload,
                "newWorkOrder", serializedWorkOrder, null, null, null, null, null);
        return savedWorkOrder;
    }

    // Aplica os valores sugeridos pela Categoria ("Tipo de tarefa") numa OS
    // recem-criada: copia os itens do Checklist padrao (pra o tecnico ja abrir
    // a OS com o checklist pronto pra preencher) e sugere a duracao estimada -
    // reaproveitando o campo estimatedDuration que ja existe em WorkOrder, sem
    // criar um campo paralelo. So roda na criacao (nunca mexe numa OS
    // existente) e so quando a OS ainda nao tem tarefas/duracao definidas - o
    // que e sempre o caso aqui, porque tarefas adicionadas a mao pelo
    // formulario web/mobile so sao enviadas numa chamada separada, depois que a
    // OS ja existe.
    // Recebe "company" da operacao em vez de deduzir do SecurityContext: este
    // metodo tambem roda a partir do Quartz (WorkOrderCreationJob ->
    // create(workOrder, company)), onde nao existe usuario autenticado e o
    // @PrePersist de CompanyAudit nao preenche nada.
    private void applyCategoryDefaults(WorkOrder workOrder, Company company) {
        WorkOrderCategory category = workOrder.getCategory() == null ? null :
                workOrderCategoryService.findById(workOrder.getCategory().getId()).orElse(null);
        applyCategoryCompletionRequirementsSnapshot(workOrder, category);
        if (category == null) {
            workOrderRepository.save(workOrder);
            return;
        }

        Checklist defaultChecklist = category.getDefaultChecklist();
        if (defaultChecklist != null && defaultChecklist.getTaskBases() != null
                && !defaultChecklist.getTaskBases().isEmpty()) {
            defaultChecklist.getTaskBases().forEach(sourceTaskBase -> {
                TaskBase clonedTaskBase = taskBaseService.cloneForNewOwner(sourceTaskBase, company);
                // INSPECTION nasce VAZIO (nao "FLAG"): FLAG e uma resposta legitima do
                // tecnico ("sinalizar"), nao um placeholder. Usar FLAG como valor inicial
                // fazia um checklist recem-criado aparecer como parcialmente preenchido
                // (ex: 60% concluido antes de o tecnico tocar em qualquer coisa).
                // SUBTASK mantem "OPEN" porque OPEN ja e tratado como pendente.
                String initialValue = clonedTaskBase.getTaskType() == TaskType.SUBTASK ? "OPEN" : "";
                Task task = new Task(clonedTaskBase, workOrder, null, initialValue);
                // Task tambem e CompanyAudit - mesma razao do clone acima.
                task.setCompany(company);
                taskService.create(task);
            });
        }

        if (category.getDefaultEstimatedDuration() != null && workOrder.getEstimatedDuration() == 0) {
            workOrder.setEstimatedDuration(category.getDefaultEstimatedDuration());
        }
        // Uma unica gravacao cobre tanto o snapshot dos 7 requisitos quanto a
        // duracao sugerida - os dois so mexem no proprio workOrder, sem
        // relacao com o clone das Tasks (que ja persiste via taskService.create
        // acima, em entidades separadas).
        workOrderRepository.save(workOrder);
    }

    // Congela em workOrder os 7 requisitos de conclusao definidos na Category
    // ("Tipo de Tarefa") no momento da criacao - editar a Category depois, ou
    // trocar a Category desta OS, nao reaplica nada (este metodo so e chamado
    // na criacao, nunca em update()). requiredSignature ja existia e e
    // diretamente editavel pelo usuario (switch "Requer Assinatura" na
    // criacao/PATCH); os outros 6 sao novos e nao tem consumidor proprio
    // ainda. Em ambos os casos o merge e por OR: a categoria so LIGA um
    // requisito, nunca desliga um valor que ja tenha chegado explicito no
    // workOrder (do POST, ou pre-preenchido pelo import) - mesma cautela ja
    // usada em defaultEstimatedDuration (so preenche o que ainda nao foi
    // definido). category == null simplesmente nao contribui nada ao OR,
    // preservando o que ja estava no workOrder (default seguro: false, salvo
    // uso explicito da API).
    // Visibilidade de pacote (nao private) de proposito: permite teste
    // unitario direto, sem precisar mockar toda a cadeia de dependencias de
    // create() so pra exercitar esta logica pura.
    void applyCategoryCompletionRequirementsSnapshot(WorkOrder workOrder, WorkOrderCategory category) {
        workOrder.setRequiredSignature(workOrder.isRequiredSignature()
                || (category != null && category.isRequireSignature()));
        workOrder.setRequireSignerName(workOrder.isRequireSignerName()
                || (category != null && category.isRequireSignerName()));
        workOrder.setRequireSignerDocument(workOrder.isRequireSignerDocument()
                || (category != null && category.isRequireSignerDocument()));
        workOrder.setRequirePhotos(workOrder.isRequirePhotos()
                || (category != null && category.isRequirePhotos()));
        workOrder.setRequireFieldReport(workOrder.isRequireFieldReport()
                || (category != null && category.isRequireFieldReport()));
        workOrder.setRequireMileage(workOrder.isRequireMileage()
                || (category != null && category.isRequireMileage()));
        workOrder.setRequireChecklistCompletion(workOrder.isRequireChecklistCompletion()
                || (category != null && category.isRequireChecklistCompletion()));
    }

    // F6 - o requiredSignature herdado da Category nao pode ser desligado por
    // um PATCH que o omite. WorkOrderBasePatchDTO.requiredSignature e um
    // boolean primitivo: quando o JSON nao manda o campo, Jackson desserializa
    // como false, e o mapper (NullValuePropertyMappingStrategy.IGNORE so tem
    // efeito em campos null, nunca em primitivos) reaplica esse false
    // incondicionalmente - inclusive num PATCH que so muda a description.
    // Mesma filosofia de OR ja usada no snapshot da criacao
    // (applyCategoryCompletionRequirementsSnapshot): a categoria so LIGA,
    // nunca desliga o que o usuario definiu. Roda depois do mapper, pra
    // corrigir o valor antes de salvar - cobre tambem a troca de Category
    // no mesmo PATCH, buscando sempre a Category atual (nao a referencia rasa
    // que chega do JSON, que so tem o id preenchido).
    // Visibilidade de pacote (nao private) de proposito: permite teste
    // unitario direto, mesmo criterio ja usado em
    // applyCategoryCompletionRequirementsSnapshot.
    void enforceRequiredSignatureFromCategory(WorkOrder workOrder) {
        if (workOrder.getCategory() == null) return;
        workOrderCategoryService.findById(workOrder.getCategory().getId())
                .ifPresent(category -> {
                    if (category.isRequireSignature()) {
                        workOrder.setRequiredSignature(true);
                    }
                });
    }

    private void setWOCustomFields(WorkOrder workOrder, List<CustomFieldValuePostDTO> customFieldValuePostDTOS,
                                   Company company) {
        customFieldValueService.setCustomFields(
                workOrder,
                workOrder.getCustomFieldValues(),
                customFieldValuePostDTOS,
                company,
                CustomFieldEntityType.WORK_ORDER,
                cfv -> cfv.setWorkOrder(workOrder)
        );
    }

    public String getWorkOrderNumber(Company company) {
        Long nextSequence = customSequenceService.getNextWorkOrderSequence(company);
        return "WO" + String.format("%06d", nextSequence);
    }

    @Autowired
    public void setDeps(@Lazy LaborService laborService,
                        @Lazy AdditionalCostService additionalCostService,
                        @Lazy PartQuantityService partQuantityService) {
        this.laborService = laborService;
        this.additionalCostService = additionalCostService;
        this.partQuantityService = partQuantityService;
    }

    private void checkUsageBasedLimit(Company company) {
        Integer threshold = usageBasedLicenseLimits.get(LicenseEntitlement.UNLIMITED_ACTIVE_WORK_ORDERS);
        if (!licenseService.hasEntitlement(LicenseEntitlement.UNLIMITED_ACTIVE_WORK_ORDERS)
                && workOrderRepository.hasMoreActiveThan(company.getId(), threshold.longValue() - 1
        ))
            throw new CustomException("You need a license to add a new work order. Free Limit of " + threshold + " " +
                    "incomplete " +
                    "work orders reached",
                    HttpStatus.FORBIDDEN);
    }

    @Transactional
    public WorkOrder update(Long id, WorkOrderPatchDTO workOrder, User user) {
        if (workOrderRepository.existsById(id)) {
            WorkOrder savedWorkOrder = lockExecutionRow(id, user);
            if (savedWorkOrder.getFirstTimeToReact() == null) savedWorkOrder.setFirstTimeToReact(new Date());

            Collection<WOField> changedFields = detectPatchDTOChangedFields(savedWorkOrder, workOrder);
            Long previousCategoryId = savedWorkOrder.getCategory() != null ? savedWorkOrder.getCategory().getId() :
                    null;

            WorkOrder newWorkOrder = workOrderMapper.updateWorkOrder(savedWorkOrder, workOrder);
            enforceRequiredSignatureFromCategory(newWorkOrder);
            if (!workOrder.getCustomFields().isEmpty()) {
                setWOCustomFields(newWorkOrder, workOrder.getCustomFields(), user.getCompany());
            }
            customerScopeService.validateWorkOrderAssociations(workOrder, newWorkOrder, user.getCompany().getId());
            releaseInvalidExecutionOwner(newWorkOrder);
            WorkOrder updatedWorkOrder =
                    workOrderRepository.saveAndFlush(newWorkOrder);
            em.refresh(updatedWorkOrder);
            Object serializedWorkOrder = workOrderMapper.toShowDto(updatedWorkOrder);
            Map<String, Object> webhookPayload = new HashMap<>();
            webhookPayload.put("workOrderId", updatedWorkOrder.getId());
            webhookPayload.put("workOrderTitle", updatedWorkOrder.getTitle());
            webhookDispatchService.dispatchWebhook(user.getCompany(), WebhookEvent.WORK_ORDER_CHANGE, webhookPayload,
                    "changedWorkOrder", serializedWorkOrder, changedFields, null, null, null, null);

            Long newCategoryId = updatedWorkOrder.getCategory() != null ? updatedWorkOrder.getCategory().getId() : null;
            if ((previousCategoryId == null && newCategoryId != null) ||
                    (previousCategoryId != null && !previousCategoryId.equals(newCategoryId))) {
                webhookPayload.put("previousCategoryId", previousCategoryId);
                webhookPayload.put("newCategoryId", newCategoryId);
                webhookPayload.put("newCategoryName", updatedWorkOrder.getCategory() != null ?
                        updatedWorkOrder.getCategory().getName() : null);
                WorkOrderCategory newCategory = updatedWorkOrder.getCategory();
                Collection<WorkOrderCategory> categories = newCategory != null ?
                        Collections.singletonList(newCategory) : Collections.emptyList();
                webhookDispatchService.dispatchWebhook(user.getCompany(), WebhookEvent.NEW_CATEGORY_ON_WORK_ORDER,
                        webhookPayload,
                        "changedWorkOrder", serializedWorkOrder, changedFields, null, null, categories, null);
            }

            return updatedWorkOrder;
        } else throw new CustomException("Not found", HttpStatus.NOT_FOUND);
    }

    public Collection<WorkOrder> getAll() {
        return workOrderRepository.findAll();
    }

    @Transactional
    public void delete(WorkOrder workOrder, Company company) {
        assertCanDelete(workOrder);
        Map<String, Object> webhookPayload = new HashMap<>();
        webhookPayload.put("workOrderId", workOrder.getId());
        webhookPayload.put("workOrderTitle", workOrder.getTitle());
        Object serializedWorkOrder = workOrderMapper.toShowDto(workOrder);
        webhookDispatchService.dispatchWebhook(company, WebhookEvent.WORK_ORDER_DELETE, webhookPayload,
                "deleteWorkOrder", serializedWorkOrder, null, null, null, null, null);
        workOrderRepository.deleteById(workOrder.getId());
    }

    public void assertCanDelete(WorkOrder workOrder) {
        if (workOrder.getParentRequest() != null) {
            throw new CustomException(
                    "Work orders created from requests cannot be deleted. Archive it instead.",
                    HttpStatus.CONFLICT);
        }
    }

    public Optional<WorkOrder> findById(Long id) {
        return workOrderRepository.findById(id);
    }

    public WorkOrder checkAccessToWorkOrderId(Long workOrderId, User user) {
        WorkOrder workOrder = findById(workOrderId).orElseThrow(() -> new CustomException("Patient not found",
                HttpStatus.NOT_FOUND));
        // Company e' o primeiro limite de tenant - isAccessibleBy nunca checava
        // isso, ficava so na permissao/ownership. Ponto central usado por
        // GET /work-orders/{id}, Comments, Files, Tasks e os controllers
        // filhos de WorkOrder (history/labor/additional-cost/part-quantity/
        // relation) - corrigir aqui propaga pra todos de uma vez.
        if (!workOrder.getCompany().getId().equals(user.getCompany().getId()))
            throw new CustomException("Access denied", HttpStatus.FORBIDDEN);
        if (!workOrder.isAccessibleBy(user))
            throw new CustomException("Access denied", HttpStatus.FORBIDDEN);
        if (!customerScopeService.canAccessWorkOrderBase(user, workOrder))
            throw new CustomException("Access denied", HttpStatus.FORBIDDEN);
        return workOrder;
    }

    // checkAccessToWorkOrderId e' autorizacao de LEITURA (Company + view/
    // ownership/assignment + customer scope) - isAccessibleBy concede acesso
    // de leitura tambem a quem criou a Request que originou a WO
    // (getParentRequest().getCreatedBy()), o que e' correto pro Requester
    // ACOMPANHAR a WO. Isso NUNCA deveria ter sido usado sozinho como gate
    // pra escrever custos/horas/pecas/relacoes da WO - ler != administrar.
    // canBeEditedBy (criador da PROPRIA WO, atribuido, ou editOtherPermissions)
    // e' a autorizacao FUNCIONAL de escrita/execucao ja usada por
    // controlTimer e patchWorkOrder (bulk parts) - centralizando aqui evita
    // reintroduzir o mesmo gap nos demais writes filhos de WorkOrder
    // (AdditionalCost/Labor/PartQuantity/Relation).
    //
    // Bloqueio explicito de Requester (achado do Gepeto, ultimo P1): um
    // Requester controla os campos da PROPRIA Request (primaryUser/
    // assignedTo/team - WorkOrderBasePatchDTO expoe todos), e
    // getWorkOrderFromWorkOrderBase copia esses campos pra WorkOrder
    // aprovada sem alteracao. Isso faz canBeEditedBy(requester) retornar
    // true (createdBy, isAssignedTo via primaryUser/team/assignedTo), dando
    // autorizacao de ESCRITA a alguem que so deveria poder ACOMPANHAR a WO.
    // Requester nunca administra WorkOrder, entao nunca pode passar aqui -
    // independente de createdBy/assignedTo/primaryUser/team/parentRequest
    // ou qualquer outra relacao que canBeEditedBy venha a checar no futuro.
    // Reusa CustomerScopeService.isRequester (helper central), nao
    // comparacao manual de role espalhada pelos controllers.
    public WorkOrder checkWriteAccessToWorkOrderId(Long workOrderId, User user) {
        WorkOrder workOrder = checkAccessToWorkOrderId(workOrderId, user);
        if (customerScopeService.isRequester(user))
            throw new CustomException("Access denied", HttpStatus.FORBIDDEN);
        if (!workOrder.canBeEditedBy(user))
            throw new CustomException("Access denied", HttpStatus.FORBIDDEN);
        return workOrder;
    }

    private WorkOrder lockExecutionRow(Long id, User user) {
        WorkOrder workOrder = workOrderRepository.findForExecution(id, user.getCompany().getId())
                .orElseThrow(() -> new CustomException("WorkOrder not found", HttpStatus.NOT_FOUND));
        // A query lock alone does not refresh an entity already present in the persistence context.
        em.refresh(workOrder);
        checkAccessToWorkOrderId(id, user);
        return workOrder;
    }

    @Transactional
    public WorkOrder startExecution(Long id, User user) {
        return checkOperationalAccess(id, user, true, false);
    }

    @Transactional
    public WorkOrder reopenExecution(Long id, User user) {
        WorkOrder original = lockExecutionRow(id, user);
        if (!original.canBeAdministrativelyEditedBy(user)) {
            throw new CustomException("Access denied", HttpStatus.FORBIDDEN);
        }
        if (original.getStatus() != Status.COMPLETE) return original;
        em.detach(original);
        WorkOrder reopened = workOrderRepository.findById(id).orElseThrow();
        reopened.setStatus(Status.OPEN);
        reopened.setExecutionOwner(null);
        reopened.setExecutionClaimedAt(null);
        reopened.setCompletedBy(null);
        reopened.setCompletedOn(null);
        reopened.setSignature(null);
        reopened.setFeedback(null);
        reopened.setSignerName(null);
        reopened.setSignerDocument(null);
        reopened.setMileageTraveled(null);
        return saveAndFlushWithWebhook(reopened, user.getCompany(), original);
    }

    @Transactional(Transactional.TxType.MANDATORY)
    public WorkOrder checkOperationalAccess(Long id, User user, boolean start, boolean allowCompletedRetry) {
        WorkOrder workOrder = lockExecutionRow(id, user);
        if (customerScopeService.isRequester(user) || !workOrder.canBeEditedBy(user) || !workOrder.isAssignedTo(user)) {
            throw new CustomException("Access denied", HttpStatus.FORBIDDEN);
        }
        releaseInvalidExecutionOwner(workOrder);
        if (workOrder.getExecutionOwner() != null
                && !workOrder.getExecutionOwner().getId().equals(user.getId())) {
            throw new com.grash.exception.WorkOrderExecutionException("WORK_ORDER_ALREADY_IN_EXECUTION", workOrder);
        }
        if (workOrder.getStatus() == Status.COMPLETE && !allowCompletedRetry) {
            throw new com.grash.exception.WorkOrderExecutionException("WORK_ORDER_EXECUTION_COMPLETED", workOrder);
        }
        if (workOrder.getExecutionOwner() == null) {
            boolean soleAssignedUser = workOrder.getUsers().size() == 1;
            // Legacy clients can resume a single technician's OS without a new claim button.
            if ((!start && !soleAssignedUser) || workOrder.getStatus() == Status.COMPLETE) {
                throw new com.grash.exception.WorkOrderExecutionException("WORK_ORDER_EXECUTION_NOT_STARTED", workOrder);
            }
            workOrder.setExecutionOwner(user);
            workOrder.setExecutionClaimedAt(new Date());
            workOrderRepository.saveAndFlush(workOrder);
        }
        return workOrder;
    }

    @Transactional(Transactional.TxType.MANDATORY)
    public WorkOrder checkOperationalWriteAccess(Long id, User user) {
        return checkOperationalAccess(id, user, false, false);
    }

    @Transactional(Transactional.TxType.MANDATORY)
    public WorkOrder checkCompletedEvidenceWriteAccess(Long id, User user) {
        WorkOrder workOrder = lockExecutionRow(id, user);
        if (user.getRole() == null || !RoleCode.ADMIN.equals(user.getRole().getCode())) {
            throw new CustomException("Access denied", HttpStatus.FORBIDDEN);
        }
        if (workOrder.getStatus() != Status.COMPLETE) {
            throw new CustomException("Work order must be completed", HttpStatus.CONFLICT);
        }
        return workOrder;
    }

    public void releaseInvalidExecutionOwner(WorkOrder workOrder) {
        if (workOrder.getStatus() != Status.COMPLETE && workOrder.getExecutionOwner() != null
                && !workOrder.isAssignedTo(workOrder.getExecutionOwner())) {
            workOrder.setExecutionOwner(null);
            workOrder.setExecutionClaimedAt(null);
        }
    }

    @Transactional
    public void releaseInvalidTeamExecutionOwners(Long teamId) {
        // Stable ID order avoids taking multiple OS locks in conflicting orders.
        workOrderRepository.findByTeam_IdAndExecutionOwnerIsNotNull(teamId).stream()
                .sorted(java.util.Comparator.comparing(WorkOrder::getId)).forEach(candidate -> {
                    WorkOrder workOrder = workOrderRepository.findForExecution(candidate.getId(), candidate.getCompany().getId())
                            .orElseThrow(() -> new CustomException("WorkOrder not found", HttpStatus.NOT_FOUND));
                    em.refresh(workOrder);
                    releaseInvalidExecutionOwner(workOrder);
                });
    }

    public void snapshotCompletedAssignments(WorkOrder workOrder) {
        java.util.Map<Long, String> names = new java.util.LinkedHashMap<>();
        if (workOrder.getPrimaryUser() != null) {
            names.put(workOrder.getPrimaryUser().getId(), workOrder.getPrimaryUser().getFullName());
        }
        if (workOrder.getAssignedTo() != null) {
            workOrder.getAssignedTo().forEach(assigned -> names.putIfAbsent(assigned.getId(), assigned.getFullName()));
        }
        workOrder.setCompletedAssignedUserNames(String.join(", ", names.values()));
        workOrder.setCompletedTeamName(workOrder.getTeam() == null ? "" : workOrder.getTeam().getName());
    }

    public Optional<WorkOrder> findByIdAndCompany(Long id, Long companyId) {
        return workOrderRepository.findByIdAndCompany_Id(id, companyId);
    }

    public Collection<WorkOrder> findByIdsAndCompany(List<Long> ids, Long companyId) {
        return workOrderRepository.findByIdInAndCompany_Id(ids, companyId);
    }

    public Collection<WorkOrder> findByCompany(Long id) {
        return workOrderRepository.findByCompany_Id(id);
    }

    public List<WorkOrder> findByCompanyForExport(Long companyId) {
        return workOrderRepository.findByCompanyForExport(companyId);
    }

    public void notify(WorkOrder workOrder, Locale locale) {
        String title = messageSource.getMessage("new_wo", null, locale);
        String message = messageSource.getMessage("notification_wo_assigned", new Object[]{workOrder.getTitle()},
                locale);
        Collection<User> users = workOrder.getUsers();
        notificationService.createMultiple(users.stream().map(user -> new Notification(message, user,
                NotificationType.WORK_ORDER, workOrder.getId())).collect(Collectors.toList()), true, title);

        Map<String, Object> mailVariables = new HashMap<String, Object>() {{
            put("workOrderLink", frontendUrl + "/app/work-orders/" + workOrder.getId());
            put("workOrderTitle", workOrder.getTitle());
        }};
        Collection<User> usersToMail =
                users.stream().filter(user -> user.isEnabled() && user.getUserSettings().shouldEmailUpdatesForWorkOrders()).collect(Collectors.toList());
        if (!usersToMail.isEmpty()) {
            mailServiceFactory.getMailService().sendMessageUsingThymeleafTemplate(usersToMail.stream().map(User::getEmail).toArray(String[]::new), messageSource.getMessage("new_wo", null, locale), mailVariables, "new-work-order.html", Helper.getLocale(users.stream().findFirst().get()));
        }
    }

    public void patchNotify(WorkOrder oldWorkOrder, WorkOrder newWorkOrder, Locale locale) {
        String title = messageSource.getMessage("new_assignment", null, locale);
        String message = messageSource.getMessage("notification_wo_assigned", new Object[]{newWorkOrder.getTitle()},
                Helper.getLocale(newWorkOrder.getCompany()));
        List<User> usersToNotify = oldWorkOrder.getNewUsersToNotify(newWorkOrder.getUsers());
        notificationService.createMultiple(usersToNotify.stream().map(user ->
                new Notification(message, user, NotificationType.WORK_ORDER, newWorkOrder.getId())).collect(Collectors.toList()), true, title);

        Map<String, Object> mailVariables = new HashMap<String, Object>() {{
            put("workOrderLink", frontendUrl + "/app/work-orders/" + newWorkOrder.getId());
            put("workOrderTitle", newWorkOrder.getTitle());
        }};
        Collection<User> usersToMail =
                usersToNotify.stream().filter(user -> user.isEnabled() && user.getUserSettings().shouldEmailUpdatesForWorkOrders()).collect(Collectors.toList());
        if (!usersToMail.isEmpty()) {
            mailServiceFactory.getMailService().sendMessageUsingThymeleafTemplate(usersToMail.stream().map(User::getEmail).toArray(String[]::new), messageSource.getMessage("new_wo", null, locale), mailVariables, "new-work-order.html", Helper.getLocale(usersToMail.stream().findFirst().get()));
        }
    }

    public Collection<WorkOrder> findByAsset(Long id) {
        return workOrderRepository.findByAsset_Id(id);
    }

    public Collection<WorkOrder> findByAssetAndCreatedAtBetween(Long id, Date start, Date end) {
        return workOrderRepository.findByAsset_IdAndCreatedAtBetween(id, start, end);
    }

    public Page<WorkOrder> findLastByPM(Long id, int count) {
        return workOrderRepository.findByParentPreventiveMaintenance_Id(id, PageRequest.of(0, count,
                Sort.by(Sort.Direction.DESC, "createdAt")));
    }

    public Collection<WorkOrder> findByLocation(Long id) {
        return workOrderRepository.findByLocation_Id(id);
    }

    public Page<WorkOrder> findBySearchCriteria(SearchCriteria searchCriteria, User user) {
        SpecificationBuilder<WorkOrder> builder = new SpecificationBuilder<>();
        searchCriteria.getFilterFields().forEach(builder::with);
        // Customer Scope como Specification dedicada, ANDada por fora da
        // arvore de FilterField/alternatives do request - ver
        // CustomerScopeService.customerScopeSpecification.
        Specification<WorkOrder> scopeSpec = customerScopeService.customerScopeSpecification(user, "customers");
        if (scopeSpec != null) {
            builder.with(scopeSpec);
        }
        Pageable page = PageRequest.of(searchCriteria.getPageNum(), searchCriteria.getPageSize(),
                searchCriteria.getDirection(), searchCriteria.getSortField());
        Specification<WorkOrder> spec = builder.build();
        Specification<WorkOrder> distinctSpec = (root, query, cb) -> {
            // DISTINCT only on the count query: PostgreSQL rejects SELECT DISTINCT when the
            // ORDER BY column comes from a JOIN (e.g. primaryUser.firstName) and is not in the
            // select list (error 42P10). Restored fix originally validated on 2026-06-19 (F5 sync).
            if (query.getResultType() == Long.class) {
                query.distinct(true);
            }
            return spec.toPredicate(root, query, cb);
        };
        return workOrderRepository.findAll(distinctSpec, page);
    }

    public void save(WorkOrder workOrder) {
        workOrderRepository.save(workOrder);
    }

    public List<WorkOrder> saveAll(List<WorkOrder> workOrders) {
        return workOrderRepository.saveAll(workOrders);
    }


    @Transactional
    public WorkOrder saveAndFlushWithWebhook(WorkOrder workOrder, Company company, WorkOrder originalWorkOrder) {
        Collection<WOField> changedFields = detectChangedFieldsFromEntity(originalWorkOrder, workOrder);
        boolean statusChanged = !Objects.equals(originalWorkOrder.getStatus(), workOrder.getStatus());
        Long originalCategoryId = originalWorkOrder.getCategory() != null ? originalWorkOrder.getCategory().getId() :
                null;
        Long newCategoryId = workOrder.getCategory() != null ? workOrder.getCategory().getId() : null;
        boolean categoryChanged = !Objects.equals(originalCategoryId, newCategoryId);
        WorkOrder updatedWorkOrder = workOrderRepository.saveAndFlush(workOrder);
        em.refresh(updatedWorkOrder);
        notificationService.notifyWorkOrderChanged(originalWorkOrder.getUsers(), updatedWorkOrder.getId());
        Object serializedWorkOrder = workOrderMapper.toShowDto(updatedWorkOrder);
        Map<String, Object> webhookPayload = new HashMap<>();
        webhookPayload.put("workOrderId", updatedWorkOrder.getId());
        webhookPayload.put("workOrderTitle", updatedWorkOrder.getTitle());
        webhookPayload.put("previousStatus", originalWorkOrder.getStatus());
        webhookPayload.put("newStatus", updatedWorkOrder.getStatus());

        webhookDispatchService.dispatchWebhook(company, WebhookEvent.WORK_ORDER_CHANGE, webhookPayload,
                "changedWorkOrder", serializedWorkOrder, changedFields, null, null, null, null);

        if (statusChanged) {
            webhookDispatchService.dispatchWebhook(company, WebhookEvent.WORK_ORDER_STATUS_CHANGE, webhookPayload,
                    "changedWorkOrder", serializedWorkOrder, changedFields, null,
                    updatedWorkOrder.getStatus(), null, null);
        }

        if (categoryChanged) {
            webhookPayload.put("previousCategoryId", originalCategoryId);
            webhookPayload.put("newCategoryId", newCategoryId);
            webhookPayload.put("newCategoryName", updatedWorkOrder.getCategory() != null ?
                    updatedWorkOrder.getCategory().getName() : null);
            WorkOrderCategory newCategory = updatedWorkOrder.getCategory();
            Collection<WorkOrderCategory> categories = newCategory != null ? Collections.singletonList(newCategory) :
                    Collections.emptyList();
            webhookDispatchService.dispatchWebhook(company, WebhookEvent.NEW_CATEGORY_ON_WORK_ORDER, webhookPayload,
                    "changedWorkOrder", serializedWorkOrder, changedFields, null, null, categories, null);
        }

        return updatedWorkOrder;
    }

    public WorkOrderPostDTO getWorkOrderFromWorkOrderBase(WorkOrderBase workOrderBase) {
        WorkOrderPostDTO workOrder = new WorkOrderPostDTO();
        workOrder.setTitle(workOrderBase.getTitle());
        workOrder.setDescription(workOrderBase.getDescription());
        workOrder.setPriority(workOrderBase.getPriority());
        workOrder.setImage(workOrderBase.getImage());
        workOrder.setCompany(workOrderBase.getCompany());
        workOrder.getFiles().addAll(workOrderBase.getFiles());
        workOrder.setAsset(workOrderBase.getAsset());
        workOrder.setLocation(workOrderBase.getLocation());
        workOrder.setPrimaryUser(workOrderBase.getPrimaryUser());
        workOrder.setTeam(workOrderBase.getTeam());
        workOrder.setCategory(workOrderBase.getCategory());
        workOrder.getAssignedTo().addAll(workOrderBase.getAssignedTo());
        workOrder.setEstimatedDuration(workOrderBase.getEstimatedDuration());
        workOrder.setCustomers(new ArrayList<>(workOrderBase.getCustomers()));
        workOrder.getCustomFieldValues().addAll(workOrderBase.getCustomFieldValues());
        workOrder.setCustomFields(workOrderBase.getCustomFieldValues().stream().map(customFieldValue -> {
            CustomFieldValuePostDTO customFieldValuePostDTO = new CustomFieldValuePostDTO();
            customFieldValuePostDTO.setId(customFieldValue.getCustomField().getId());
            customFieldValuePostDTO.setValue(customFieldValue.getValue());
            return customFieldValuePostDTO;
        }).collect(Collectors.toList()));
        return workOrder;
    }

    public Collection<WorkOrder> findByPrimaryUser(Long id) {
        return workOrderRepository.findByPrimaryUser_Id(id);
    }

    public Collection<WorkOrder> findByAssignedToUser(Long id) {
        return workOrderRepository.findByAssignedToUser(id);
    }

    public Collection<WorkOrder> findByCompletedBy(Long id) {
        return workOrderRepository.findByCompletedBy_Id(id);
    }

    public Collection<WorkOrder> findByPriorityAndCompany(Priority priority, Long companyId) {
        return workOrderRepository.findByPriorityAndCompany_Id(priority, companyId);
    }

    public Collection<WorkOrder> findByPriorityAndCompanyAndCreatedAtBetween(Priority priority, Long companyId,
                                                                             Date start, Date end) {
        return workOrderRepository.findByPriorityAndCompany_IdAndCreatedAtBetween(priority, companyId, start, end);
    }

    public Collection<WorkOrder> findByCategory(Long id) {
        return workOrderRepository.findByCategory_Id(id);
    }

    public Collection<WorkOrder> findByCategoryAndCreatedAtBetween(Long id, Date start, Date end) {
        return workOrderRepository.findByCategory_IdAndCreatedAtBetween(id, start, end);
    }

    public Collection<WorkOrder> findByCompletedOnBetweenAndCompany(Date date1, Date date2, Long companyId) {
        return workOrderRepository.findByCompletedOnBetweenAndCompany_Id(date1, date2, companyId);
    }

    public Pair<Long, Long> getLaborCostAndTime(Collection<WorkOrder> workOrders) {
        Collection<Long> laborCostsArray = new ArrayList<>();
        Collection<Long> laborTimesArray = new ArrayList<>();
        workOrders.forEach(workOrder -> {
                    Collection<Labor> labors = laborService.findByWorkOrder(workOrder.getId());
                    long laborsCosts =
                            labors.stream().mapToLong(labor -> labor.getHourlyRate() * labor.getDuration() / 3600).sum();
                    long laborTimes = labors.stream().mapToLong(Labor::getDuration).sum();
                    laborCostsArray.add(laborsCosts);
                    laborTimesArray.add(laborTimes);
                }
        );
        long laborCost = laborCostsArray.stream().mapToLong(value -> value).sum();
        long laborTimes = laborTimesArray.stream().mapToLong(value -> value).sum();

        return Pair.of(laborCost, laborTimes);
    }

    public double getAdditionalCost(Collection<WorkOrder> workOrders) {
        Collection<Double> costs = workOrders.stream().map(workOrder -> {
                    Collection<AdditionalCost> additionalCosts =
                            additionalCostService.findByWorkOrder(workOrder.getId());
                    return additionalCosts.stream().mapToDouble(Cost::getCost).sum();
                }
        ).collect(Collectors.toList());
        return costs.stream().mapToDouble(value -> value).sum();
    }

    public double getPartCost(Collection<WorkOrder> workOrders) {
        Collection<Double> costs = workOrders.stream().map(workOrder -> {
                    Collection<PartQuantity> partQuantities = partQuantityService.findByWorkOrder(workOrder.getId());
                    return partQuantities.stream().mapToDouble(partQuantity -> partQuantity.getPart().getCost() * partQuantity.getQuantity()).sum();
                }
        ).collect(Collectors.toList());
        return costs.stream().mapToDouble(value -> value).sum();
    }

    public double getAllCost(Collection<WorkOrder> workOrders, boolean includeLaborCost) {
        return getPartCost(workOrders) + getAdditionalCost(workOrders) + (includeLaborCost ?
                getLaborCostAndTime(workOrders).getFirst() : 0);
    }

    public Collection<WorkOrder> findByCreatedBy(Long id) {
        return workOrderRepository.findByCreatedBy(id);
    }

    public boolean isWorkOrderInCompany(WorkOrder workOrder, long companyId, boolean optional) {
        if (optional) {
            Optional<WorkOrder> optionalWorkOrder = workOrder == null ? Optional.empty() : findById(workOrder.getId());
            return workOrder == null || (optionalWorkOrder.isPresent() && optionalWorkOrder.get().getCompany().getId().equals(companyId));
        } else {
            Optional<WorkOrder> optionalWorkOrder = findById(workOrder.getId());
            return optionalWorkOrder.isPresent() && optionalWorkOrder.get().getCompany().getId().equals(companyId);
        }
    }

    public Collection<WorkOrder> findByDueDateBetweenAndCompany(Date date1, Date date2, Long id) {
        return workOrderRepository.findByDueDateBetweenAndCompany_Id(date1, date2, id);
    }

    public void importWorkOrder(WorkOrder workOrder, WorkOrderImportDTO dto, Company company) {
        checkUsageBasedLimit(company);
        Helper.populateWorkOrderBaseFromImportDTO(workOrder, dto, company, locationService, teamService, userService,
                assetService, workOrderCategoryService);
        workOrder.setCompany(company);
        workOrder.setDueDate(Helper.getDateFromExcelDate(dto.getDueDate()));
        workOrder.setCustomId(getWorkOrderNumber(company));
        // requiredSignature do import continua vindo so da propria linha (dto),
        // exatamente como antes desta sprint - a coluna do CSV nao distingue
        // "nao informado" de "informado como false" (Helper.getBooleanFromString
        // trata ambos como false), entao nao da pra saber se e seguro deixar a
        // categoria complementar esse valor especifico. O snapshot logo abaixo
        // ainda assim aplica os outros 6 requisitos (sem coluna propria no
        // import) a partir da Category resolvida por
        // populateWorkOrderBaseFromImportDTO, e usa OR tambem para
        // requiredSignature - nunca desliga o que a linha do import definiu,
        // so liga o que a categoria pedir a mais.
        workOrder.setRequiredSignature(Helper.getBooleanFromString(dto.getRequiredSignature()));
        applyCategoryCompletionRequirementsSnapshot(workOrder, workOrder.getCategory());

        Optional<User> optionalCompletedBy = userService.findByEmailAndCompany(dto.getCompletedByEmail(),
                company.getId());
        optionalCompletedBy.ifPresent(workOrder::setCompletedBy);
        workOrder.setCompletedOn(Helper.getDateFromExcelDate(dto.getCompletedOn()));
        workOrder.setArchived(Helper.getBooleanFromString(dto.getArchived()));
        workOrder.setStatus(Status.getStatusFromString(dto.getStatus()));
        workOrder.setFeedback(dto.getFeedback());
        List<Customer> customers = new ArrayList<>();
        dto.getCustomersNames().forEach(name -> {
            Optional<Customer> optionalCustomer = customerService.findByNameIgnoreCaseAndCompany(name, company.getId());
            optionalCustomer.ifPresent(customers::add);
        });
        workOrder.setCustomers(customers);
    }

    public Collection<WorkOrder> findByCreatedByAndCreatedAtBetween(Long id, Date date1, Date date2) {
        return workOrderRepository.findByCreatedByAndCreatedAtBetween(id, date1, date2);
    }

    public Collection<WorkOrder> findByCompletedByAndCreatedAtBetween(Long id, Date date1, Date date2) {
        return workOrderRepository.findByCompletedBy_IdAndCreatedAtBetween(id, date1, date2);
    }

    public SearchCriteria getSearchCriteria(User user, SearchCriteria searchCriteria) {
        if (user.getRole().getRoleType().equals(RoleType.ROLE_CLIENT)) {
            searchCriteria.filterCompany(user);
            if (user.getRole().getViewPermissions().contains(PermissionEntity.WORK_ORDERS)) {
                boolean canViewOthers = user.getRole().getViewOtherPermissions().contains(PermissionEntity.WORK_ORDERS);
                if (!canViewOthers) {
                    searchCriteria.getFilterFields().add(FilterField.builder()
                            .field("createdBy")
                            .value(user.getId())
                            .operation("eq")
                            .values(new ArrayList<>())
                            .alternatives(Arrays.asList(
                                    FilterField.builder()
                                            .field("assignedTo")
                                            .operation("inm")
                                            .joinType(JoinType.LEFT)
                                            .value("")
                                            .values(Collections.singletonList(user.getId())).build(),
                                    FilterField.builder()
                                            .field("primaryUser")
                                            .operation("eq")
                                            .value(user.getId())
                                            .values(Collections.singletonList(user.getId())).build(),
                                    FilterField.builder()
                                            .field("team")
                                            .operation("in")
                                            .value("")
                                            .values(teamService.findByUser(user.getId()).stream().map(Team::getId).collect(Collectors.toList())).build()
                            )).build());
                } else if (searchCriteria.getFilterFields().stream().anyMatch(filterField -> filterField.getField().equals("assignedToUser"))) {
                    searchCriteria.getFilterFields().add(
                            FilterField.builder()
                                    .field("assignedTo")
                                    .operation("inm")
                                    .joinType(JoinType.LEFT)
                                    .value("")
                                    .values(Collections.singletonList(user.getId()))
                                    .alternatives(
                                            Arrays.asList(FilterField.builder()
                                                            .field("primaryUser")
                                                            .operation("eq")
                                                            .value(user.getId())
                                                            .values(Collections.singletonList(user.getId())).build(),
                                                    FilterField.builder()
                                                            .field("team")
                                                            .operation("in")
                                                            .value("")
                                                            .values(teamService.findByUser(user.getId()).stream().map(Team::getId).collect(Collectors.toList())).build()

                                            )).build());
                }

            } else if (user.getRole().getCode().equals(RoleCode.REQUESTER)) {
                searchCriteria.getFilterFields().add(FilterField.builder()
                        .field("parentRequest.createdBy")
                        .value(user.getId())
                        .operation("eq")
                        .values(new ArrayList<>()).build());
                // Customer Scope NAO e' mais aplicado aqui como FilterField -
                // vira uma Specification dedicada, ANDada em findBySearchCriteria
                // (e em countUrgent, que tambem usa este metodo mas nao passa
                // pelo findBySearchCriteria) - ver
                // CustomerScopeService.customerScopeSpecification.
            }
            searchCriteria.getFilterFields().
                    removeIf(filterField -> filterField.getField().equals("assignedToUser"));
//            else throw new CustomException("Access Denied", HttpStatus.FORBIDDEN); //Work order is viewed by everyone
        }
        return searchCriteria;
    }

    public Integer countUrgent(User user) {
        SpecificationBuilder<WorkOrder> builder = new SpecificationBuilder<>();
        SearchCriteria searchCriteria = new SearchCriteria();
        searchCriteria.getFilterFields().addAll(Arrays.asList(FilterField.builder()
                        .field("dueDate")
                        .value(Helper.addSeconds(new Date(), 2 * 24 * 3600))
                        .operation("le").build(),
                FilterField.builder().field("status")
                        .value(Status.COMPLETE)
                        .operation("ne")
                        .build()));
        searchCriteria = getSearchCriteria(user, searchCriteria);
        searchCriteria.getFilterFields().forEach(builder::with);
        // getSearchCriteria nao aplica mais Customer Scope como FilterField -
        // aplica aqui como Specification dedicada (mesmo mecanismo de
        // findBySearchCriteria).
        Specification<WorkOrder> scopeSpec = customerScopeService.customerScopeSpecification(user, "customers");
        if (scopeSpec != null) {
            builder.with(scopeSpec);
        }
        return Math.toIntExact(workOrderRepository.count(builder.build()));
    }

    public Collection<WorkOrder> findByCompanyAndCreatedAtBetween(Long id, Date start, Date end) {
        return workOrderRepository.findByCompany_IdAndCreatedAtBetween(id, start, end);
    }

    // Existing callers retain completed-only behavior; bulk can explicitly include all statuses.
    // start e' inclusivo, end e' EXCLUSIVO de proposito: o chamador (relatorio
    // em massa) resolve datas civis pro instante UTC certo no timezone da
    // empresa e ja manda o inicio do dia seguinte ao ultimo dia como "end" -
    // usar '<' aqui evita depender de 23:59:59.999 (que quebraria se a coluna
    // tivesse mais precisao que milissegundos).
    public List<WorkOrder> findCompletedByCustomersAndPeriod(List<Long> customerIds,
                                                              com.grash.dto.workOrder.report.WorkOrderOperationalReportPeriodField periodField,
                                                              Date start, Date end, Long companyId) {
        return findByCustomersAndPeriod(customerIds, periodField, start, end, companyId,
                com.grash.dto.workOrder.report.WorkOrderBulkReportScope.COMPLETED);
    }

    public List<WorkOrder> findByCustomersAndPeriod(List<Long> customerIds,
            com.grash.dto.workOrder.report.WorkOrderOperationalReportPeriodField periodField,
            Date start, Date end, Long companyId,
            com.grash.dto.workOrder.report.WorkOrderBulkReportScope scope) {
        if (scope == null || periodField == null
                || (scope == com.grash.dto.workOrder.report.WorkOrderBulkReportScope.ALL
                    && periodField == com.grash.dto.workOrder.report.WorkOrderOperationalReportPeriodField.COMPLETED_ON)) {
            throw new CustomException("Filtro de relatorio invalido", HttpStatus.BAD_REQUEST);
        }
        Specification<WorkOrder> spec = (root, query, cb) -> {
            query.distinct(true);
            jakarta.persistence.criteria.Join<WorkOrder, Customer> customerJoin = root.join("customers");
            List<jakarta.persistence.criteria.Predicate> predicates = new ArrayList<>();
            predicates.add(cb.equal(root.get("company").get("id"), companyId));
            if (scope == com.grash.dto.workOrder.report.WorkOrderBulkReportScope.COMPLETED) {
                predicates.add(cb.equal(root.get("status"), Status.COMPLETE));
            }
            predicates.add(customerJoin.get("id").in(customerIds));
            String fieldName = periodField.getFieldName();
            if (start != null) predicates.add(cb.greaterThanOrEqualTo(root.get(fieldName), start));
            if (end != null) predicates.add(cb.lessThan(root.get(fieldName), end));
            return cb.and(predicates.toArray(new jakarta.persistence.criteria.Predicate[0]));
        };
        return workOrderRepository.findAll(spec);
    }

    public Collection<WorkOrder> findByAssignedToUserAndCreatedAtBetween(Long id, Date start, Date end) {
        return workOrderRepository.findByAssignedToUserAndCreatedAtBetween(id, start, end);
    }

    @Autowired
    public void setWebhookDispatchService(WebhookDispatchService webhookDispatchService) {
        this.webhookDispatchService = webhookDispatchService;
    }

    private Collection<WOField> detectPatchDTOChangedFields(WorkOrder original, WorkOrderPatchDTO patch) {
        Collection<WOField> changedFields = new ArrayList<>();

        if (!Objects.equals(
                patch.getAsset() != null ? patch.getAsset().getId() : null,
                original.getAsset() != null ? original.getAsset().getId() : null)) {
            changedFields.add(WOField.ASSET);
        }
        if (!collectionsMatch(patch.getAssignedTo(), original.getAssignedTo(), User::getId)) {
            changedFields.add(WOField.ASSIGNEES);
        }
        if (!Objects.equals(
                patch.getCategory() != null ? patch.getCategory().getId() : null,
                original.getCategory() != null ? original.getCategory().getId() : null)) {
            changedFields.add(WOField.CATEGORY);
        }
        if (!Objects.equals(patch.getDescription(), original.getDescription())) {
            changedFields.add(WOField.DESCRIPTION);
        }
        if (!Objects.equals(patch.getDueDate(), original.getDueDate())) {
            changedFields.add(WOField.DUE_DATE);
        }
        if (!Objects.equals(patch.getEstimatedDuration(), original.getEstimatedDuration())) {
            changedFields.add(WOField.ESTIMATED_DURATION);
        }
        if (!Objects.equals(
                patch.getLocation() != null ? patch.getLocation().getId() : null,
                original.getLocation() != null ? original.getLocation().getId() : null)) {
            changedFields.add(WOField.LOCATION);
        }
        if (!Objects.equals(patch.getPriority(), original.getPriority())) {
            changedFields.add(WOField.PRIORITY);
        }
        if (!Objects.equals(patch.getTitle(), original.getTitle())) {
            changedFields.add(WOField.TITLE);
        }
        if (!Objects.equals(
                patch.getTeam() != null ? patch.getTeam().getId() : null,
                original.getTeam() != null ? original.getTeam().getId() : null)) {
            changedFields.add(WOField.TEAM);
        }
        if (!collectionsMatch(patch.getCustomers(), original.getCustomers(), Customer::getId)) {
            changedFields.add(WOField.CUSTOMERS);
        }

        return changedFields;
    }

    private Collection<WOField> detectChangedFieldsFromEntity(WorkOrder original, WorkOrder updated) {
        Collection<WOField> changedFields = new ArrayList<>();

        if (!Objects.equals(
                original.getAsset() != null ? original.getAsset().getId() : null,
                updated.getAsset() != null ? updated.getAsset().getId() : null)) {
            changedFields.add(WOField.ASSET);
        }
        if (!collectionsMatch(original.getAssignedTo(), updated.getAssignedTo(), User::getId)) {
            changedFields.add(WOField.ASSIGNEES);
        }
        if (!Objects.equals(
                original.getCategory() != null ? original.getCategory().getId() : null,
                updated.getCategory() != null ? updated.getCategory().getId() : null)) {
            changedFields.add(WOField.CATEGORY);
        }
        if (!Objects.equals(original.getDescription(), updated.getDescription())) {
            changedFields.add(WOField.DESCRIPTION);
        }
        if (!Objects.equals(original.getDueDate(), updated.getDueDate())) {
            changedFields.add(WOField.DUE_DATE);
        }
        if (original.getEstimatedDuration() != updated.getEstimatedDuration()) {
            changedFields.add(WOField.ESTIMATED_DURATION);
        }
        if (!Objects.equals(
                original.getLocation() != null ? original.getLocation().getId() : null,
                updated.getLocation() != null ? updated.getLocation().getId() : null)) {
            changedFields.add(WOField.LOCATION);
        }
        if (!Objects.equals(original.getPriority(), updated.getPriority())) {
            changedFields.add(WOField.PRIORITY);
        }
        if (!Objects.equals(original.getTitle(), updated.getTitle())) {
            changedFields.add(WOField.TITLE);
        }
        if (!Objects.equals(
                original.getTeam() != null ? original.getTeam().getId() : null,
                updated.getTeam() != null ? updated.getTeam().getId() : null)) {
            changedFields.add(WOField.TEAM);
        }
        if (!Objects.equals(original.getStatus(), updated.getStatus())) {
            changedFields.add(WOField.STATUS);
        }
        if (!collectionsMatch(original.getCustomers(), updated.getCustomers(), Customer::getId)) {
            changedFields.add(WOField.CUSTOMERS);
        }

        return changedFields;
    }

    private <T> boolean collectionsMatch(Collection<T> a, Collection<T> b, Function<T, Long> idExtractor) {
        if (a == null && b == null) return true;
        if (a == null || b == null) return false;
        if (a.size() != b.size()) return false;
        return a.stream().allMatch(aItem ->
                b.stream().anyMatch(bItem ->
                        idExtractor.apply(bItem).equals(idExtractor.apply(aItem))));
    }
}
