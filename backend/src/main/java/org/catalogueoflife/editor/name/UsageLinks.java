package org.catalogueoflife.editor.name;

import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.catalogueoflife.editor.audit.AuditService;
import org.catalogueoflife.editor.audit.Operation;
import org.springframework.stereotype.Component;

// The links between names -- parents and synonym links -- that deleting, demoting or merging a name
// changes for others. Each change is logged. Call inside the caller's transaction.
@Component
public class UsageLinks {

  private static final String SYNONYM_LINK_ENTITY = "synonym_link";

  private final NameUsageMapper usages;
  private final AuditService audit;

  public UsageLinks(NameUsageMapper usages, AuditService audit) {
    this.usages = usages;
    this.audit = audit;
  }

  // Moves every direct child of `from` under `to` (null = root) and returns the children's ids.
  public List<Integer> moveChildren(int userId, int projectId, int from, Integer to) {
    List<Integer> children = usages.findChildIds(projectId, from);
    if (!children.isEmpty()) {
      usages.reparentChildren(projectId, from, to, userId);
      Map<String, Object> before = Map.of("parentId", from);
      Map<String, Object> after = Collections.singletonMap("parentId", to);
      audit.recordAll(projectId, userId, "name_usage", Operation.UPDATE,
          children.stream().map(c -> new AuditService.Entry(c, before, after)).toList());
    }
    return children;
  }

  // Logs created or deleted synonym links, each under its synonym.
  public void log(int userId, int projectId, Operation op, Collection<SynAccLink> links) {
    audit.recordAll(projectId, userId, SYNONYM_LINK_ENTITY, op, links.stream().map(l -> {
      Map<String, Object> accepted = Map.of("acceptedId", l.acceptedId());
      return new AuditService.Entry(l.synonymId(), op == Operation.CREATE ? null : accepted,
          op == Operation.CREATE ? accepted : null);
    }).toList());
  }
}
