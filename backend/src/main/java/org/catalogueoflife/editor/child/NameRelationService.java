package org.catalogueoflife.editor.child;

import java.util.List;
import org.catalogueoflife.editor.audit.AuditService;
import org.catalogueoflife.editor.audit.Operation;
import org.catalogueoflife.editor.child.dto.NameRelationRequest;
import org.catalogueoflife.editor.child.dto.NameRelationResponse;
import org.catalogueoflife.editor.name.IdSeqMapper;
import org.catalogueoflife.editor.name.NameUsageMapper;
import org.catalogueoflife.editor.name.ReferenceLinks;
import org.catalogueoflife.editor.project.ProjectService;
import org.catalogueoflife.editor.project.Role;
import org.catalogueoflife.editor.validation.ValidationEvent;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

// Name relations (basionym, homotypic, spelling correction, ...) between two name usages. Applies to
// any usage. Follows the shared child-entity pattern (see the child-entities spec).
@Service
public class NameRelationService {

  private static final String ENTITY = "name_relation";

  private final NameRelationMapper mapper;
  private final NameUsageMapper usages;
  private final IdSeqMapper idSeq;
  private final ProjectService projects;
  private final AuditService audit;
  private final ReferenceLinks referenceLinks;
  private final ApplicationEventPublisher events;

  public NameRelationService(NameRelationMapper mapper, NameUsageMapper usages, IdSeqMapper idSeq,
      ProjectService projects, AuditService audit, ReferenceLinks referenceLinks,
      ApplicationEventPublisher events) {
    this.mapper = mapper;
    this.usages = usages;
    this.idSeq = idSeq;
    this.projects = projects;
    this.audit = audit;
    this.referenceLinks = referenceLinks;
    this.events = events;
  }

  public List<NameRelationResponse> list(int userId, int projectId, int usageId) {
    projects.requireRole(userId, projectId);
    requireUsage(projectId, usageId);
    return mapper.findByUsage(projectId, usageId);
  }

  // Relations owned by other usages whose target is this usage (read-only reverse view).
  public List<NameRelationResponse> listReverse(int userId, int projectId, int usageId) {
    projects.requireRole(userId, projectId);
    requireUsage(projectId, usageId);
    return mapper.findByRelated(projectId, usageId);
  }

  @Transactional
  public NameRelationResponse create(int userId, int projectId, int usageId, NameRelationRequest req) {
    requireEditor(userId, projectId);
    requireUsage(projectId, usageId);
    if (req.relatedUsageId() != null) {
      requireUsage(projectId, req.relatedUsageId());
    }
    referenceLinks.require(projectId, req.referenceId());
    int id = idSeq.allocate(projectId, ENTITY);
    mapper.insert(projectId, id, usageId, req, userId);
    NameRelationResponse after = mapper.findById(projectId, id);
    audit.record(projectId, userId, ENTITY, id, Operation.CREATE, null, after);
    events.publishEvent(ValidationEvent.forUsage(projectId, usageId));
    return after;
  }

  @Transactional
  public NameRelationResponse update(int userId, int projectId, int usageId, int id,
      NameRelationRequest req) {
    requireEditor(userId, projectId);
    NameRelationResponse before = requireInProject(projectId, id);
    if (req.relatedUsageId() != null) {
      requireUsage(projectId, req.relatedUsageId());
    }
    referenceLinks.require(projectId, req.referenceId());
    if (mapper.update(projectId, id, req, userId) == 0) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "conflict: stale version");
    }
    NameRelationResponse after = mapper.findById(projectId, id);
    audit.record(projectId, userId, ENTITY, id, Operation.UPDATE, before, after);
    events.publishEvent(ValidationEvent.forUsage(projectId, usageId));
    return after;
  }

  @Transactional
  public void delete(int userId, int projectId, int usageId, int id) {
    requireEditor(userId, projectId);
    NameRelationResponse before = requireInProject(projectId, id);
    mapper.delete(projectId, id);
    audit.record(projectId, userId, ENTITY, id, Operation.DELETE, before, null);
    events.publishEvent(ValidationEvent.forUsage(projectId, before.usageId()));
  }

  /**
   * Deletes the relation only if it still has the given version; returns false when it is missing
   * or was changed. Audits like {@link #delete} but publishes no validation event: a caller deleting
   * many relations publishes one {@code BulkValidationEvent} for all of them instead. Must run
   * inside the caller's transaction, which should be rolled back on false when deleting several
   * relations all-or-nothing.
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public boolean deleteWithAudit(int userId, int projectId, NameRelationResponse before) {
    if (mapper.deleteVersioned(projectId, before.id(), before.version()) == 0) {
      return false;
    }
    audit.record(projectId, userId, ENTITY, before.id(), Operation.DELETE, before, null);
    return true;
  }

  private void requireUsage(int projectId, int usageId) {
    if (usages.findByIdInProject(projectId, usageId) == null) {
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "name usage not found");
    }
  }

  private NameRelationResponse requireInProject(int projectId, int id) {
    NameRelationResponse r = mapper.findById(projectId, id);
    if (r == null) {
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "name relation not found");
    }
    return r;
  }

  private void requireEditor(int userId, int projectId) {
    String role = projects.requireRole(userId, projectId);
    if (!role.equals(Role.OWNER.dbValue()) && !role.equals(Role.EDITOR.dbValue())) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "owner or editor required");
    }
  }
}
