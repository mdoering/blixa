package org.catalogueoflife.editor.audit;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.catalogueoflife.editor.discussion.CurrentObjective;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.context.request.RequestContextHolder;
import tools.jackson.databind.ObjectMapper;

// Central, single place that turns a write into one append-only `change` row (see
// V4__change.sql). Write services call record(...) after their mutation succeeds, inside their
// own @Transactional -- propagation = MANDATORY makes that an explicit contract (there is always
// a caller-owned transaction; this never starts its own).
@Service
public class AuditService {

  // Columns present on every audited entity that churn on EVERY write regardless of which "real"
  // field changed (version bumps, modified/modifiedBy get stamped) -- including them in an UPDATE
  // diff would drown out the actual edit, so they're never reported as changed fields.
  private static final Set<String> IGNORED_KEYS = Set.of("version", "modified", "modifiedBy");

  private final ChangeMapper changes;
  private final ObjectMapper objectMapper;
  private final CurrentObjective currentObjective;

  public AuditService(ChangeMapper changes, ObjectMapper objectMapper,
      CurrentObjective currentObjective) {
    this.changes = changes;
    this.objectMapper = objectMapper;
    this.currentObjective = currentObjective;
  }

  // Rows per INSERT, far below the driver's limit of 65535 parameters per statement.
  private static final int BATCH = 500;

  // One changed record: `before` is null for a CREATE, `after` for a DELETE.
  public record Entry(int entityId, Object before, Object after) {}

  @Transactional(propagation = Propagation.MANDATORY)
  public void record(int projectId, int userId, String entityType, int entityId, Operation op,
      Object before, Object after) {
    recordAll(projectId, userId, entityType, op, List.of(new Entry(entityId, before, after)));
  }

  // Many records of one type changed by the same write, e.g. every name of a deleted subtree. The
  // history lists the newest first, so the last entry ends up on top.
  @Transactional(propagation = Propagation.MANDATORY)
  public void recordAll(int projectId, int userId, String entityType, Operation op, List<Entry> entries) {
    if (entries.isEmpty()) {
      return;
    }
    // Resolves (and validates) the X-Objective-Id header of the current request -- see
    // CurrentObjective. Thrown here (400, unknown/non-open objective), this propagates out of the
    // caller's own @Transactional write method and rolls the whole write back: an edit attributed
    // to a stale objective must not persist.
    //
    // CurrentObjective is @RequestScope, so it only resolves inside an HTTP request. Every
    // production write reaches here from a controller, so the guard is always true there. A write
    // made outside any request -- the dev sample-data seeder (DevSampleData), or any future
    // background job -- has no objective by definition, so it records an ungrouped change rather
    // than hitting a ScopeNotActiveException.
    Integer discussionId = RequestContextHolder.getRequestAttributes() != null
        ? currentObjective.resolve(projectId)
        : null;
    for (int from = 0; from < entries.size(); from += BATCH) {
      changes.insertAll(entries.subList(from, Math.min(from + BATCH, entries.size())).stream().map(e -> {
        Change c = new Change();
        c.setProjectId(projectId);
        c.setUserId(userId);
        c.setEntityType(entityType);
        c.setEntityId(e.entityId());
        c.setOperation(op.name());
        c.setDiff(objectMapper.writeValueAsString(payload(op, e)));
        c.setDiscussionId(discussionId);
        return c;
      }).toList());
    }
  }

  private Object payload(Operation op, Entry e) {
    return switch (op) {
      case CREATE -> Map.of("after", toMap(e.after()));
      case DELETE -> Map.of("before", toMap(e.before()));
      case UPDATE -> diffFields(toMap(e.before()), toMap(e.after()));
    };
  }

  // Accepts either a full domain object (converted to a Map via Jackson) or an already-built Map
  // (e.g. the synonym-link "entity", which has no backing POJO) -- null becomes an empty map so
  // CREATE/DELETE's {"after": ...}/{"before": ...} payload is never itself null.
  @SuppressWarnings("unchecked")
  private Map<String, Object> toMap(Object o) {
    if (o == null) {
      return Map.of();
    }
    if (o instanceof Map) {
      return (Map<String, Object>) o;
    }
    return objectMapper.convertValue(o, Map.class);
  }

  private Map<String, Object> diffFields(Map<String, Object> before, Map<String, Object> after) {
    Set<String> keys = new LinkedHashSet<>();
    keys.addAll(before.keySet());
    keys.addAll(after.keySet());
    Map<String, Object> diff = new LinkedHashMap<>();
    for (String key : keys) {
      if (IGNORED_KEYS.contains(key)) {
        continue;
      }
      Object oldValue = before.get(key);
      Object newValue = after.get(key);
      if (!Objects.equals(oldValue, newValue)) {
        Map<String, Object> change = new LinkedHashMap<>();
        change.put("from", oldValue);
        change.put("to", newValue);
        diff.put(key, change);
      }
    }
    return diff;
  }
}
