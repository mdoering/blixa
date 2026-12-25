package org.catalogueoflife.editor.tree;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.catalogueoflife.editor.audit.AuditService;
import org.catalogueoflife.editor.audit.Operation;
import org.catalogueoflife.editor.name.NameUsage;
import org.catalogueoflife.editor.name.NameUsageMapper;
import org.catalogueoflife.editor.name.Pagination;
import org.catalogueoflife.editor.name.homotypy.SynonymyMapper;
import org.catalogueoflife.editor.nomenclature.RelTypes;
import org.catalogueoflife.editor.name.Status;
import org.catalogueoflife.editor.project.ProjectService;
import org.catalogueoflife.editor.project.Role;
import org.catalogueoflife.editor.tree.dto.MoveRequest;
import org.catalogueoflife.editor.tree.dto.PathNode;
import org.catalogueoflife.editor.validation.ValidationEvent;
import org.gbif.txtree.SimpleTreeNode;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

@Service
public class TreeService {

  private final TreeMapper tree;
  private final NameUsageMapper usages;
  private final ProjectService projects;
  private final AuditService audit;
  private final ObjectMapper objectMapper;
  private final ApplicationEventPublisher events;
  private final SynonymyMapper synonymy;

  public TreeService(TreeMapper tree, NameUsageMapper usages, ProjectService projects, AuditService audit,
      ObjectMapper objectMapper, ApplicationEventPublisher events, SynonymyMapper synonymy) {
    this.synonymy = synonymy;
    this.tree = tree;
    this.usages = usages;
    this.projects = projects;
    this.audit = audit;
    this.objectMapper = objectMapper;
    this.events = events;
  }

  public List<TreeNode> listRoots(int actorId, int projectId, int limit, int offset,
      boolean includeUnassessed) {
    projects.requireRole(actorId, projectId); // any member may read
    return tree.findRoots(projectId, Pagination.clampLimit(limit), Pagination.clampOffset(offset),
        includeUnassessed);
  }

  public List<TreeNode> listChildren(int actorId, int projectId, int parentId, int limit, int offset,
      boolean includeUnassessed) {
    projects.requireRole(actorId, projectId);
    return tree.findChildren(projectId, parentId, Pagination.clampLimit(limit),
        Pagination.clampOffset(offset), includeUnassessed);
  }

  public TreeNode node(int actorId, int projectId, int id, boolean includeUnassessed) {
    projects.requireRole(actorId, projectId);
    TreeNode node = tree.findNode(projectId, id, includeUnassessed);
    if (node == null) {
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "name usage not found");
    }
    return node;
  }

  // Builds the accepted subtree rooted at rootId (root included) as a TextTree node tree, each
  // accepted taxon's synonyms nested beneath it: `≡` for those homotypic with it (its homotypic
  // name-relation closure, as on the Synonyms tab), `=` for the rest; extinct taxa get `†`. Any
  // project member may read; 404 if rootId is not an accepted taxon here. The controller streams
  // the returned root via SubtreeTxtree (see TreeController#subtreeTxtree).
  public SimpleTreeNode buildSubtree(int actorId, int projectId, int rootId) {
    projects.requireRole(actorId, projectId);
    List<SubtreeRow> rows = tree.subtreeUsages(projectId, rootId);
    Map<Integer, List<SubtreeRow>> synonyms = new HashMap<>();
    for (SubtreeRow s : tree.synonymsOf(projectId, rows.stream().map(SubtreeRow::id).toList())) {
      synonyms.computeIfAbsent(s.parentId(), k -> new ArrayList<>()).add(s);
    }
    Map<Integer, Set<Integer>> groups = homotypicGroups(projectId);
    Map<Integer, SimpleTreeNode> byId = new HashMap<>();
    SimpleTreeNode root = null;
    for (SubtreeRow r : rows) {
      SimpleTreeNode node = new SimpleTreeNode(r.id(), label(r.scientificName(), r.authorship()),
          r.rank(), Boolean.TRUE.equals(r.extinct()), false, false, false);
      byId.put(r.id(), node);
      Set<Integer> homotypic = groups.getOrDefault(r.id(), Set.of());
      for (SubtreeRow syn : synonyms.getOrDefault(r.id(), List.of())) {
        node.synonyms.add(new SimpleTreeNode(syn.id(), label(syn.scientificName(), syn.authorship()),
            syn.rank(), false, false, homotypic.contains(syn.id()), false));
      }
      if (r.id() == rootId) {
        root = node;
      } else {
        SimpleTreeNode parent = byId.get(r.parentId()); // parent precedes child (depth order)
        if (parent != null) parent.children.add(node);
      }
    }
    if (root == null) {
      throw new ResponseStatusException(HttpStatus.NOT_FOUND,
          "no accepted taxon " + rootId + " in project " + projectId);
    }
    return root;
  }

  // Every name with a homotypic relation, with the names it is connected to by any chain of them.
  private Map<Integer, Set<Integer>> homotypicGroups(int projectId) {
    Map<Integer, Set<Integer>> groups = new HashMap<>();
    for (SynonymyMapper.HomotypicLink l
        : synonymy.findHomotypicLinks(projectId, RelTypes.HOMOTYPIC_LABELS)) {
      Set<Integer> a = groups.computeIfAbsent(l.usageId(), k -> new HashSet<>(Set.of(k)));
      Set<Integer> b = groups.computeIfAbsent(l.relatedUsageId(), k -> new HashSet<>(Set.of(k)));
      if (a != b) {
        Set<Integer> larger = a.size() < b.size() ? b : a;
        Set<Integer> smaller = larger == a ? b : a;
        larger.addAll(smaller);
        smaller.forEach(id -> groups.put(id, larger));
      }
    }
    return groups;
  }

  private static String label(String name, String authorship) {
    return (authorship == null || authorship.isBlank()) ? name : name + " " + authorship;
  }

  public List<PathNode> path(int actorId, int projectId, int id) {
    projects.requireRole(actorId, projectId);
    List<PathNode> path = tree.findPath(projectId, id);
    if (path.isEmpty()) {
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "name usage not found");
    }
    return path;
  }

  // Cycle-safe reparent: requires owner/editor; the moved usage and (if given) the new parent
  // must both be ACCEPTED usages in this project; the new parent may not be the node itself or
  // one of its own descendants (that would detach the moved subtree from the tree root by making
  // it its own ancestor); parentId == null moves the node to the top level (a new root). The
  // actual UPDATE is optimistic-locked (TreeMapper.reparent) -- 0 rows means a concurrent edit
  // raced us, surfaced as 409 rather than silently doing nothing.
  @Transactional
  public void move(int actorId, int projectId, int id, MoveRequest req) {
    requireEditor(actorId, projectId);
    // Serializes reparents within this project for the rest of the transaction (see
    // TreeMapper.lockProject) so the isDescendant check below and the reparent write are atomic
    // with respect to any other concurrent move/create/update touching this project's tree.
    tree.lockProject(projectId);
    NameUsage moved = usages.findByIdInProject(projectId, id);
    // Only tree nodes (ACCEPTED or UNASSESSED "provisionally accepted") carry a parent_id and can
    // be reparented; synonyms/misapplied attach via synonym_accepted, not the tree.
    if (moved == null || !moved.getStatus().isTaxon()) {
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "name usage not found");
    }
    Integer parentId = req.parentId();
    if (parentId != null) {
      if (parentId == id) {
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "a usage cannot be its own parent");
      }
      NameUsage parent = usages.findByIdInProject(projectId, parentId);
      // Same backbone rule as NameUsageService.requireValidParent: an accepted taxon's parent must
      // be accepted; an unassessed taxon may hang under an accepted OR an unassessed parent.
      boolean parentOk = parent != null && (parent.getStatus() == Status.ACCEPTED
          || (moved.getStatus() == Status.UNASSESSED && parent.getStatus() == Status.UNASSESSED));
      if (!parentOk) {
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, moved.getStatus() == Status.UNASSESSED
            ? "the parent of an unassessed taxon must be accepted or unassessed"
            : "the parent of an accepted taxon must be accepted");
      }
      if (tree.isDescendant(projectId, id, parentId)) {
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "would create a cycle");
      }
    }
    // Snapshot BEFORE the reparent UPDATE below: reparent() mutates the row directly in SQL
    // (never touching `moved` in memory), so `moved` itself would still look like a valid
    // pre-move snapshot -- but relying on that is fragile since it only stays correct as long as
    // no code path re-fetches/mutates `moved` in place first. Converting to a Map here makes the
    // audit snapshot explicit and independent, mirroring ReferenceService.update/NameUsageService.update.
    @SuppressWarnings("unchecked")
    Map<String, Object> before = objectMapper.convertValue(moved, Map.class);
    int updated = tree.reparent(projectId, id, parentId, req.version());
    if (updated == 0) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "conflict: stale version");
    }
    NameUsage after = usages.findByIdInProject(projectId, id);
    audit.record(projectId, actorId, "name_usage", id, Operation.UPDATE, before, after);
    events.publishEvent(ValidationEvent.forUsage(projectId, id));
  }

  private void requireEditor(int actorId, int projectId) {
    String role = projects.requireRole(actorId, projectId);
    if (!role.equals(Role.OWNER.dbValue()) && !role.equals(Role.EDITOR.dbValue())) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "owner or editor required");
    }
  }
}
