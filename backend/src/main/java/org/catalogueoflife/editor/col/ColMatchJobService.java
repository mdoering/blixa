package org.catalogueoflife.editor.col;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.catalogueoflife.editor.col.dto.ColMatchRunResponse;
import org.catalogueoflife.editor.name.ClbMatchClient;
import org.catalogueoflife.editor.name.ColMatchService;
import org.catalogueoflife.editor.name.NameUsage;
import org.catalogueoflife.editor.name.NameUsageMapper;
import org.catalogueoflife.editor.name.NameUsageService;
import org.catalogueoflife.editor.name.dto.RankName;
import org.catalogueoflife.editor.project.IdentifierScope;
import org.catalogueoflife.editor.project.Project;
import org.catalogueoflife.editor.project.ProjectMapper;
import org.catalogueoflife.editor.project.ProjectService;
import org.catalogueoflife.editor.project.Role;
import org.catalogueoflife.editor.validation.Issue;
import org.catalogueoflife.editor.validation.IssueMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;

// The project-wide bulk match job: matchOneScope re-matches a single usage against ONE of the
// project's configured matchable identifier scopes (an IdentifierScope whose datasetKey is
// non-blank -- see Project.getIdentifierScopes) and reconciles the stored <scope>: alternativeId +
// a <scope>_id_* issue flag; runSync iterates every usage x every matchable scope in a project and
// tallies the outcomes into a col_match_run row (one row still covers the whole run, across all
// scopes). start/run are the async trigger (ColMatchRunController -> start, which authorizes the
// caller and inserts the RUNNING row on the request thread, then fires run() -- @Async off
// ColMatchAsyncConfig's dedicated single-thread pool -- so the request returns immediately with a
// 202 while the (possibly long) project-wide match proceeds in the background). matchOneScope/
// runSync stay deliberately off-request internally (no AuditService.record/ValidationEvent): the
// flags + the col_match_run row ARE the audit record for this feature.
@Service
public class ColMatchJobService {

  private static final Logger log = LoggerFactory.getLogger(ColMatchJobService.class);

  private static final String ENTITY = "name_usage";

  /** Names looked up between two updates of the run's row. */
  private static final int BATCH = 50;
  /** So many failed lookups, with none that worked in between, mean that CLB is down. */
  private static final int OUTAGE = 100;

  private final NameUsageMapper usages;
  private final IssueMapper issues;
  private final ProjectMapper projects;
  private final ProjectService projectService;
  private final ClbMatchClient clb;
  private final ColMatchRunMapper runs;
  private final int parallelLookups;

  // Self-reference through the Spring proxy so run()'s @Async and runSync's per-usage-per-scope
  // matchOneScope calls actually go through their proxied annotations (@Async / @Transactional) --
  // see start()/run()/runSync() below, and ValidationService's identical `self` field for the same
  // reason: a plain `this.foo(...)` call bypasses the proxy entirely. @Lazy avoids a circular
  // bean-creation error (this bean depending on itself while still being constructed).
  @Autowired
  @Lazy
  private ColMatchJobService self;

  public ColMatchJobService(NameUsageMapper usages, IssueMapper issues, ProjectMapper projects,
      ProjectService projectService, ClbMatchClient clb, ColMatchRunMapper runs,
      @Value("${coldp.col.parallel-lookups:4}") int parallelLookups) {
    this.usages = usages;
    this.issues = issues;
    this.projects = projects;
    this.projectService = projectService;
    this.clb = clb;
    this.runs = runs;
    this.parallelLookups = parallelLookups;
  }

  private static final String RUN_IN_PROGRESS = "a COL match run is already in progress for this project";

  // Authorizes the caller (owner/editor, same tier as IssueService.revalidateProject -- a write-
  // adjacent bulk action, not a read), enforces the one-active-run-per-project guard, inserts the
  // RUNNING col_match_run row synchronously (so the 202 response always has a real id to poll), and
  // fires the async run through `self` so @Async actually applies, then reads the row straight back
  // for the response body.
  public ColMatchRunResponse start(int userId, int projectId) {
    requireOwnerOrEditor(projectService.requireRole(userId, projectId));
    // Friendly pre-check: avoids the multi-minute job even starting a second time for the common
    // case (no race). col_match_run_active_idx (V13) is the race-proof backstop below for the two-
    // concurrent-requests case this check alone can't catch.
    if (runs.findRunningByProject(projectId) != null) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, RUN_IN_PROGRESS);
    }
    ColMatchRun run = resumable(projectId);
    try {
      if (run == null) {
        run = new ColMatchRun();
        run.setProjectId(projectId);
        runs.insertRunning(run);
      } else {
        runs.resume(run.getId());
      }
    } catch (DuplicateKeyException e) {
      // Lost the race against another concurrent start() for the same project: both passed the
      // pre-check above before either INSERT committed. col_match_run_active_idx (a partial unique
      // index on project_id WHERE status='RUNNING') rejects the second INSERT -- same friendly 409
      // as the pre-check, just reached via the DB-level backstop instead.
      throw new ResponseStatusException(HttpStatus.CONFLICT, RUN_IN_PROGRESS);
    }
    try {
      self.run(projectId, run.getId(), userId);
    } catch (TaskRejectedException e) {
      // The single-thread, bounded-queue (queueCapacity(50)) executor is full: self.run(...) throws
      // synchronously at this call site, before run()'s own try/catch (which maps failures to
      // runs.fail) ever gets a chance to run. Without this catch the just-inserted RUNNING row would
      // be stuck forever (nothing left to process it) and the caller would see an unhandled 500
      // instead of a clean, retryable 503.
      runs.fail(run.getId(), "match service busy — try again later");
      throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
          "COL match service busy, try again later");
    }
    return ColMatchRunResponse.of(runs.findById(run.getId()));
  }

  // The last run, if it failed or was interrupted on its way no more than a week ago: a run over a large
  // project takes hours, so starting again goes on after the last name it looked up. A run continues in
  // its own row, with its counts.
  private ColMatchRun resumable(int projectId) {
    ColMatchRun last = runs.findLatestByProject(projectId);
    boolean stopped = last != null && "FAILED".equals(last.getStatus()) && last.getLastUsageId() != null
        && last.getFinishedAt() != null
        && last.getFinishedAt().isAfter(OffsetDateTime.now().minusDays(7));
    return stopped ? last : null;
  }

  // Poll target for the 202's id: any project member may check progress (same "any role may read"
  // convention as IssueService.list/summary), 404 both for a non-member and for a runId that exists
  // but belongs to a different project -- never leaking another project's run.
  public ColMatchRunResponse getRun(int userId, int projectId, long runId) {
    projectService.requireRole(userId, projectId);
    ColMatchRun run = runs.findById(runId);
    if (run == null || !run.getProjectId().equals(projectId)) {
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "col-match run not found");
    }
    return ColMatchRunResponse.of(run);
  }

  // Latest-run view (ProjectMetadataPage load-on-mount): any project member may read (same "any
  // role may read" convention as getRun above), returns null (-> 204 at the controller) rather than
  // 404 when the project has never had a run -- distinct from getRun's 404, which signals a runId
  // that doesn't belong to this project at all.
  public ColMatchRunResponse latest(int userId, int projectId) {
    projectService.requireRole(userId, projectId);
    ColMatchRun run = runs.findLatestByProject(projectId);
    return run == null ? null : ColMatchRunResponse.of(run);
  }

  private static void requireOwnerOrEditor(String role) {
    if (!Role.OWNER.dbValue().equals(role) && !Role.EDITOR.dbValue().equals(role)) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "owner or editor required");
    }
  }

  // The async body: runs on ColMatchAsyncConfig's single-thread pool, off the request thread that
  // called start(). Any exception escaping runSync (e.g. usages.findAllIds itself failing, or a
  // runs.tick/finish write failing) marks the whole row FAILED with the exception's message rather
  // than leaving it stuck RUNNING forever -- there is no caller left to propagate the exception to
  // once we're here, same contract as ValidationTrigger's catch.
  @Async(ColMatchAsyncConfig.EXECUTOR_BEAN)
  public void run(int projectId, long runId, int userId) {
    try {
      runSync(projectId, runId, userId);
    } catch (Exception | Error e) { // an Error too: the run must not stay RUNNING
      log.warn("col-match run {} failed for project {}: {}", runId, projectId, e.getMessage(), e);
      runs.fail(runId, e.getMessage());
    }
  }

  // Re-matches one usage against ONE matchable scope's CLB dataset and reconciles: VERIFIED
  // (matched == stored, nothing to write), UPDATED (stored != null but changed), ADDED (was
  // unmatched, now matched), or UNMATCHED (no match at all in this scope). The outcome/flag-to-write
  // is computed first (newRule/severity/message, newRule==null for VERIFIED), then
  // reconcileScopeFlag below reconciles it against whatever <scope>_id_* flag(s) already exist for
  // the usage IN THIS SCOPE -- the SAME rule recurring is PRESERVED as-is (a curator's ACCEPTED
  // review of a still-firing <scope>_id_missing survives a re-run instead of being reset to OPEN),
  // mirroring ValidationService.revalidateUsage's reopen/updateFinding reconcile rather than an
  // unconditional deleteScopeFlags-then-insert. A missing usage (deleted concurrently, or a stale
  // id) is treated as UNMATCHED with no flag reconcile at all, since there is no entity left to
  // flag.
  //
  // CLB is asked outside of any transaction, so that a slow answer doesn't hold a database connection.
  public ColOutcome matchOneScope(int projectId, int usageId, IdentifierScope scope, int userId) {
    NameUsage u = usages.findByIdInProject(projectId, usageId);
    if (u == null) {
      return ColOutcome.UNMATCHED;
    }
    Project project = projects.findById(projectId);
    // Project.nomCode is the NomCode enum (see ProjectService.parseNomCode); its name() is already
    // upper-case (ZOOLOGICAL, BOTANICAL, ...) which the CLB `code` param parses tolerantly -- same
    // derivation as ColMatchService.match.
    String code = project == null || project.getNomCode() == null ? null : project.getNomCode().name();
    String rank = u.getRank() == null ? null : u.getRank().toLowerCase(Locale.ROOT);
    List<RankName> classification = usages.findClassification(projectId, usageId);
    JsonNode root = clb.match(scope.datasetKey(), u.getScientificName(), u.getAuthorship(), rank,
        code, classification);
    return self.storeMatch(projectId, u, scope, bestColId(root), userId);
  }

  // The second half of matchOneScope, for the version of the name CLB was asked about.
  @Transactional
  public ColOutcome storeMatch(int projectId, NameUsage u, IdentifierScope scope, String matched,
      int userId) {
    int usageId = u.getId();
    String stored = ColMatchService.scopedIdFrom(u.getAlternativeId(), scope.scope());

    // Lower-case the scope for the rule keys so they match the CURIE prefix casing (scopedIdFrom /
    // mergeScopedId lower-case it too) -- a project configuring `IPNI` stores `ipni:<id>` and
    // `ipni_id_*` flags consistently, not `IPNI_id_*`.
    String scopeKey = scope.scope().toLowerCase(Locale.ROOT);
    String addedRule = scopeKey + "_id_added";
    String updatedRule = scopeKey + "_id_updated";
    String missingRule = scopeKey + "_id_missing";

    ColOutcome outcome;
    String newRule = null;
    String severity = null;
    String message = null;

    if (matched == null) {
      newRule = missingRule;
      severity = "WARNING";
      message = "No " + scopeKey + " match for " + u.getScientificName();
      outcome = ColOutcome.UNMATCHED;
    } else if (matched.equals(stored)) {
      outcome = ColOutcome.VERIFIED;
    } else {
      // Add or update the id -- CAS on the version just read above (matchOneScope runs standalone,
      // not behind a lock, so a concurrent edit of this same usage loses the race here exactly like
      // any other optimistic-concurrency write in this app).
      List<String> merged = NameUsageService.mergeScopedId(u.getAlternativeId(), scopeKey, matched);
      int rows = usages.updateAlternativeId(projectId, usageId, merged, userId, u.getVersion());
      if (rows == 0) {
        // Lost the optimistic-lock race: the usage was edited concurrently during the CLB round-trip
        // (u.getVersion() no longer matches the row). Make no claim this run -- insert no flag and
        // report VERIFIED (a no-op this run); the next run re-reads the now-changed row and
        // reconciles then.
        outcome = ColOutcome.VERIFIED;
      } else if (stored == null) {
        newRule = addedRule;
        severity = "INFO";
        message = "Added " + scopeKey + ":" + matched;
        outcome = ColOutcome.ADDED;
      } else {
        newRule = updatedRule;
        severity = "INFO";
        message = scopeKey + " id changed " + scopeKey + ":" + stored + " -> " + scopeKey + ":" + matched;
        outcome = ColOutcome.UPDATED;
      }
    }

    reconcileScopeFlag(projectId, usageId, scopeKey, newRule, severity, message);
    return outcome;
  }

  // Reconciles the usage's existing <scope>_id_* flag(s) (normally 0 or 1, via
  // IssueMapper.findScopeFlags scoped to THIS scope's three rule keys) against this run's target
  // flag (newRule==null means "no flag warranted" -- VERIFIED, both the stored==matched path and
  // the CAS-miss path). The SAME rule recurring is kept untouched (its review status, e.g.
  // ACCEPTED, survives); anything else found (resolved, a different rule, or a stray duplicate) is
  // deleted; a genuinely new rule is inserted OPEN. This is the status-preserving counterpart to
  // ValidationService.revalidateUsage's reopen/updateFinding reconcile, scoped to the three
  // <scope>_id_* rule keys that method deliberately ignores (see its `ruleKeys` guard).
  private void reconcileScopeFlag(int projectId, int usageId, String scopeKey, String newRule,
      String severity, String message) {
    List<Issue> existing = issues.findScopeFlags(projectId, ENTITY, usageId,
        scopeKey + "_id_added", scopeKey + "_id_updated", scopeKey + "_id_missing");
    boolean keptMatching = false;
    for (Issue e : existing) {
      if (newRule != null && e.getRule().equals(newRule) && !keptMatching) {
        keptMatching = true; // same flag recurs -> preserve it (status untouched)
      } else {
        issues.deleteByIds(List.of(e.getId())); // resolved / different-rule / stray duplicate -> remove
      }
    }
    if (newRule != null && !keptMatching) {
      issues.insertColFlag(projectId, ENTITY, usageId, newRule, severity, message); // new -> OPEN
    }
  }

  // Looks up every name of the project (by id) in every matchable scope, a few names at a time, and adds
  // the outcomes to the run's row batch by batch. A run that was stopped goes on after its last batch;
  // total covers what it did before plus what is left. A project with no matchable scope finishes
  // immediately with total 0.
  //
  // Each lookup stores its result in a transaction of its own (storeMatch), so runSync must not be
  // @Transactional. A lookup that fails, for example because CLB answers with an error, counts as FAILED
  // and leaves the name as it is, its identifier and flags included. If CLB doesn't answer at all any
  // more, the run stops, and the names of the failed batches are looked up again when it goes on.
  public void runSync(int projectId, long runId, int userId) throws InterruptedException {
    List<IdentifierScope> matchable = matchableScopes(projects.findById(projectId));
    ColMatchRun run = runs.findById(runId);
    int after = run.getLastUsageId() == null ? 0 : run.getLastUsageId();
    List<Integer> ids = usages.findAllIds(projectId).stream().filter(id -> id > after).toList();
    runs.setTotal(runId, run.getProcessed() + ids.size() * matchable.size());
    if (!matchable.isEmpty()) {
      Map<ColOutcome, Long> open = new EnumMap<>(ColOutcome.class); // not in the run's row yet
      try (ExecutorService lookups = Executors.newFixedThreadPool(parallelLookups,
          Thread.ofPlatform().name("col-lookup-", 0).daemon().factory())) {
        for (int from = 0; from < ids.size(); from += BATCH) {
          List<Integer> batch = ids.subList(from, Math.min(from + BATCH, ids.size()));
          List<Callable<List<ColOutcome>>> tasks = batch.stream()
              .<Callable<List<ColOutcome>>>map(id -> () -> matchAllScopes(projectId, id, matchable, userId))
              .toList();
          boolean answered = false;
          for (Future<List<ColOutcome>> lookup : lookups.invokeAll(tasks)) {
            for (ColOutcome outcome : lookup.resultNow()) {
              open.merge(outcome, 1L, Long::sum);
              answered |= outcome != ColOutcome.FAILED;
            }
          }
          if (!answered && open.get(ColOutcome.FAILED) >= OUTAGE) {
            throw new IllegalStateException("ChecklistBank doesn't answer. Start again later to go on "
                + "with the names not looked up yet.");
          }
          if (answered || from + BATCH >= ids.size()) {
            runs.addOutcomes(runId, open, batch.getLast());
            open.clear();
          }
        }
      }
    }
    runs.finish(runId);
  }

  // The scopes of one name one after the other, as each of them may add an identifier to it.
  private List<ColOutcome> matchAllScopes(int projectId, int usageId, List<IdentifierScope> scopes,
      int userId) {
    List<ColOutcome> outcomes = new ArrayList<>(scopes.size());
    for (IdentifierScope scope : scopes) {
      try {
        outcomes.add(matchOneScope(projectId, usageId, scope, userId));
      } catch (RuntimeException e) {
        log.debug("Looking up usage {}/{} in {} failed", projectId, usageId, scope.scope(), e);
        outcomes.add(ColOutcome.FAILED);
      }
    }
    return outcomes;
  }

  // A scope is matchable iff its datasetKey is non-blank (see IdentifierScope's javadoc); a project
  // with no identifierScopes configured at all (null, the default for a freshly created project)
  // has none.
  private static List<IdentifierScope> matchableScopes(Project project) {
    if (project == null || project.getIdentifierScopes() == null) {
      return List.of();
    }
    return project.getIdentifierScopes().stream()
        // A blank/absent scope name can only arrive via a direct API POST (the UI drops blank-scope
        // rows); guard it here too so a `{datasetKey}`-only entry can't become "matchable" and then
        // NPE in mergeScopedId / write a `:<id>` CURIE and `null_id_*` flags.
        .filter(s -> s.scope() != null && !s.scope().isBlank())
        .filter(s -> s.datasetKey() != null && !s.datasetKey().isBlank())
        .toList();
  }

  // The matched id: root.path("usage").path("id") as text, but only when the response's overall
  // `type` isn't NONE and the usage node is actually present (mirrors ColMatchService.addCandidate's
  // same two guards on the CLB /match/nameusage response shape) -- else null (no match).
  private static String bestColId(JsonNode root) {
    if ("NONE".equals(root.path("type").asString(null))) {
      return null;
    }
    JsonNode usageNode = root.path("usage");
    if (usageNode.isMissingNode() || usageNode.isNull()) {
      return null;
    }
    return usageNode.path("id").asString(null);
  }
}
