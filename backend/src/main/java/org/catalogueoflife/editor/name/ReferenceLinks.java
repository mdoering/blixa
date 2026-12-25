package org.catalogueoflife.editor.name;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;
import org.catalogueoflife.editor.audit.AuditService;
import org.catalogueoflife.editor.audit.Operation;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

// Links from names and their records (distributions, type material, ...) to a reference.
@Component
public class ReferenceLinks {

  // One record citing a reference: its change log entity type and id.
  public record Citing(String entity, int id) {}

  private final ReferenceMapper references;
  private final NameUsageMapper usages;
  private final AuditService audit;

  public ReferenceLinks(ReferenceMapper references, NameUsageMapper usages, AuditService audit) {
    this.references = references;
    this.usages = usages;
    this.audit = audit;
  }

  // 400 unless the reference exists in this project; null (no reference) is fine. The foreign keys
  // enforce the same, but would answer with a server error.
  public void require(int projectId, Integer refId) {
    if (refId != null && references.findByIdInProject(projectId, refId) == null) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "reference not in project: " + refId);
    }
  }

  // Logs, for everything that cites this reference, that it now cites `newId` instead, or nothing if
  // null. Call BEFORE the change: afterwards the links can't be told any more.
  public void logRelinked(int userId, int projectId, int refId, Integer newId) {
    Map<Integer, Map<String, Object>> before = new LinkedHashMap<>();
    Map<Integer, Map<String, Object>> after = new LinkedHashMap<>();
    for (int id : usages.findIdsByPublishedInReference(projectId, refId)) {
      before.computeIfAbsent(id, k -> new LinkedHashMap<>()).put("publishedInReferenceId", refId);
      after.computeIfAbsent(id, k -> new LinkedHashMap<>()).put("publishedInReferenceId", newId);
    }
    for (NameUsage u : usages.findReferenceIdsCiting(projectId, refId)) {
      List<Integer> ids = u.getReferenceId().stream()
          .map(r -> r == refId ? newId : r).filter(Objects::nonNull).distinct().toList();
      before.computeIfAbsent(u.getId(), k -> new LinkedHashMap<>()).put("referenceId", u.getReferenceId());
      after.computeIfAbsent(u.getId(), k -> new LinkedHashMap<>()).put("referenceId", ids);
    }
    audit.recordAll(projectId, userId, "name_usage", Operation.UPDATE, before.keySet().stream()
        .map(id -> new AuditService.Entry(id, before.get(id), after.get(id))).toList());

    Map<String, Object> cited = Map.of("referenceId", refId);
    Map<String, Object> relinked = Collections.singletonMap("referenceId", newId);
    references.findRecordsCiting(projectId, refId).stream()
        .collect(Collectors.groupingBy(Citing::entity, LinkedHashMap::new, Collectors.toList()))
        .forEach((entity, records) -> audit.recordAll(projectId, userId, entity, Operation.UPDATE,
            records.stream().map(r -> new AuditService.Entry(r.id(), cited, relinked)).toList()));
  }
}
