package org.catalogueoflife.editor.name;

import java.util.Comparator;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import life.catalogue.api.vocab.Environment;
import life.catalogue.api.vocab.Gender;
import life.catalogue.api.vocab.NomStatus;
import org.catalogueoflife.editor.audit.AuditService;
import org.catalogueoflife.editor.audit.Operation;
import org.catalogueoflife.editor.child.ChildRecords;
import org.catalogueoflife.editor.lock.LockMapper;
import org.catalogueoflife.editor.name.dto.BulkStatusRequest;
import org.catalogueoflife.editor.name.dto.CreateNameUsageRequest;
import org.catalogueoflife.editor.name.dto.CreateReferenceRequest;
import org.catalogueoflife.editor.name.dto.DemoteRequest;
import org.catalogueoflife.editor.name.dto.GenusLinkRequest;
import org.catalogueoflife.editor.name.dto.IdentifiersRequest;
import org.catalogueoflife.editor.name.dto.LinkGeneraResponse;
import org.catalogueoflife.editor.name.dto.NameUsageResponse;
import org.catalogueoflife.editor.name.dto.PromoteRequest;
import org.catalogueoflife.editor.name.dto.ReferenceIdsRequest;
import org.catalogueoflife.editor.name.dto.UsageCounts;
import org.catalogueoflife.editor.name.dto.TaxonInfoRequest;
import org.catalogueoflife.editor.name.dto.UpdateNameUsageRequest;
import org.catalogueoflife.editor.name.dto.UsagePage;
import org.catalogueoflife.editor.parse.NameParserService;
import org.gbif.nameparser.api.Rank;
import org.catalogueoflife.editor.project.Project;
import org.catalogueoflife.editor.project.ProjectMapper;
import org.catalogueoflife.editor.project.ProjectService;
import org.catalogueoflife.editor.project.Role;
import org.catalogueoflife.editor.tree.TreeMapper;
import org.catalogueoflife.editor.validation.BulkValidationEvent;
import org.catalogueoflife.editor.validation.IssueMapper;
import org.catalogueoflife.editor.validation.ValidationEvent;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Lazy;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

@Service
public class NameUsageService {

  private static final String ENTITY = "name_usage";
  private static final String SYNONYM_LINK_ENTITY = "synonym_link";
  // Names loaded at a time to log a deletion.
  private static final int LOG_BATCH = 1000;

  private final NameUsageMapper usages;
  private final SynonymAcceptedMapper synonymAccepted;
  private final IdSeqMapper idSeq;
  private final ProjectService projects;
  private final ProjectMapper projectMapper;
  private final NameParserService parser;
  private final TreeMapper tree;
  private final AuditService audit;
  private final ObjectMapper objectMapper;
  private final ApplicationEventPublisher events;
  private final IssueMapper issues;
  private final TaxonInfoMapper taxonInfo;
  private final ChildRecords childRecords;
  private final ReferenceLinks referenceLinks;
  private final ReferenceService referenceService;
  private final WebPageClient webPageClient;
  private final LockMapper locks;

  // Self-reference through the Spring proxy so createAndLinkWebReference's @Transactional actually
  // applies when called from addWebReference below -- see ExportRunService/ColMatchJobService's
  // identical `self` field for the same reason: a plain `this.createAndLinkWebReference(...)` call
  // bypasses the proxy entirely and would silently run with NO transaction. @Lazy avoids a circular
  // bean-creation error (this bean depending on itself while still being constructed).
  @Autowired
  @Lazy
  private NameUsageService self;

  public NameUsageService(NameUsageMapper usages, SynonymAcceptedMapper synonymAccepted, IdSeqMapper idSeq,
      ProjectService projects, ProjectMapper projectMapper, NameParserService parser, TreeMapper tree,
      AuditService audit, ObjectMapper objectMapper, ApplicationEventPublisher events, IssueMapper issues,
      TaxonInfoMapper taxonInfo, ChildRecords childRecords,
      ReferenceLinks referenceLinks, ReferenceService referenceService, WebPageClient webPageClient,
      LockMapper locks) {
    this.usages = usages;
    this.synonymAccepted = synonymAccepted;
    this.idSeq = idSeq;
    this.projects = projects;
    this.projectMapper = projectMapper;
    this.parser = parser;
    this.tree = tree;
    this.audit = audit;
    this.objectMapper = objectMapper;
    this.events = events;
    this.issues = issues;
    this.taxonInfo = taxonInfo;
    this.childRecords = childRecords;
    this.referenceLinks = referenceLinks;
    this.referenceService = referenceService;
    this.webPageClient = webPageClient;
    this.locks = locks;
  }

  // Unified list/search backing GET /usages: q/rank/status are each optional and ANDed together
  // (blank/null -> unfiltered). rank/status are validated tolerantly like every other vocab field
  // (VocabParsing; unrecognized -> 400) and then normalized to their STORED string form so the
  // mapper's exact-match filters line up with what's actually in the column -- rank is stored
  // lower-case (see parse/ParsedNameMapping.applyTo), status upper-case (Status.name()), so a
  // caller-supplied "SPECIES" and a stored "species" must be reconciled here, not left to SQL.
  // `total` counts ALL matches for the same filters, ignoring limit/offset.
  public UsagePage searchPage(int userId, int projectId, String q, String rank, String status,
      int limit, int offset) {
    projects.requireRole(userId, projectId);
    String qFilter = (q == null || q.isBlank()) ? null : q;
    String rankFilter = normalizeRankFilter(rank);
    String statusFilter = normalizeStatusFilter(status);
    int clampedLimit = Pagination.clampLimit(limit);
    int clampedOffset = Pagination.clampOffset(offset);
    List<NameUsageResponse> items = usages
        .searchItems(projectId, qFilter, rankFilter, statusFilter, clampedLimit, clampedOffset).stream()
        .map(this::toListResponse)
        .toList();
    long total = usages.countMatches(projectId, qFilter, rankFilter, statusFilter);
    return new UsagePage(items, total);
  }

  private static final org.slf4j.Logger log =
      org.slf4j.LoggerFactory.getLogger(NameUsageService.class);

  // Runaway guard for the unpaginated TSV export below -- the per-project result set is bounded, but
  // never stream an unbounded query; if the cap is ever hit it is logged, not silently truncated.
  private static final int EXPORT_CAP = 100_000;

  // Export variant of searchPage: same q/rank/status filters, but no pagination -- returns every
  // matching row as raw models for the TSV download (see NameUsageController#exportTsv / SearchTsv).
  public List<NameUsage> exportRows(int userId, int projectId, String q, String rank, String status) {
    projects.requireRole(userId, projectId);
    String qFilter = (q == null || q.isBlank()) ? null : q;
    String rankFilter = normalizeRankFilter(rank);
    String statusFilter = normalizeStatusFilter(status);
    List<NameUsage> rows =
        usages.searchItems(projectId, qFilter, rankFilter, statusFilter, EXPORT_CAP, 0);
    if (rows.size() == EXPORT_CAP) {
      log.warn("Name TSV export for project {} hit the {}-row cap; output may be truncated",
          projectId, EXPORT_CAP);
    }
    return rows;
  }

  // Blank/null -> no filter; otherwise the name-parser Rank matching the (case/space/hyphen
  // tolerant) input, re-rendered lower-case to match how rank is actually stored on name_usage.
  private static String normalizeRankFilter(String raw) {
    Rank r = VocabParsing.parse(Rank.class, raw, "rank");
    return r == null ? null : r.name().toLowerCase(Locale.ROOT);
  }

  // Blank/null -> no filter; otherwise the Status enum name (upper-case), matching the stored form.
  private static String normalizeStatusFilter(String raw) {
    Status s = VocabParsing.parse(Status.class, raw, "status");
    return s == null ? null : s.name();
  }

  public NameUsageResponse get(int userId, int projectId, int id) {
    projects.requireRole(userId, projectId);
    Project project = requireProject(projectId);
    return toResponse(requireInProject(projectId, id), project);
  }

  // The usages linked to `id` as synonyms (synonym_accepted.accepted_usage_id = id), ordered by
  // scientificName. Any project member may read; 404 if `id` itself isn't in the project.
  public List<NameUsageResponse> listSynonyms(int userId, int projectId, int id) {
    projects.requireRole(userId, projectId);
    Project project = requireProject(projectId);
    requireInProject(projectId, id);
    return synonymAccepted.findSynonymsOf(projectId, id).stream()
        .map(sid -> toResponse(requireInProject(projectId, sid), project))
        .sorted(Comparator.comparing(NameUsageResponse::scientificName, Comparator.nullsLast(String::compareTo)))
        .toList();
  }

  // Record counts behind each TaxonDetail tab. Any project member may read; 404 if `id` isn't in
  // the project.
  public UsageCounts counts(int userId, int projectId, int id) {
    projects.requireRole(userId, projectId);
    requireInProject(projectId, id);
    return usages.countTabRecords(projectId, id);
  }

  // The accepted usages that `id` points to (synonym_accepted.synonym_id = id), ordered by
  // scientificName. Any project member may read; 404 if `id` itself isn't in the project.
  public List<NameUsageResponse> listAccepted(int userId, int projectId, int id) {
    projects.requireRole(userId, projectId);
    Project project = requireProject(projectId);
    requireInProject(projectId, id);
    return synonymAccepted.findAcceptedFor(projectId, id).stream()
        .map(aid -> toResponse(requireInProject(projectId, aid), project))
        .sorted(Comparator.comparing(NameUsageResponse::scientificName, Comparator.nullsLast(String::compareTo)))
        .toList();
  }

  @Transactional
  public NameUsageResponse create(int userId, int projectId, CreateNameUsageRequest req) {
    requireEditor(userId, projectId);
    Project project = requireProject(projectId);
    Status status = VocabParsing.requireParse(Status.class, req.status(), "status");
    referenceLinks.require(projectId, req.publishedInReferenceId());
    if (req.parentId() != null) {
      // See TreeMapper.lockProject: serializes against concurrent moves/creates/updates that
      // touch this project's tree while we validate+use req.parentId() below.
      tree.lockProject(projectId);
      requireValidParent(projectId, null, req.parentId(), status);
    }
    NameUsage u = new NameUsage();
    u.setProjectId(projectId);
    u.setScientificName(req.scientificName());
    u.setAuthorship(req.authorship());
    u.setRank(req.rank());
    u.setStatus(status);
    u.setParentId(req.parentId());
    u.setNamePhrase(req.namePhrase());
    u.setNomStatus(VocabParsing.parse(NomStatus.class, req.nomStatus(), "nomStatus"));
    u.setPublishedInReferenceId(req.publishedInReferenceId());
    u.setPublishedInYear(req.publishedInYear());
    u.setPublishedInPage(req.publishedInPage());
    u.setPublishedInPageLink(req.publishedInPageLink());
    u.setGender(VocabParsing.parse(Gender.class, req.gender(), "gender"));
    u.setGenderAgreement(req.genderAgreement());
    u.setExtinct(req.extinct());
    u.setEnvironment(parseEnvironments(req.environment()));
    u.setTemporalRangeStart(req.temporalRangeStart());
    u.setTemporalRangeEnd(req.temporalRangeEnd());
    u.setRemarks(req.remarks());
    u.setModifiedBy(userId);
    // parse BEFORE insert so the atomized fields + nameType/parseState are populated on the row.
    parser.parseInto(u, project.getNomCode());
    // allocate the next per-project id BEFORE inserting: name_usage has no DB identity column
    // any more (see V3__name_core.sql), so the app owns id generation via id_seq.
    u.setId(idSeq.allocate(projectId, ENTITY));
    usages.insert(u);
    writeTaxonInfo(u);
    // the version column defaults to 0 in the DB (see V3__name_core.sql); reflect that
    // in the in-memory POJO returned to the caller without a redundant round-trip.
    u.setVersion(0);
    audit.record(projectId, userId, ENTITY, u.getId(), Operation.CREATE, null, u);
    // Published INSIDE this @Transactional method so ValidationTrigger's AFTER_COMMIT listener
    // only ever fires once this create has actually committed (see validation/ValidationTrigger).
    events.publishEvent(ValidationEvent.forUsage(projectId, u.getId()));
    return toResponse(u, project);
  }

  @Transactional
  public NameUsageResponse update(int userId, int projectId, int id, UpdateNameUsageRequest req) {
    requireEditor(userId, projectId);
    Project project = requireProject(projectId);
    Status status = VocabParsing.requireParse(Status.class, req.status(), "status");
    referenceLinks.require(projectId, req.publishedInReferenceId());
    if (req.parentId() != null) {
      // See TreeMapper.lockProject: serializes against concurrent moves/creates/updates that
      // touch this project's tree while we validate+use req.parentId() below.
      tree.lockProject(projectId);
      requireValidParent(projectId, id, req.parentId(), status);
    }
    // Becoming UNASSESSED must not strand accepted children under an unassessed parent.
    requireNoAcceptedChildrenIfUnassessed(projectId, id, status);
    NameUsage u = requireInProject(projectId, id);
    // A plain status edit may only move WITHIN a group (accepted<->unassessed, synonym<->misapplied):
    // crossing the taxon<->synonym boundary must reassign children and set/clear the accepted link,
    // which only demote()/promote() do -- a generic update can't, and silently applying it would
    // leave a malformed synonym (keeps its tree parent + children, no synonym_accepted link). Reject
    // it here, mirroring bulkStatus's parentPreserving guard, so no client can produce that state.
    if (u.getStatus() != status && !parentPreserving(u.getStatus(), status)) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
          "changing between accepted and synonym requires Demote/Promote, not a plain status edit");
    }
    boolean statusChanged = u.getStatus() != status;
    // Snapshot BEFORE mutating u's fields in place below: MyBatis's session-scoped local cache
    // would hand back this SAME cached instance from a second identical findByIdInProject call
    // (no intervening write to invalidate it yet), so re-fetching would alias rather than give an
    // independent "before" object. Converting to a Map here decouples the audit snapshot from u's
    // subsequent mutation.
    @SuppressWarnings("unchecked")
    Map<String, Object> before = objectMapper.convertValue(u, Map.class);
    // The loaded genus token, to detect a genus change below (clear-on-stale of genus_id).
    String oldGenus = u.getGenus();
    boolean reparse = changed(u.getScientificName(), req.scientificName())
        || changed(u.getAuthorship(), req.authorship())
        || changed(u.getRank(), req.rank());
    // Fields NOT set from `req` below (e.g. referenceId) intentionally ride through unchanged from
    // the freshly-loaded `u` above -- the full update(NameUsage) UPDATE (NameUsageMapper.update)
    // writes every column including reference_id = #{referenceId}, so leaving a field unset here
    // (rather than reading it off req) is what stops this generic update from clobbering it; see
    // setReferences/doSetReferences for that field's own dedicated, narrower write path.
    u.setScientificName(req.scientificName());
    u.setAuthorship(req.authorship());
    u.setRank(req.rank());
    u.setStatus(status);
    u.setParentId(req.parentId());
    u.setNamePhrase(req.namePhrase());
    u.setNomStatus(VocabParsing.parse(NomStatus.class, req.nomStatus(), "nomStatus"));
    u.setPublishedInReferenceId(req.publishedInReferenceId());
    u.setPublishedInYear(req.publishedInYear());
    u.setPublishedInPage(req.publishedInPage());
    u.setPublishedInPageLink(req.publishedInPageLink());
    u.setGender(VocabParsing.parse(Gender.class, req.gender(), "gender"));
    u.setGenderAgreement(req.genderAgreement());
    u.setExtinct(req.extinct());
    u.setEnvironment(parseEnvironments(req.environment()));
    u.setTemporalRangeStart(req.temporalRangeStart());
    u.setTemporalRangeEnd(req.temporalRangeEnd());
    u.setEtymology(req.etymology());
    u.setRemarks(req.remarks());
    u.setAlternativeId(req.alternativeId());
    u.setModifiedBy(userId);
    u.setVersion(req.version());
    if (reparse) {
      parser.parseInto(u, project.getNomCode());
    }
    // Clear-on-stale: if the name's genus token changed, the old genus_id link no longer describes
    // this name -- null it (the "Link genera" job or the form re-establishes it). genus_id otherwise
    // rides through unchanged from the loaded row (update() writes genus_id = #{genusId}).
    if (changed(oldGenus, u.getGenus())) {
      u.setGenusId(null);
    }
    int updated = usages.update(u);
    if (updated == 0) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "conflict: stale version");
    }
    writeTaxonInfo(u);
    NameUsage after = requireInProject(projectId, id);
    audit.record(projectId, userId, ENTITY, id, Operation.UPDATE, before, after);
    events.publishEvent(ValidationEvent.forUsage(projectId, id));
    if (statusChanged) {
      // synonym_of_non_accepted is judged on the synonym but depends on its target's status.
      for (int synId : synonymAccepted.findSynonymsOf(projectId, id)) {
        events.publishEvent(ValidationEvent.forUsage(projectId, synId));
      }
    }
    return toResponse(after, project);
  }

  // The two "parent-preserving" status groups: a change WITHIN a group keeps the usage's parent, so
  // it needs no per-usage parent decision and is safe to apply in bulk. accepted<->unassessed keep
  // the taxonomic parent; synonym<->misapplied keep the accepted name they hang under. Crossing
  // groups (e.g. accepted->synonym) is what Demote/Promote handle, one usage at a time.
  private static final Set<Status> TAXON_STATUSES = EnumSet.of(Status.ACCEPTED, Status.UNASSESSED);
  private static final Set<Status> SYNONYM_STATUSES = EnumSet.of(Status.SYNONYM, Status.MISAPPLIED);

  private static boolean parentPreserving(Status from, Status to) {
    return (TAXON_STATUSES.contains(from) && TAXON_STATUSES.contains(to))
        || (SYNONYM_STATUSES.contains(from) && SYNONYM_STATUSES.contains(to));
  }

  // Upper bound on one bulk status change: every name is validated, written and audited inside a
  // single transaction, so an unbounded "select all matching" must be narrowed first.
  static final int BULK_STATUS_CAP = 10_000;

  // Bulk status change (POST /usages/bulk-status): set the selected usages to req.status() at once.
  // The selection is exactly one of explicit ids, the Names search filter, or a subtree (see
  // BulkStatusRequest). Only parent-preserving transitions are allowed (see parentPreserving) -- one
  // that would move a usage between the taxon and synonym groups rejects the whole request with 400,
  // so the batch is all-or-nothing and never leaves a half-applied change. Usages already at the
  // target status are silently skipped.
  //
  // The backbone guards are checked against the batch's END state, not the pre-batch one: a usage
  // may be accepted when its unassessed parent is accepted in the same batch, and made unassessed
  // when its accepted children are made unassessed with it. The changes are then applied in tree
  // order -- top-down towards ACCEPTED, bottom-up towards UNASSESSED -- so every intermediate state
  // is valid too. Each change mirrors a single update: writeTaxonInfo (e.g. accepted->unassessed
  // drops the now-orphaned taxon-level children), an audit entry, and revalidation of the usage and
  // of the synonyms hanging under it (synonym_of_non_accepted depends on the target's status).
  @Transactional
  public int bulkChangeStatus(int userId, int projectId, BulkStatusRequest req) {
    requireEditor(userId, projectId);
    requireProject(projectId);
    Status target = VocabParsing.requireParse(Status.class, req.status(), "status");
    // See TreeMapper.lockProject: serializes against concurrent moves/status edits while the
    // backbone guards below are checked against the tree.
    tree.lockProject(projectId);
    List<Integer> ids = bulkSelection(projectId, req);
    if (ids.size() > BULK_STATUS_CAP) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "too many names selected ("
          + ids.size() + ") -- a bulk status change is limited to " + BULK_STATUS_CAP);
    }
    Map<Integer, NameUsage> batch = new LinkedHashMap<>();
    for (int id : ids) {
      batch.put(id, requireInProject(projectId, id));
    }
    List<NameUsage> toChange = new ArrayList<>();
    for (NameUsage u : batch.values()) {
      if (u.getStatus() == target) {
        continue; // already there -- nothing to do for this one
      }
      if (!parentPreserving(u.getStatus(), target)) {
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "cannot change "
            + u.getScientificName() + " from " + label(u.getStatus()) + " to " + label(target)
            + " in bulk: only accepted<->unassessed and synonym<->misapplied keep the parent");
      }
      toChange.add(u);
    }
    if (TAXON_STATUSES.contains(target)) {
      requireBatchBackbone(projectId, target, toChange, batch.keySet());
      Map<Integer, Integer> depth = new HashMap<>();
      Comparator<NameUsage> topDown = Comparator.comparingInt(u -> batchDepth(u, batch, depth));
      toChange.sort(target == Status.ACCEPTED ? topDown : topDown.reversed());
    }
    for (NameUsage u : toChange) {
      @SuppressWarnings("unchecked")
      Map<String, Object> before = objectMapper.convertValue(u, Map.class);
      u.setStatus(target);
      u.setModifiedBy(userId);
      if (usages.update(u) == 0) {
        throw new ResponseStatusException(HttpStatus.CONFLICT,
            "conflict: a selected name was modified concurrently");
      }
      writeTaxonInfo(u);
      NameUsage after = requireInProject(projectId, u.getId());
      audit.record(projectId, userId, ENTITY, u.getId(), Operation.UPDATE, before, after);
    }
    if (!toChange.isEmpty()) {
      List<Integer> changedIds = toChange.stream().map(NameUsage::getId).toList();
      Set<Integer> revalidate = new LinkedHashSet<>(changedIds);
      revalidate.addAll(synonymAccepted.synonymIdsForAccepted(projectId, changedIds));
      events.publishEvent(new BulkValidationEvent(projectId, List.copyOf(revalidate)));
    }
    return toChange.size();
  }

  // Resolves the bulk selection to distinct usage ids (see BulkStatusRequest): exactly one source.
  private List<Integer> bulkSelection(int projectId, BulkStatusRequest req) {
    boolean byIds = req.ids() != null && !req.ids().isEmpty();
    int sources = (byIds ? 1 : 0) + (req.filter() != null ? 1 : 0) + (req.subtreeOf() != null ? 1 : 0);
    if (sources != 1) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
          "select the names by exactly one of ids, filter or subtreeOf");
    }
    if (byIds) {
      return List.copyOf(new LinkedHashSet<>(req.ids()));
    }
    if (req.subtreeOf() != null) {
      requireInProject(projectId, req.subtreeOf());
      return usages.findSubtreeIds(projectId, req.subtreeOf());
    }
    BulkStatusRequest.Filter f = req.filter();
    String q = (f.q() == null || f.q().isBlank()) ? null : f.q();
    return usages.searchIds(projectId, q, normalizeRankFilter(f.rank()), normalizeStatusFilter(f.status()));
  }

  // The backbone guards of requireValidParent / requireNoAcceptedChildrenIfUnassessed, judged on the
  // batch's end state: a parent in the batch counts as already having the target status, and an
  // accepted child in the batch as already unassessed. (No cycle check: the parents don't change.)
  private void requireBatchBackbone(int projectId, Status target, List<NameUsage> toChange,
      Set<Integer> batchIds) {
    Map<Integer, NameUsage> parents = new HashMap<>();
    for (NameUsage u : toChange) {
      if (u.getParentId() != null) {
        NameUsage parent = parents.computeIfAbsent(u.getParentId(),
            pid -> usages.findByIdInProject(projectId, pid));
        Status parentAfter = batchIds.contains(parent.getId()) ? target : parent.getStatus();
        boolean parentOk = parentAfter == Status.ACCEPTED
            || (target == Status.UNASSESSED && parentAfter == Status.UNASSESSED);
        if (!parentOk) {
          throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "cannot make "
              + u.getScientificName() + " " + label(target) + ": its parent " + parent.getScientificName()
              + " is " + label(parent.getStatus()) + " -- include it in the selection or change it first");
        }
      }
      if (target == Status.UNASSESSED) {
        for (int childId : usages.findChildIdsWithStatus(projectId, u.getId(), Status.ACCEPTED.name())) {
          if (!batchIds.contains(childId)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "cannot make "
                + u.getScientificName() + " unassessed: its accepted child "
                + usages.findScientificName(projectId, childId)
                + " would be stranded -- include it in the selection or change it first");
          }
        }
      }
    }
  }

  // How many of a usage's ancestors are in the batch too -- its depth within the batch's own
  // forest, the sort key that applies a bulk change in tree order. Memoized in `depth`; bounded by
  // the batch size, a defensive guard should a cycle ever slip past the move/update guards.
  private static int batchDepth(NameUsage u, Map<Integer, NameUsage> batch, Map<Integer, Integer> depth) {
    Integer known = depth.get(u.getId());
    if (known != null) {
      return known;
    }
    int d = 0;
    NameUsage p = u.getParentId() == null ? null : batch.get(u.getParentId());
    while (p != null && d < batch.size()) {
      d++;
      p = p.getParentId() == null ? null : batch.get(p.getParentId());
    }
    depth.put(u.getId(), d);
    return d;
  }

  private static String label(Status s) {
    return s.name().toLowerCase(Locale.ROOT);
  }

  // Narrow write of just alternative_id (PUT /usages/{id}/identifiers): a full replace of the
  // field, not a merge -- the caller must send back any entries it wants to keep. This is the
  // write path a later "match to COL" feature uses to persist col:<id> (see mergeColId below),
  // kept separate from the general update() so matching a usage to COL doesn't require touching
  // (or re-parsing) any of its name/nomenclatural fields.
  @Transactional
  public NameUsageResponse setIdentifiers(int userId, int projectId, int id, IdentifiersRequest req) {
    requireEditor(userId, projectId);
    Project project = requireProject(projectId);
    NameUsage before = requireInProject(projectId, id);
    var ids = req.alternativeId() == null ? List.<String>of() : req.alternativeId();
    if (usages.updateAlternativeId(projectId, id, ids, userId, req.version()) == 0) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "conflict: stale version");
    }
    NameUsage after = requireInProject(projectId, id);
    audit.record(projectId, userId, ENTITY, id, Operation.UPDATE, before, after);
    events.publishEvent(ValidationEvent.forUsage(projectId, id));
    return toResponse(after, project);
  }

  // Narrow write of just reference_id (PUT /usages/{id}/references): a full replace of the
  // taxonomic-references field, not a merge -- the caller must send back any ids it wants to
  // keep. Each id must resolve to a reference in THIS project (a foreign-project, nonexistent, or
  // null id -> 400) before the CAS write is attempted, mirroring requireValidParent's
  // cross-project integrity guard for parentId.
  @Transactional
  public NameUsageResponse setReferences(int userId, int projectId, int id, ReferenceIdsRequest req) {
    return doSetReferences(userId, projectId, id, req);
  }

  // The actual implementation, called directly (not via `this.setReferences(...)`) by
  // createAndLinkWebReference below: a same-class call to a public @Transactional method bypasses
  // the Spring AOP proxy, silently downgrading that method's own @Transactional to a no-op (it only
  // "works" because the caller happens to already be transactional) -- calling this private,
  // non-@Transactional helper from both places instead makes the transactional boundary explicit
  // and keeps it working even if either caller's own annotation ever changes.
  private NameUsageResponse doSetReferences(int userId, int projectId, int id, ReferenceIdsRequest req) {
    requireEditor(userId, projectId);
    Project project = requireProject(projectId);
    NameUsage before = requireInProject(projectId, id);
    var ids = req.referenceIds() == null ? List.<Integer>of() : req.referenceIds();
    for (Integer refId : ids) {
      if (refId == null) {
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "referenceIds must not contain null");
      }
      referenceLinks.require(projectId, refId);
    }
    if (usages.updateReferenceIds(projectId, id, ids, userId, req.version()) == 0) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "conflict: stale version");
    }
    NameUsage after = requireInProject(projectId, id);
    audit.record(projectId, userId, ENTITY, id, Operation.UPDATE, before, after);
    events.publishEvent(ValidationEvent.forUsage(projectId, id));
    return toResponse(after, project);
  }

  // PUT /usages/{id}/taxon-info: the Biology tab's narrow write path for the taxon_info attributes
  // (extinct / environment / temporal range), kept out of the generic update() so editing biology
  // never rewrites (or re-parses) the name. A full replace of the four fields -- a null CLEARS.
  // writeTaxonInfo, reused from create/update, upserts when the usage is a taxon (accepted/unassessed)
  // and there is data, else deletes the row -- so this is a no-op-drop for a synonym (the Biology tab
  // is accepted-gated anyway). CAS on the shared usage version via touchVersion (0 rows -> 409), so
  // it interleaves safely with the Details form's update() on the same usage.
  @Transactional
  public NameUsageResponse updateTaxonInfo(int userId, int projectId, int id, TaxonInfoRequest req) {
    requireEditor(userId, projectId);
    Project project = requireProject(projectId);
    NameUsage before = requireInProject(projectId, id);
    if (usages.touchVersion(projectId, id, userId, req.version()) == 0) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "conflict: stale version");
    }
    NameUsage edited = requireInProject(projectId, id);
    edited.setExtinct(req.extinct());
    edited.setEnvironment(parseEnvironments(req.environment()));
    edited.setTemporalRangeStart(req.temporalRangeStart());
    edited.setTemporalRangeEnd(req.temporalRangeEnd());
    writeTaxonInfo(edited);
    NameUsage after = requireInProject(projectId, id);
    audit.record(projectId, userId, ENTITY, id, Operation.UPDATE, before, after);
    events.publishEvent(ValidationEvent.forUsage(projectId, id));
    return toResponse(after, project);
  }

  // The genus usage a binomial's genus token resolves to: the single match, or the single ACCEPTED
  // one when several genera share the name, else null (none, or ambiguous). See the genus-link design.
  Integer resolveGenusId(int projectId, String genus) {
    if (genus == null || genus.isBlank()) {
      return null;
    }
    List<NameUsageMapper.GenusMatch> ms = usages.findGenusMatches(projectId, genus);
    if (ms.size() == 1) {
      return ms.get(0).id();
    }
    if (ms.size() > 1) {
      List<NameUsageMapper.GenusMatch> accepted =
          ms.stream().filter(NameUsageMapper.GenusMatch::accepted).toList();
      if (accepted.size() == 1) {
        return accepted.get(0).id();
      }
    }
    return null;
  }

  // PUT /usages/{id}/genus: the Nomenclatural-genus picker's narrow write path -- sets or clears
  // (genusId null) a binomial's genus_id without touching any name field. genusId, when present, must
  // reference a genus usage in this project. CAS on the usage version, like the taxon-info/references
  // narrow writers. Publishes a ValidationEvent so the linked-genus spelling-mismatch rule re-checks.
  @Transactional
  public NameUsageResponse updateGenusId(int userId, int projectId, int id, GenusLinkRequest req) {
    requireEditor(userId, projectId);
    Project project = requireProject(projectId);
    NameUsage before = requireInProject(projectId, id);
    if (req.genusId() != null) {
      NameUsage genus = usages.findByIdInProject(projectId, req.genusId());
      if (genus == null || genus.getRank() == null || !"genus".equalsIgnoreCase(genus.getRank())) {
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "genusId must reference a genus usage");
      }
    }
    if (usages.updateGenusId(projectId, id, req.genusId(), userId, req.version()) == 0) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "conflict: stale version");
    }
    NameUsage after = requireInProject(projectId, id);
    audit.record(projectId, userId, ENTITY, id, Operation.UPDATE, before, after);
    events.publishEvent(ValidationEvent.forUsage(projectId, id));
    return toResponse(after, project);
  }

  // POST /projects/{pid}/link-genera: the project-wide "Link genera" batch. FILL-MISSING-ONLY -- it
  // only ever sets a genus_id that is currently null (findUnlinkedBinomials excludes already-linked
  // usages), so a curator's manual link is never overwritten. Synchronous (internal, DB-only). Each
  // linked usage matches its genus token exactly, so the spelling-mismatch rule can't fire on them --
  // no per-usage revalidation storm needed. Returns per-outcome counts.
  @Transactional
  public LinkGeneraResponse linkGenera(int userId, int projectId) {
    requireEditor(userId, projectId);
    int linked = 0;
    int ambiguous = 0;
    int unmatched = 0;
    for (NameUsageMapper.UnlinkedBinomial b : usages.findUnlinkedBinomials(projectId)) {
      // Accepted names take the genus they're filed under in the classification (guaranteeing
      // genus_id == classification genus, homonym-proof); if a genus-less placement leaves no genus
      // ancestor, fall back to a name-match. Synonyms/misapplied have no useful classification genus,
      // so they always name-match their own nomenclatural genus.
      Integer genusId;
      if ("ACCEPTED".equalsIgnoreCase(b.status())) {
        genusId = usages.findAncestorGenusId(projectId, b.id());
        if (genusId == null) {
          genusId = resolveGenusId(projectId, b.genus());
        }
      } else {
        genusId = resolveGenusId(projectId, b.genus());
      }
      if (genusId == null) {
        // Distinguish "several genera, no unique pick" (ambiguous) from "no genus of that name".
        if (usages.findGenusMatches(projectId, b.genus()).isEmpty()) {
          unmatched++;
        } else {
          ambiguous++;
        }
        continue;
      }
      Integer version = usages.findVersion(projectId, b.id());
      if (version != null && usages.updateGenusId(projectId, b.id(), genusId, userId, version) > 0) {
        linked++;
      }
    }
    return new LinkGeneraResponse(linked, ambiguous, unmatched);
  }

  // POST /usages/{id}/web-reference: creates a new type=webpage Reference from `url` (server-side
  // title fetch via WebPageClient, SSRF-guarded -- see that class; falls back to the raw URL when
  // no title is found or the fetch fails) via the same reference-create path the References tab's
  // "new reference" form uses (ReferenceService.create), then appends its id to this usage's
  // reference_id[] via the CAS write in doSetReferences (not setReferences -- see its comment on
  // why). DELIBERATELY NOT @Transactional: webPageClient.fetchTitle does an outbound HTTP call
  // that can take up to ~13s (3s connect + 10s read, see WebPageClient's timeouts), and holding a
  // pooled JDBC connection open for that whole fetch would risk exhausting the pool under
  // concurrent web-reference adds -- mirrors ReferenceImportService.resolveDoi's identical
  // Crossref-fetch-outside-a-transaction split. Only the auth check + a cheap existence probe run
  // here before the fetch; every DB write (reference create + reference_id[] append + audit) is
  // pushed into the separate @Transactional createAndLinkWebReference below, called through the
  // `self` proxy so its @Transactional actually applies (see the `self` field's javadoc).
  public NameUsageResponse addWebReference(int userId, int projectId, int usageId, String url) {
    requireEditor(userId, projectId);
    requireInProject(projectId, usageId); // cheap 404 sanity check before the outbound fetch
    String title = webPageClient.fetchTitle(url);
    String accessed = java.time.LocalDate.now().toString();
    String author = hostOf(url);
    return self.createAndLinkWebReference(userId, projectId, usageId, url, title, accessed, author);
  }

  // The DB-only half of addWebReference above: creates the webpage Reference and appends its id to
  // the usage's reference_id[], all inside one transaction so the two writes are atomic. Reads the
  // usage FRESH for its CURRENT version (rather than reusing a version read before the outbound
  // fetch in addWebReference) so this works regardless of what version the caller's stale form
  // state thinks it's on AND regardless of any edit that happened while the fetch was in flight --
  // a plain add, not a client-supplied optimistic-locked replace (the tab's separate "add existing
  // reference" action goes through setReferences directly and does carry the client's version).
  @Transactional
  public NameUsageResponse createAndLinkWebReference(int userId, int projectId, int usageId, String url,
      String title, String accessed, String author) {
    NameUsage before = requireInProject(projectId, usageId);
    CreateReferenceRequest refReq = new CreateReferenceRequest(
        null, false, "webpage", RefMapping.parseNames(author), null, title != null ? title : url,
        null, null, null, null, null, null, null, null, null, null, null, url, accessed, null);
    Reference ref = referenceService.create(userId, projectId, refReq);
    var ids = new java.util.ArrayList<Integer>(
        before.getReferenceId() == null ? List.of() : before.getReferenceId());
    ids.add(ref.getId());
    return doSetReferences(userId, projectId, usageId, new ReferenceIdsRequest(ids, before.getVersion()));
  }

  // The URL's host, for the web-reference's author field (RefMapping.parseNames turns this bare,
  // comma-free string into a single CslName.literal entry rather than a structured family/given
  // name -- see Reference.author), or null if the URL can't be parsed as a URI (it already passed
  // WebPageClient's own validation to get here, but this is defensive/best-effort display only,
  // not a security check).
  private static String hostOf(String url) {
    try {
      return new java.net.URI(url).getHost();
    } catch (Exception e) {
      return null;
    }
  }

  // Replaces any existing col: entry (case-insensitive on the prefix) in `ids` with `colId`
  // (stored as the full CURIE col:<colId>), preserving every other scope untouched. `colId` blank
  // or null just drops the col: entry. Kept for the single-taxon "Match to COL" path
  // (setIdentifiers above / ColMatchService); the bulk multi-scope match job uses the
  // scope-parameterized mergeScopedId below instead.
  public static List<String> mergeColId(List<String> ids, String colId) {
    var out = new java.util.ArrayList<String>();
    if (ids != null) {
      ids.stream().filter(s -> s != null && !s.toLowerCase(Locale.ROOT).startsWith("col:"))
          .forEach(out::add);
    }
    if (colId != null && !colId.isBlank()) {
      out.add("col:" + colId);
    }
    return out;
  }

  // Sibling of mergeColId, generalized to any configured identifier scope: replaces any existing
  // <scope>: entry (case-insensitive on the prefix) with scope:<id>, preserving every other scope
  // untouched. `id` blank or null just drops the scope's entry. Used by the bulk multi-scope match
  // job (ColMatchJobService.matchOneScope), once per project-configured matchable IdentifierScope.
  public static List<String> mergeScopedId(List<String> ids, String scope, String id) {
    String prefix = scope.toLowerCase(Locale.ROOT) + ":";
    var out = new java.util.ArrayList<String>();
    if (ids != null) {
      ids.stream().filter(s -> s != null && !s.toLowerCase(Locale.ROOT).startsWith(prefix))
          .forEach(out::add);
    }
    if (id != null && !id.isBlank()) {
      out.add(scope.toLowerCase(Locale.ROOT) + ":" + id);
    }
    return out;
  }

  @Transactional
  public void delete(int userId, int projectId, int id) {
    delete(userId, projectId, id, DeleteMode.FOCAL_ONLY, null);
  }

  // Delete a taxon with a chosen scope (see DeleteMode). Non-subtree modes reparent the focal's
  // accepted children to `reparentTo` (or the grandparent) so they stay connected. Everything that
  // goes or moves is logged: the names, their records and synonym links, and the moved children.
  @Transactional
  public void delete(int userId, int projectId, int id, DeleteMode mode, Integer reparentTo) {
    requireEditor(userId, projectId);
    // See TreeMapper.lockProject: no concurrent move may change what is collected below.
    tree.lockProject(projectId);
    NameUsage focal = requireInProject(projectId, id);

    // The names left behind that this changes: checked again once it has committed.
    Set<Integer> revalidate = new LinkedHashSet<>();
    Set<Integer> toDelete = new LinkedHashSet<>(); // the focal first
    if (mode == DeleteMode.SUBTREE) {
      toDelete.addAll(usages.findSubtreeIds(projectId, id)); // incl. the focal
      toDelete.addAll(synonymAccepted.synonymIdsForAccepted(projectId, List.copyOf(toDelete)));
    } else {
      revalidate.addAll(moveChildren(userId, projectId, id,
          resolveReparent(projectId, id, focal.getParentId(), reparentTo)));
      toDelete.add(id);
      List<Integer> synonyms = synonymAccepted.findSynonymsOf(projectId, id);
      (mode == DeleteMode.WITH_SYNONYMS ? toDelete : revalidate).addAll(synonyms);
    }
    // Reversed, so that the history, newest first, lists the focal on top.
    List<Integer> ids = List.copyOf(toDelete).reversed();
    logDeletion(userId, projectId, ids);
    usages.deleteByIds(projectId, ids);
    // entity_id is polymorphic (no cascade FK to name_usage): clean up issues/locks for every removed
    // usage now, or they'd reference nonexistent entities forever.
    issues.deleteByEntities(projectId, ENTITY, ids);
    locks.deleteByEntities(projectId, ENTITY, ids);
    events.publishEvent(new BulkValidationEvent(projectId, List.copyOf(revalidate)));
  }

  // Logs the names about to be deleted, in the given order, together with everything the database
  // deletes along with them. In parts, since a subtree can be most of the project.
  private void logDeletion(int userId, int projectId, List<Integer> ids) {
    List<List<Integer>> parts = new ArrayList<>();
    for (int from = 0; from < ids.size(); from += LOG_BATCH) {
      parts.add(ids.subList(from, Math.min(from + LOG_BATCH, ids.size())));
    }
    Set<SynAccLink> links = new LinkedHashSet<>(); // one between two deleted names is found twice
    for (List<Integer> part : parts) {
      childRecords.logDeletedWith(userId, projectId, part);
      links.addAll(synonymAccepted.findLinksOfAny(projectId, part));
    }
    logLinks(userId, projectId, Operation.DELETE, links);
    for (List<Integer> part : parts) {
      Map<Integer, NameUsage> names = new HashMap<>();
      usages.findByIds(projectId, part).forEach(u -> names.put(u.getId(), u));
      audit.recordAll(projectId, userId, ENTITY, Operation.DELETE,
          part.stream().map(i -> new AuditService.Entry(i, names.get(i), null)).toList());
    }
  }

  // Moves every direct child of `from` under `to` (null = root), logs each move and returns the
  // children's ids.
  private List<Integer> moveChildren(int userId, int projectId, int from, Integer to) {
    List<Integer> children = usages.findChildIds(projectId, from);
    if (!children.isEmpty()) {
      usages.reparentChildren(projectId, from, to, userId);
      Map<String, Object> before = Map.of("parentId", from);
      Map<String, Object> after = Collections.singletonMap("parentId", to);
      audit.recordAll(projectId, userId, ENTITY, Operation.UPDATE,
          children.stream().map(c -> new AuditService.Entry(c, before, after)).toList());
    }
    return children;
  }

  // Logs created or deleted synonym links, under the synonym.
  private void logLinks(int userId, int projectId, Operation op, Collection<SynAccLink> links) {
    audit.recordAll(projectId, userId, SYNONYM_LINK_ENTITY, op, links.stream().map(l -> {
      Map<String, Object> accepted = Map.of("acceptedId", l.acceptedId());
      return new AuditService.Entry(l.synonymId(), op == Operation.CREATE ? null : accepted,
          op == Operation.CREATE ? accepted : null);
    }).toList());
  }

  // Where the focal's accepted children go on a FOCAL_ONLY / WITH_SYNONYMS delete: the chosen target,
  // else the focal's parent (grandparent; null -> children become roots). A chosen target must exist
  // and lie OUTSIDE the focal's subtree (else it would create a cycle / dangle into deleted rows).
  private Integer resolveReparent(int projectId, int focalId, Integer grandparentId, Integer reparentTo) {
    if (reparentTo == null) {
      return grandparentId;
    }
    if (usages.findByIdInProject(projectId, reparentTo) == null) {
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "reparent target not found");
    }
    if (usages.findSubtreeIds(projectId, focalId).contains(reparentTo)) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
          "reparent target must be outside the deleted subtree");
    }
    return reparentTo;
  }

  @Transactional
  public void linkSynonym(int userId, int projectId, int synonymId, int acceptedId) {
    requireEditor(userId, projectId);
    requireBothInProject(projectId, synonymId, acceptedId);
    // ON CONFLICT DO NOTHING (see SynonymAcceptedMapper.link): only audit/revalidate an actual new
    // link, not a no-op re-link of an already-existing pair.
    if (synonymAccepted.link(projectId, synonymId, acceptedId, null) > 0) {
      logLinks(userId, projectId, Operation.CREATE, List.of(new SynAccLink(synonymId, acceptedId)));
      events.publishEvent(ValidationEvent.forUsage(projectId, synonymId));
    }
  }

  @Transactional
  public void unlinkSynonym(int userId, int projectId, int synonymId, int acceptedId) {
    requireEditor(userId, projectId);
    requireBothInProject(projectId, synonymId, acceptedId);
    if (synonymAccepted.unlink(projectId, synonymId, acceptedId) > 0) {
      logLinks(userId, projectId, Operation.DELETE, List.of(new SynAccLink(synonymId, acceptedId)));
      events.publishEvent(ValidationEvent.forUsage(projectId, synonymId));
    }
  }

  // acc -> syn: turn an accepted usage into a synonym/misapplied name of `acceptedId`, atomically
  // reassigning its accepted children and its own synonyms per the caller's choices (see
  // DemoteRequest / the P2 spec). Owner/editor only. The whole reshuffle runs under the project
  // advisory lock so it is serialized against concurrent moves/demotes.
  @Transactional
  public NameUsageResponse demote(int userId, int projectId, int id, DemoteRequest req) {
    requireEditor(userId, projectId);
    Project project = requireProject(projectId);
    tree.lockProject(projectId);

    NameUsage node = requireInProject(projectId, id);
    if (node.getStatus() != Status.ACCEPTED) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "only accepted usages can be demoted");
    }
    Status newStatus = VocabParsing.requireParse(Status.class, req.status(), "status");
    if (newStatus != Status.SYNONYM && newStatus != Status.MISAPPLIED) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
          "demote target status must be SYNONYM or MISAPPLIED");
    }
    int acceptedId = req.acceptedId();
    if (acceptedId == id) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "a usage cannot be a synonym of itself");
    }
    NameUsage target = requireInProject(projectId, acceptedId);
    if (target.getStatus() != Status.ACCEPTED) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
          "the new accepted name must be an accepted usage");
    }
    if (tree.isDescendant(projectId, id, acceptedId)) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
          "the new accepted name cannot be a descendant of the demoted node");
    }

    Integer formerParentId = node.getParentId();
    List<Integer> childIds = usages.findChildIds(projectId, id);
    List<Integer> synIds = synonymAccepted.findSynonymsOf(projectId, id);

    // Validate the "ask" dimensions up front (before any write) whenever they apply.
    Integer childrenNewParent = null;
    if (!childIds.isEmpty()) {
      if ("new-accepted".equals(req.childrenTo())) {
        childrenNewParent = acceptedId;
      } else if ("former-parent".equals(req.childrenTo())) {
        childrenNewParent = formerParentId;
      } else {
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
            "childrenTo must be 'new-accepted' or 'former-parent' when the node has children");
      }
    }
    if (!synIds.isEmpty()
        && !"new-accepted".equals(req.synonymsTo()) && !"unassessed".equals(req.synonymsTo())) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
          "synonymsTo must be 'new-accepted' or 'unassessed' when the node has synonyms");
    }

    @SuppressWarnings("unchecked")
    Map<String, Object> before = objectMapper.convertValue(node, Map.class);

    // Demote the node itself (CAS on version -> 409 on a concurrent edit); writeTaxonInfo drops its
    // taxon info since it is no longer accepted.
    node.setStatus(newStatus);
    node.setParentId(null);
    node.setModifiedBy(userId);
    node.setVersion(req.version());
    if (usages.update(node) == 0) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "conflict: stale version");
    }
    writeTaxonInfo(node);

    // Reassign the node's (accepted) children.
    moveChildren(userId, projectId, id, childrenNewParent);
    // Handle the node's own synonyms: re-point them to the new accepted, or (for those left with no
    // accepted at all) detach as unassessed.
    List<SynAccLink> linked = new ArrayList<>();
    if (!synIds.isEmpty()) {
      boolean toAccepted = "new-accepted".equals(req.synonymsTo());
      List<AuditService.Entry> unassessed = new ArrayList<>();
      for (int s : synIds) {
        if (toAccepted && synonymAccepted.link(projectId, s, acceptedId, null) > 0) {
          linked.add(new SynAccLink(s, acceptedId));
        }
        synonymAccepted.unlink(projectId, s, id);
        if (!toAccepted && synonymAccepted.countBySynonym(projectId, s) == 0) {
          Status was = requireInProject(projectId, s).getStatus();
          usages.setStatus(projectId, s, Status.UNASSESSED.name(), userId);
          unassessed.add(new AuditService.Entry(s, Map.of("status", was), Map.of("status", Status.UNASSESSED)));
        }
      }
      logLinks(userId, projectId, Operation.DELETE,
          synIds.stream().map(s -> new SynAccLink(s, id)).toList());
      audit.recordAll(projectId, userId, ENTITY, Operation.UPDATE, unassessed);
    }
    // The demoted node becomes a synonym of the target.
    if (synonymAccepted.link(projectId, id, acceptedId, null) > 0) {
      linked.add(new SynAccLink(id, acceptedId));
    }
    logLinks(userId, projectId, Operation.CREATE, linked);

    NameUsage after = requireInProject(projectId, id);
    audit.record(projectId, userId, ENTITY, id, Operation.UPDATE, before, after);
    events.publishEvent(ValidationEvent.forUsage(projectId, id));
    events.publishEvent(ValidationEvent.forUsage(projectId, acceptedId));
    childIds.forEach(c -> events.publishEvent(ValidationEvent.forUsage(projectId, c)));
    synIds.forEach(s -> events.publishEvent(ValidationEvent.forUsage(projectId, s)));
    return toResponse(after, project);
  }

  // syn -> acc: promote a synonym/misapplied usage into an accepted name placed at `parentId`
  // (null = root), dropping all of its synonym links. Owner/editor only.
  @Transactional
  public NameUsageResponse promote(int userId, int projectId, int id, PromoteRequest req) {
    requireEditor(userId, projectId);
    Project project = requireProject(projectId);
    tree.lockProject(projectId);

    NameUsage node = requireInProject(projectId, id);
    if (node.getStatus() != Status.SYNONYM && node.getStatus() != Status.MISAPPLIED) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
          "only synonyms or misapplied names can be promoted");
    }
    Integer parentId = req.parentId();
    if (parentId != null) {
      NameUsage parent = usages.findByIdInProject(projectId, parentId);
      if (parent == null || parent.getStatus() != Status.ACCEPTED) {
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "parent not found or not accepted");
      }
    }
    // Pro parte: relations to keep must currently be this usage's accepted targets.
    List<Integer> keep = req.keepAcceptedIds() == null ? List.of() : req.keepAcceptedIds();
    List<Integer> formerAccepted = synonymAccepted.findAcceptedFor(projectId, id);
    for (int k : keep) {
      if (!formerAccepted.contains(k)) {
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
            "keepAcceptedIds must be current accepted names of this synonym");
      }
    }

    @SuppressWarnings("unchecked")
    Map<String, Object> before = objectMapper.convertValue(node, Map.class);
    node.setStatus(Status.ACCEPTED);
    node.setParentId(parentId);
    node.setModifiedBy(userId);
    node.setVersion(req.version());
    if (usages.update(node) == 0) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "conflict: stale version");
    }
    synonymAccepted.deleteBySynonym(projectId, id);
    logLinks(userId, projectId, Operation.DELETE,
        formerAccepted.stream().map(a -> new SynAccLink(id, a)).toList());
    writeTaxonInfo(node);

    // For each kept relation, split off a NEW synonym usage (a copy of this name) linked to that
    // accepted name -- the name stays a synonym there while this usage becomes accepted.
    for (int k : keep) {
      int copyId = createSynonymCopy(project, node, userId);
      synonymAccepted.link(projectId, copyId, k, null);
      logLinks(userId, projectId, Operation.CREATE, List.of(new SynAccLink(copyId, k)));
      events.publishEvent(ValidationEvent.forUsage(projectId, k));
    }

    NameUsage after = requireInProject(projectId, id);
    audit.record(projectId, userId, ENTITY, id, Operation.UPDATE, before, after);
    events.publishEvent(ValidationEvent.forUsage(projectId, id));
    return toResponse(after, project);
  }

  // Creates a new SYNONYM usage that copies `source`'s name/nomenclatural fields (re-parsed for the
  // atomized parts), for the pro-parte split on promote. Same allocate/insert/audit/validate shape
  // as create(), minus taxon info (a synonym never carries it).
  private int createSynonymCopy(Project project, NameUsage source, int userId) {
    NameUsage c = new NameUsage();
    c.setProjectId(source.getProjectId());
    c.setScientificName(source.getScientificName());
    c.setAuthorship(source.getAuthorship());
    c.setRank(source.getRank());
    c.setStatus(Status.SYNONYM);
    c.setNamePhrase(source.getNamePhrase());
    c.setNomStatus(source.getNomStatus());
    c.setPublishedInReferenceId(source.getPublishedInReferenceId());
    c.setPublishedInYear(source.getPublishedInYear());
    c.setPublishedInPage(source.getPublishedInPage());
    c.setPublishedInPageLink(source.getPublishedInPageLink());
    c.setGender(source.getGender());
    c.setGenderAgreement(source.getGenderAgreement());
    c.setEtymology(source.getEtymology());
    c.setRemarks(source.getRemarks());
    c.setModifiedBy(userId);
    parser.parseInto(c, project.getNomCode());
    c.setId(idSeq.allocate(source.getProjectId(), ENTITY));
    usages.insert(c);
    c.setVersion(0);
    audit.record(source.getProjectId(), userId, ENTITY, c.getId(), Operation.CREATE, null, c);
    events.publishEvent(ValidationEvent.forUsage(source.getProjectId(), c.getId()));
    return c.getId();
  }

  // App-layer cross-project integrity guard, kept as a nice 404/400 in front of the DB-level
  // compound FKs (synonym_accepted's FKs to name_usage(project_id, id), see V3__name_core.sql):
  // verify both usages resolve within THIS project before (un)linking.
  private void requireBothInProject(int projectId, int synonymId, int acceptedId) {
    requireInProject(projectId, synonymId);
    requireInProject(projectId, acceptedId);
  }

  // Full response for single-usage endpoints (get/create/update): a real re-parse for the
  // formatted display name plus the per-row synonym-link lookups.
  private NameUsageResponse toResponse(NameUsage u, Project project) {
    String formattedName = parser.formatName(u, project.getNomCode(), false);
    List<Integer> acceptedParentIds = synonymAccepted.findAcceptedFor(u.getProjectId(), u.getId());
    List<Integer> synonymIds = Status.ACCEPTED == u.getStatus()
        ? synonymAccepted.findSynonymsOf(u.getProjectId(), u.getId())
        : List.of();
    // The nomenclatural genus (its own genus token, not the classification ancestor) + its gender,
    // shown on the form for a bi/trinomial. When the usage is LINKED to a genus (genus_id), that
    // genus is authoritative; when unlinked, fall back to the name-match as an unconfirmed hint. Null
    // for a uninomial (no genus token). Detail path only.
    Integer genusId = u.getGenusId();
    String genusName = null;
    String genusGender;
    if (genusId != null) {
      NameUsageMapper.LinkedGenus lg = usages.findLinkedGenus(u.getProjectId(), genusId);
      genusName = lg == null ? null : lg.name();
      genusGender = lg == null ? null : lg.gender();
    } else {
      genusGender = u.getGenus() == null || u.getGenus().isBlank()
          ? null
          : usages.findGenusGenderByName(u.getProjectId(), u.getGenus());
    }
    return NameUsageResponse.of(u, formattedName, acceptedParentIds, synonymIds, genusGender,
        genusId, genusName);
  }

  // Cheap response for list/search hot paths: avoids the full name-parser re-parse and the
  // per-row synonym-link queries (an N+1 for both) by building the formatted name from the
  // already-stored scientificName/authorship columns and leaving the link lists empty. Detail
  // view (get/create/update, via toResponse) is where the fully-parsed/linked response belongs.
  private NameUsageResponse toListResponse(NameUsage u) {
    String authorship = u.getAuthorship();
    String formattedName = (authorship == null || authorship.isBlank())
        ? u.getScientificName()
        : u.getScientificName() + " " + authorship;
    return NameUsageResponse.of(u, formattedName, List.of(), List.of(), null, null, null);
  }

  // Centralizes the cycle/accepted-parent guards that the generic usage create/update endpoints
  // must apply -- previously only TreeService.move enforced these, so an editor could create a
  // cycle or parent a usage under a synonym by going through PUT/POST /usages instead of the
  // dedicated tree/move endpoint. Callers only invoke this when parentId != null and must hold
  // TreeMapper.lockProject(projectId) first so the isDescendant check below is atomic with the
  // eventual write. `id` is null on create (the new row has no id yet, so no self-parent/cycle is
  // possible -- only the accepted-parent check applies); non-null on update.
  private void requireValidParent(int projectId, Integer id, int parentId, Status childStatus) {
    if (id != null && parentId == id) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "a usage cannot be its own parent");
    }
    NameUsage parent = usages.findByIdInProject(projectId, parentId);
    if (parent == null) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "parent not in project");
    }
    // An accepted taxon's parent must also be accepted, so the accepted classification stays a
    // self-contained backbone. An unassessed ("provisionally accepted") taxon may hang under an
    // accepted OR an unassessed parent -- but an accepted one may never sit under an unassessed
    // parent. (Synonyms/misapplied attach via synonym links, not parent_id.)
    boolean parentOk = parent.getStatus() == Status.ACCEPTED
        || (childStatus == Status.UNASSESSED && parent.getStatus() == Status.UNASSESSED);
    if (!parentOk) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, childStatus == Status.UNASSESSED
          ? "the parent of an unassessed taxon must be accepted or unassessed"
          : "the parent of an accepted taxon must be accepted");
    }
    if (id != null && tree.isDescendant(projectId, id, parentId)) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "would create a cycle");
    }
  }

  // Keeps the accepted backbone intact when a usage takes on the UNASSESSED status: its existing
  // accepted children would then sit under an unassessed parent, which the model forbids. (The
  // reverse -- becoming ACCEPTED under an unassessed parent -- is caught by requireValidParent.)
  private void requireNoAcceptedChildrenIfUnassessed(int projectId, int id, Status target) {
    if (target == Status.UNASSESSED
        && usages.countChildrenWithStatus(projectId, id, Status.ACCEPTED.name()) > 0) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
          "cannot make a taxon unassessed while it still has accepted children");
    }
  }

  private NameUsage requireInProject(int projectId, int id) {
    NameUsage u = usages.findByIdInProject(projectId, id);
    if (u == null) {
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "name usage not found");
    }
    return u;
  }

  private Project requireProject(int projectId) {
    Project p = projectMapper.findById(projectId);
    if (p == null) {
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "project not found");
    }
    return p;
  }

  private void requireEditor(int userId, int projectId) {
    String role = projects.requireRole(userId, projectId);
    if (!role.equals(Role.OWNER.dbValue()) && !role.equals(Role.EDITOR.dbValue())) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "owner or editor required");
    }
  }

  private static boolean changed(String oldValue, String newValue) {
    return !Objects.equals(oldValue, newValue);
  }

  private static List<Environment> parseEnvironments(List<String> raw) {
    if (raw == null) {
      return null;
    }
    return raw.stream()
        .map(s -> VocabParsing.requireParse(Environment.class, s, "environment"))
        .toList();
  }

  // Taxon-level attributes (extinct/environment/temporal range) live in taxon_info and belong to
  // taxon-like usages -- accepted AND unassessed ("provisionally accepted"), which differs from an
  // accepted taxon only in being flagged for review and hidden from the tree by default. Upsert them
  // when the usage is a taxon and carries a value; otherwise (a synonym/misapplied, or a taxon with
  // nothing set) ensure no row lingers. Runs inside the caller's write transaction.
  // Spec: docs/superpowers/specs/2026-07-09-taxon-info-refactor-design.md
  private void writeTaxonInfo(NameUsage u) {
    boolean taxon = TAXON_STATUSES.contains(u.getStatus());
    boolean hasData = u.getExtinct() != null || u.getEnvironment() != null
        || u.getTemporalRangeStart() != null || u.getTemporalRangeEnd() != null;
    if (taxon && hasData) {
      taxonInfo.upsert(u.getProjectId(), u.getId(), u.getExtinct(), u.getEnvironment(),
          u.getTemporalRangeStart(), u.getTemporalRangeEnd());
    } else {
      taxonInfo.delete(u.getProjectId(), u.getId());
    }
    // Taxon-level child entities (vernacular/distribution/media/estimate/property) belong to
    // taxon-like usages; drop them only when the usage becomes a synonym/misapplied. Covers both a
    // direct status edit (update) and demote, which both funnel through here.
    if (!taxon) {
      childRecords.dropTaxonRecords(u.getModifiedBy(), u.getProjectId(), u.getId());
    }
  }
}
