package org.catalogueoflife.editor.merge;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.catalogueoflife.editor.merge.dto.Candidate;
import org.catalogueoflife.editor.merge.dto.Category;
import org.catalogueoflife.editor.merge.dto.MappingPage;
import org.catalogueoflife.editor.merge.dto.MappingRow;
import org.catalogueoflife.editor.merge.dto.MergeOverride;
import org.catalogueoflife.editor.merge.dto.MergePlan;
import org.catalogueoflife.editor.merge.dto.MergeRunResponse;
import org.catalogueoflife.editor.merge.dto.MergeRunResponse.MergeMetrics;
import org.catalogueoflife.editor.merge.dto.MergeRunResponse.MergeMetrics.NameCounts;
import org.catalogueoflife.editor.merge.dto.MergeRunResponse.MergeMetrics.ReferenceCounts;
import org.catalogueoflife.editor.name.NameUsage;
import org.catalogueoflife.editor.name.NameUsageMapper;
import org.catalogueoflife.editor.name.Reference;
import org.catalogueoflife.editor.name.ReferenceMapper;
import org.catalogueoflife.editor.name.Status;
import org.catalogueoflife.editor.name.dto.IdStatus;
import org.catalogueoflife.editor.project.ProjectService;
import org.catalogueoflife.editor.project.Role;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

// The supervised project-merge compute-plan job: start/computePlan are the async trigger
// (MergeController -> start, which authorizes the caller and inserts the RUNNING merge_run row on
// the request thread, then fires computePlan() -- @Async off MergeAsyncConfig's dedicated
// single-thread pool -- so the request returns immediately with a 202 while the (possibly long)
// full-project match of NameMatcher/ReferenceMatcher proceeds in the background). Mirrors
// ImportRunService/ExportRunService/ColMatchJobService's start/run shape exactly, but with two
// projects to authorize instead of one: the TARGET (a write-adjacent action -- the merge will
// eventually write into it, Task 6/7) needs owner/editor, while the SOURCE only needs to be
// readable (any role, including the merge target's own membership set) -- see start()'s javadoc.
//
// There is no separate MergeApplyService in this task: apply (Task 6/7) is a later addition to
// this same class/executor, following the col_match_run precedent of one job-service class per
// async pipeline. getMapping (Task 4) and applyOverrides (Task 5) both read/rewrite the plan
// JSONB blob stored on merge_run -- there is no per-candidate table.
@Service
public class MergeService {

  private static final Logger log = LoggerFactory.getLogger(MergeService.class);
  private static final String MERGE_IN_PROGRESS = "a merge run is already in progress for this target project";

  private final MergeRunMapper runs;
  private final ProjectService projectService;
  private final NameMatcher nameMatcher;
  private final ReferenceMatcher referenceMatcher;
  private final NameUsageMapper usages;
  private final ReferenceMapper references;
  private final ObjectMapper json;

  // Self-reference through the Spring proxy so computePlan()'s @Async actually goes through the
  // proxied annotation -- see ImportRunService's identical `self` field for the same reason: a
  // plain `this.computePlan(...)` call bypasses the proxy entirely. @Lazy avoids a circular
  // bean-creation error (this bean depending on itself while still being constructed).
  @Autowired
  @Lazy
  private MergeService self;

  public MergeService(MergeRunMapper runs, ProjectService projectService, NameMatcher nameMatcher,
      ReferenceMatcher referenceMatcher, NameUsageMapper usages, ReferenceMapper references,
      ObjectMapper json) {
    this.runs = runs;
    this.projectService = projectService;
    this.nameMatcher = nameMatcher;
    this.referenceMatcher = referenceMatcher;
    this.usages = usages;
    this.references = references;
    this.json = json;
  }

  // Authorizes the caller (owner/editor on the TARGET -- a write-adjacent bulk action, same tier
  // as ColMatchJobService.start/IssueService.revalidateProject; any role at all on the SOURCE --
  // requireRole itself is the "is this project even visible to me" check, 404 for a non-member,
  // no further role gate since the source is only ever read here), rejects a source==target merge
  // (self-merge is meaningless and would corrupt the one-active-run guard's semantics), enforces
  // the one-active-run-per-target guard, inserts the RUNNING merge_run row synchronously (so the
  // 202 response always has a real id to poll), and fires the async computePlan through `self` so
  // @Async actually applies, then reads the row straight back for the response body.
  public MergeRunResponse start(int userId, int targetId, int sourceId) {
    requireOwnerOrEditor(projectService.requireRole(userId, targetId));
    projectService.requireRole(userId, sourceId); // any role -- read-only access to the source
    if (sourceId == targetId) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "source and target project must differ");
    }
    // Friendly pre-check: avoids even starting a second job for the common case (no race).
    // merge_run_active_idx (V19__merge_run.sql) is the race-proof backstop below for the
    // two-concurrent-requests case this check alone can't catch.
    if (runs.findActiveByTarget(targetId) != null) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, MERGE_IN_PROGRESS);
    }
    MergeRun run = new MergeRun();
    run.setUserId(userId);
    run.setSourceProjectId((long) sourceId);
    run.setTargetProjectId((long) targetId);
    try {
      runs.insertRunning(run);
    } catch (DuplicateKeyException e) {
      // Lost the race against another concurrent start() for the same target: both passed the
      // pre-check above before either INSERT committed. merge_run_active_idx (a partial unique
      // index on target_project_id WHERE status IN ('RUNNING','APPLYING')) rejects the second
      // INSERT -- same friendly 409 as the pre-check, just reached via the DB-level backstop.
      throw new ResponseStatusException(HttpStatus.CONFLICT, MERGE_IN_PROGRESS);
    }
    try {
      self.computePlan(run.getId(), sourceId, targetId);
    } catch (TaskRejectedException e) {
      // The single-thread, bounded-queue (queueCapacity(50)) executor is full: self.computePlan(...)
      // throws synchronously at this call site, before computePlan's own try/catch (which maps
      // failures to runs.fail) ever gets a chance to run. Without this catch the just-inserted
      // RUNNING row would be stuck forever and the caller would see an unhandled 500 instead of a
      // clean, retryable 503.
      runs.fail(run.getId(), "merge service busy — try again later");
      throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
          "merge service busy, try again later");
    }
    return MergeRunResponse.of(runs.findById(run.getId()), json);
  }

  // The async body: runs on MergeAsyncConfig's single-thread pool, off the request thread that
  // called start(). Deliberately NOT @Transactional -- it only reads (NameMatcher/ReferenceMatcher
  // both do their own read-only queries) and writes exactly one row via runs.setPlanned/runs.fail,
  // each already its own atomic UPDATE; wrapping the whole (possibly long) two-matcher pass in one
  // transaction would hold a connection the entire time for no benefit. Any exception escaping the
  // matchers or the JSON serialization marks the whole row FAILED with the exception's message
  // rather than leaving it stuck RUNNING forever -- there is no caller left to propagate the
  // exception to once we're here, same contract as ImportRunService.run/ColMatchJobService.run.
  @Async(MergeAsyncConfig.EXECUTOR_BEAN)
  public void computePlan(long runId, int sourceId, int targetId) {
    try {
      List<Candidate> refs = referenceMatcher.match(sourceId, targetId);
      List<Candidate> names = nameMatcher.match(sourceId, targetId);

      MergeMetrics metrics = buildMetrics(sourceId, targetId, refs, names);
      MergePlan plan = new MergePlan(refs, names);
      runs.setPlanned(runId, json.writeValueAsString(plan), json.writeValueAsString(metrics));
    } catch (Exception | Error e) {
      log.warn("merge compute-plan run {} failed (source {}, target {}): {}",
          runId, sourceId, targetId, e.getMessage(), e);
      runs.fail(runId, e.getMessage() == null ? e.toString() : e.getMessage());
    }
  }

  // Per-category counts for both halves of the plan, plus the run-wide newAccepted/newSynonyms
  // breakdown of the NEW name candidates (looked up against the SOURCE usage's status -- the
  // status a NEW record will be imported as at apply-time). Category#POSSIBLE (an ambiguous
  // exact-key match -- NameMatcher's only use of it) has no dedicated bucket in
  // MergeRunResponse.MergeMetrics.NameCounts, so it's folded into possibleFuzzy: both are "more
  // than one plausible read, needs a curator's pick", the same review-only treatment. unanchored
  // is always 0 here -- whether a NEW accepted name's source parent resolves to a stable target
  // usage can only be determined once the merge actually walks the classification, i.e. at
  // apply-time (Task 6/7); this compute-plan job never writes anything into the target.
  // newAccepted includes unassessed taxa, which are tree nodes like accepted ones.
  private MergeMetrics buildMetrics(int sourceId, int targetId, List<Candidate> refs, List<Candidate> names) {
    Map<String, Status> sourceStatus = statuses(sourceId);
    Map<String, Status> targetStatus = statuses(targetId);

    int nNew = 0, nMatched = 0, nPossibleHomonym = 0, nPossibleFuzzy = 0;
    int newAccepted = 0, newSynonyms = 0, statusDiffers = 0;
    for (Candidate c : names) {
      switch (c.category()) {
        case NEW -> {
          nNew++;
          Status st = sourceStatus.get(c.sourceId());
          if (st != null && st.isTaxon()) {
            newAccepted++;
          } else {
            newSynonyms++;
          }
        }
        case MATCHED -> {
          nMatched++;
          if (statusDiffers(c, sourceStatus, targetStatus)) {
            statusDiffers++;
          }
        }
        case POSSIBLE_HOMONYM -> nPossibleHomonym++;
        case POSSIBLE_FUZZY, POSSIBLE -> nPossibleFuzzy++;
      }
    }

    int rNew = 0, rMatched = 0, rPossible = 0;
    for (Candidate c : refs) {
      switch (c.category()) {
        case NEW -> rNew++;
        case MATCHED -> rMatched++;
        case POSSIBLE, POSSIBLE_FUZZY, POSSIBLE_HOMONYM -> rPossible++;
      }
    }

    return new MergeMetrics(
        new NameCounts(nNew, nMatched, nPossibleHomonym, nPossibleFuzzy),
        new ReferenceCounts(rNew, rMatched, rPossible),
        newAccepted, newSynonyms,
        0, // unanchored -- see this method's javadoc; computed at apply-time.
        statusDiffers);
  }

  private Map<String, Status> statuses(int projectId) {
    return usages.findStatuses(projectId).stream()
        .collect(Collectors.toMap(u -> String.valueOf(u.id()), IdStatus::status));
  }

  // A matched name whose status is not the same in both projects. The merge keeps the target's, which
  // decides where the source's children and synonyms of that name go (see MergePlacement), so the
  // review shows these. False when either side no longer exists.
  private static boolean statusDiffers(Candidate c, Map<String, Status> sourceStatus,
      Map<String, Status> targetStatus) {
    Status source = sourceStatus.get(c.sourceId());
    Status target = c.targetId() == null ? null : targetStatus.get(c.targetId());
    return c.category() == Category.MATCHED && source != null && target != null && source != target;
  }

  // Poll target for the 202's id: any TARGET member may read (same "any role may read" convention
  // as ColMatchJobService.getRun/ExportRunService.get), 404 both for a non-member and for a runId
  // that exists but belongs to a different target project -- never leaking another project's run.
  public MergeRunResponse get(int userId, int targetId, long runId) {
    projectService.requireRole(userId, targetId);
    MergeRun run = requireRunInTarget(targetId, runId);
    return MergeRunResponse.of(run, json);
  }

  // Latest-run view (load-on-mount for the merge review page): any TARGET member may read, returns
  // null (-> 204 at the controller) rather than 404 when the target has never had a merge run --
  // distinct from get's 404, which signals a runId that doesn't belong to this target at all.
  public MergeRunResponse latest(int userId, int targetId) {
    projectService.requireRole(userId, targetId);
    MergeRun run = runs.findLatestByTarget(targetId);
    return run == null ? null : MergeRunResponse.of(run, json);
  }

  // One page of the plan for the review table, with the labels of its records. `category` filters it,
  // `statusDiffers` keeps only matched names with a different status in the two projects (none for
  // references, which have no status). Empty until the run is PLANNED.
  //
  // Fix 2 (final-review, source-data leak): owner/editor on the TARGET, same tier as start()/
  // applyOverrides()/apply() -- NOT the "any member may read" tier get()/latest() use. Every row
  // here carries SOURCE-project name/authorship/citation strings; a target-only VIEWER (read role,
  // cannot start/override/apply, and possibly not even a member of the source project at all) would
  // otherwise be able to enumerate the source project's contents merely by polling this endpoint.
  // The entire merge WRITE workflow (start/overrides/apply) is already owner/editor-gated and the
  // frontend's Merge action is owner/editor-only, so no legitimate viewer ever needs this read.
  public MappingPage getMapping(int userId, int targetId, long runId, String entity,
      String category, boolean statusDiffers, int page, int size) {
    requireOwnerOrEditor(projectService.requireRole(userId, targetId));
    // Validated up front, before the not-ready early return below, so a bad `entity` always 400s
    // regardless of run state -- otherwise a RUNNING run (plan==null) would silently swallow an
    // invalid entity into an empty-list response while the same bad request 400s once PLANNED,
    // an inconsistency depending on timing alone.
    boolean isName = "name".equalsIgnoreCase(entity);
    if (!isName && !"reference".equalsIgnoreCase(entity)) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "entity must be 'name' or 'reference'");
    }
    MergeRun run = requireRunInTarget(targetId, runId);
    if (run.getPlan() == null || run.getPlan().isBlank()) {
      return new MappingPage(List.of(), 0);
    }
    Category cat = parseCategory(category);

    MergePlan plan = json.readValue(run.getPlan(), MergePlan.class);
    List<Candidate> all = isName ? plan.names() : plan.references();
    List<Candidate> filtered = cat == null ? all : all.stream().filter(c -> c.category() == cat).toList();
    int sourceId = run.getSourceProjectId().intValue();
    if (statusDiffers) {
      if (!isName) {
        return new MappingPage(List.of(), 0);
      }
      Map<String, Status> sourceStatus = statuses(sourceId);
      Map<String, Status> targetStatus = statuses(targetId);
      filtered = filtered.stream().filter(c -> statusDiffers(c, sourceStatus, targetStatus)).toList();
    }

    int sz = Math.min(Math.max(size, 1), 200);
    long from = Math.min((long) Math.max(page, 0) * sz, filtered.size());
    List<Candidate> slice = filtered.subList((int) from, (int) Math.min(from + sz, filtered.size()));

    List<Integer> sourceIds = slice.stream().map(c -> id(c.sourceId())).filter(Objects::nonNull).toList();
    List<Integer> targetIds = slice.stream().map(c -> id(c.targetId())).filter(Objects::nonNull).toList();
    List<MappingRow> rows;
    if (isName) {
      Map<Integer, NameUsage> bySource = byId(usages.findByIds(sourceId, sourceIds), NameUsage::getId);
      Map<Integer, NameUsage> byTarget = byId(usages.findByIds(targetId, targetIds), NameUsage::getId);
      rows = slice.stream().map(c -> {
        NameUsage source = bySource.get(id(c.sourceId()));
        NameUsage target = byTarget.get(id(c.targetId()));
        return new MappingRow(c.sourceId(), c.category(), c.targetId(), c.score(), nameLabel(source),
            nameLabel(target), status(source), status(target));
      }).toList();
    } else {
      Map<Integer, Reference> bySource = byId(references.findByIds(sourceId, sourceIds), Reference::getId);
      Map<Integer, Reference> byTarget = byId(references.findByIds(targetId, targetIds), Reference::getId);
      rows = slice.stream().map(c -> new MappingRow(c.sourceId(), c.category(), c.targetId(), c.score(),
          referenceLabel(bySource.get(id(c.sourceId()))), referenceLabel(byTarget.get(id(c.targetId()))),
          null, null)).toList();
    }
    return new MappingPage(rows, filtered.size());
  }

  // Null for the missing target of a NEW candidate, or for an id that isn't one.
  private static Integer id(String id) {
    try {
      return id == null ? null : Integer.valueOf(id.trim());
    } catch (NumberFormatException e) {
      return null;
    }
  }

  // Drops a plan that was never applied. Nothing has been written to the project yet, so nothing is lost
  // but the review.
  public void discard(int userId, int targetId, long runId) {
    requireOwnerOrEditor(projectService.requireRole(userId, targetId));
    requireRunInTarget(targetId, runId);
    if (runs.deletePlanned(runId) == 0) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "only a merge that was not applied yet can be discarded");
    }
  }

  // The curator's overrides on a computed-but-not-yet-applied plan (PUT .../{runId}/overrides,
  // Task 5): confirm a POSSIBLE_* -> MATCHED, reject a MATCHED -> NEW, or re-point an existing
  // MATCHED to a different targetId. Same owner/editor authorization tier as start() (a
  // write-adjacent action -- overrides mutate the stored plan, even though nothing is written into
  // the target project itself yet). Only legal while the run is PLANNED: RUNNING/APPLYING have no
  // plan yet (or one that's actively being applied and would race with an in-flight apply),
  // FAILED/DONE are terminal -- a 409 covers all of those in one guard, mirroring
  // ColMatchJobService/ImportRunService's "wrong phase" 409s elsewhere in this codebase. Each
  // override in the batch is validated (unknown sourceId, non-MATCHED/NEW category, or a MATCHED
  // pointing at a targetId that doesn't exist in the target project all 400) as it's applied to the
  // in-memory copy of the plan's lists, but that copy is only ever written back via
  // runs.updatePlanAndMetrics at the very end, once the whole batch has passed -- so a batch with one
  // bad override throws before the loop reaches that write and the run's persisted plan/metrics are
  // left exactly as they were (see MergeOverrideIT.matchedOverrideWithNonExistentTargetIdReturns400,
  // which asserts the row is untouched after a rejected batch). Metrics are recomputed from the
  // mutated plan and stored alongside it via updatePlanAndMetrics, a status-guarded UPDATE (Fix 1,
  // final review) that leaves status/planned_at untouched and returns 0 -- mapped to a 409 -- if the
  // run left PLANNED between requirePlanned's fetch and this write (e.g. a concurrent apply worker
  // just claimed it), rather than clobbering an in-flight APPLYING row back to PLANNED.
  public MergeRunResponse applyOverrides(int userId, int targetId, long runId, List<MergeOverride> overrides) {
    requireOwnerOrEditor(projectService.requireRole(userId, targetId));
    MergeRun run = requireRunInTarget(targetId, runId);
    requirePlanned(run);

    MergePlan plan = json.readValue(run.getPlan(), MergePlan.class);
    List<Candidate> names = new ArrayList<>(plan.names());
    List<Candidate> refs = new ArrayList<>(plan.references());

    Map<String, Integer> nameIndex = indexBySource(names);
    Map<String, Integer> refIndex = indexBySource(refs);
    List<Integer> picked = overrides.stream().map(o -> id(o.targetId())).filter(Objects::nonNull).toList();
    Set<Integer> targetNameIds = usages.findByIds(targetId, picked).stream().map(NameUsage::getId)
        .collect(Collectors.toSet());
    Set<Integer> targetRefIds = references.findByIds(targetId, picked).stream().map(Reference::getId)
        .collect(Collectors.toSet());

    for (MergeOverride o : overrides) {
      boolean isName = isNameEntity(o.entity());
      List<Candidate> list = isName ? names : refs;
      Integer idx = (isName ? nameIndex : refIndex).get(o.sourceId());
      if (idx == null) {
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
            "no " + o.entity() + " candidate with sourceId " + o.sourceId() + " in the plan");
      }
      if (o.category() != Category.MATCHED && o.category() != Category.NEW) {
        // POSSIBLE_HOMONYM/POSSIBLE_FUZZY/POSSIBLE are matcher-produced review states, not curator
        // decisions -- an override always resolves a candidate to one of the two, never sets it
        // back to "still needs review".
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
            "override category must be MATCHED or NEW, got " + o.category());
      }

      String resolvedTargetId;
      Double score;
      if (o.category() == Category.NEW) {
        resolvedTargetId = null; // a rejected match carries no target -- forced regardless of what was submitted.
        score = null;
      } else {
        if (o.targetId() == null || o.targetId().isBlank()) {
          throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
              "targetId is required for a MATCHED override (sourceId " + o.sourceId() + ")");
        }
        if (!(isName ? targetNameIds : targetRefIds).contains(id(o.targetId()))) {
          throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
              "targetId " + o.targetId() + " does not exist in the target project (" + o.entity() + ")");
        }
        resolvedTargetId = o.targetId();
        score = 1.0; // curator-confirmed match reported at full confidence, same as an auto-MATCHED candidate.
      }
      list.set(idx, new Candidate(o.sourceId(), o.category(), resolvedTargetId, score));
    }

    int sourceId = run.getSourceProjectId().intValue();
    MergeMetrics metrics = buildMetrics(sourceId, targetId, refs, names);
    // Fix 1 (final-review, data corruption via TOCTOU): requirePlanned above only checked the
    // ALREADY-FETCHED `run` -- a friendly early 409 for the common case, but no protection against a
    // concurrent apply worker moving this same row PLANNED -> APPLYING (MergeRunMapper.startApply)
    // in between that fetch and this write. updatePlanAndMetrics's "AND status = 'PLANNED'" WHERE
    // clause is the race-proof gate: a 0 here means the run left PLANNED after we fetched it, so the
    // mutated plan/metrics must be discarded rather than persisted -- persisting them would silently
    // reset an in-flight APPLYING run back to PLANNED and let a second apply double-apply the plan.
    // See MergeRunMapper.updatePlanAndMetrics's own javadoc for the full failure mode.
    String planJson = json.writeValueAsString(new MergePlan(refs, names));
    String metricsJson = json.writeValueAsString(metrics);
    if (runs.updatePlanAndMetrics(runId, planJson, metricsJson) == 0) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "merge run is no longer in PLANNED state");
    }
    return MergeRunResponse.of(runs.findById(runId), json);
  }

  private static boolean isNameEntity(String entity) {
    if ("name".equalsIgnoreCase(entity)) {
      return true;
    }
    if ("reference".equalsIgnoreCase(entity)) {
      return false;
    }
    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "entity must be 'name' or 'reference': " + entity);
  }

  private static Map<String, Integer> indexBySource(List<Candidate> list) {
    Map<String, Integer> index = new HashMap<>();
    for (int i = 0; i < list.size(); i++) {
      index.putIfAbsent(list.get(i).sourceId(), i);
    }
    return index;
  }

  private static void requirePlanned(MergeRun run) {
    if (!"PLANNED".equals(run.getStatus())) {
      throw new ResponseStatusException(HttpStatus.CONFLICT,
          "merge run must be PLANNED to accept overrides (was " + run.getStatus() + ")");
    }
  }

  private MergeRun requireRunInTarget(int targetId, long runId) {
    MergeRun run = runs.findById(runId);
    if (run == null || !Long.valueOf(targetId).equals(run.getTargetProjectId())) {
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "merge run not found");
    }
    return run;
  }

  private static Category parseCategory(String category) {
    if (category == null || category.isBlank()) {
      return null;
    }
    try {
      return Category.valueOf(category.toUpperCase(Locale.ROOT));
    } catch (IllegalArgumentException e) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "invalid category: " + category);
    }
  }

  private static <T> Map<Integer, T> byId(List<T> rows, Function<T, Integer> idOf) {
    return rows.stream().collect(Collectors.toMap(idOf, Function.identity()));
  }

  // "<scientificName> <authorship> (<rank>)", per the plan doc's mapping-review shape -- null for
  // a row with no resolvable usage (e.g. targetId is null for category NEW).
  private static String nameLabel(NameUsage u) {
    if (u == null) {
      return null;
    }
    StringBuilder sb = new StringBuilder(u.getScientificName() == null ? "" : u.getScientificName());
    if (u.getAuthorship() != null && !u.getAuthorship().isBlank()) {
      sb.append(' ').append(u.getAuthorship());
    }
    if (u.getRank() != null && !u.getRank().isBlank()) {
      sb.append(" (").append(u.getRank()).append(')');
    }
    return sb.toString();
  }

  private static Status status(NameUsage u) {
    return u == null ? null : u.getStatus();
  }

  private static String referenceLabel(Reference r) {
    return r == null ? null : r.getCitation();
  }

  private static void requireOwnerOrEditor(String role) {
    if (!Role.OWNER.dbValue().equals(role) && !Role.EDITOR.dbValue().equals(role)) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "owner or editor required");
    }
  }
}
