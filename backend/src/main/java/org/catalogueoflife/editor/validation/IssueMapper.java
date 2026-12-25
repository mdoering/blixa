package org.catalogueoflife.editor.validation;

import java.util.List;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import org.catalogueoflife.editor.validation.dto.IssueResponse;

// map-underscore-to-camel-case (application.yml) auto-maps every selected column onto Issue's
// properties, the same way Task/Change/Project's simple selects do. `context` is JSONB (see
// V7__issue.sql) and is bound/read as raw JSON text via the same #{param}::jsonb cast used by
// Change.diff/Project.metadata (see ChangeMapper/ProjectMapper). Read queries beyond findByEntity
// (list/filter/summary) are added in Task 2's IssueService/IssueController.
@Mapper
public interface IssueMapper {

  // Serializes concurrent ValidationService.revalidateUsage runs for the SAME (project, usage) --
  // now that Task 3 wires an async auto-revalidate trigger off every write, an on-demand/manual
  // revalidate for a usage can otherwise race the auto-trigger firing for that same usage: both see
  // "no existing issue for this rule" and both try to INSERT, tripping the (project_id, entity_type,
  // entity_id, rule) UNIQUE constraint (see V7__issue.sql / ValidationReconcileIT). The lock is
  // scoped to the current transaction (pg_advisory_xact_lock auto-releases at commit/rollback), same
  // pattern as TreeMapper.lockProject; the second caller blocks until the first commits, then simply
  // sees the already-reconciled rows and updates instead of inserting.
  @Select("SELECT pg_advisory_xact_lock(#{projectId}, #{usageId}) IS NOT NULL")
  boolean lockUsage(@Param("projectId") int projectId, @Param("usageId") int usageId);

  @Insert("""
      INSERT INTO issue (project_id, entity_type, entity_id, rule, severity, message, context)
      VALUES (#{projectId}, #{entityType}, #{entityId}, #{rule}, #{severity}, #{message}, #{context}::jsonb)
      """)
  @Options(useGeneratedKeys = true, keyProperty = "id")
  void insert(Issue issue);

  // Every issue for one entity, regardless of status -- ValidationService.revalidateUsage
  // reconciles against ALL of them (even a DONE/REJECTED one can transition again).
  @Select("""
      SELECT * FROM issue
      WHERE project_id = #{projectId} AND entity_type = #{entityType} AND entity_id = #{entityId}
      """)
  List<Issue> findByEntity(@Param("projectId") int projectId, @Param("entityType") String entityType,
      @Param("entityId") int entityId);

  // Refreshes a still-firing rule's finding WITHOUT touching status/reviewer: an OPEN issue stays
  // OPEN, and an ACCEPTED/REJECTED reviewer decision survives the recompute (Global Constraint:
  // "reviewer decisions survive recompute").
  @Update("""
      UPDATE issue
      SET severity = #{severity}, message = #{message}, context = #{context}::jsonb, updated_at = now()
      WHERE id = #{id}
      """)
  int updateFinding(@Param("id") int id, @Param("severity") String severity,
      @Param("message") String message, @Param("context") String context);

  // A DONE issue (previously ACCEPTED, then cleared) whose rule fires again is a regression: back
  // to OPEN, clearing the stale reviewer/reviewedAt from the old, now-superseded review.
  @Update("""
      UPDATE issue
      SET severity = #{severity}, message = #{message}, context = #{context}::jsonb,
          status = 'OPEN', reviewer_id = NULL, reviewed_at = NULL, updated_at = now()
      WHERE id = #{id}
      """)
  int reopen(@Param("id") int id, @Param("severity") String severity,
      @Param("message") String message, @Param("context") String context);

  // An ACCEPTED issue whose finding cleared: the work is done, but the row is kept (not deleted)
  // as a completed-work record.
  @Update("UPDATE issue SET status = 'DONE', updated_at = now() WHERE id = #{id}")
  int markDone(@Param("id") int id);

  // An OPEN or REJECTED issue whose finding cleared simply disappears.
  @Delete("DELETE FROM issue WHERE id = #{id}")
  int deleteById(@Param("id") int id);

  // issue.entity_id is polymorphic (no cascade FK to name_usage/reference), so nothing at the DB
  // level cleans up an entity's issues when it's deleted -- without this, GET /issues would show
  // stale rows referencing a nonexistent entity forever. Called explicitly by the deleting service
  // (name/NameUsageService.delete, name/ReferenceService.delete) inside the same transaction as the
  // delete itself.
  @Delete("""
      DELETE FROM issue WHERE project_id = #{projectId} AND entity_type = #{entityType}
        AND entity_id = #{entityId}
      """)
  int deleteByEntity(@Param("projectId") int projectId, @Param("entityType") String entityType,
      @Param("entityId") int entityId);

  @Delete("""
      DELETE FROM issue WHERE project_id = #{projectId} AND entity_type = #{entityType}
        AND entity_id = ANY(#{entityIds,typeHandler=org.catalogueoflife.editor.name.IntegerArrayTypeHandler})
      """)
  int deleteByEntities(@Param("projectId") int projectId, @Param("entityType") String entityType,
      @Param("entityIds") List<Integer> entityIds);

  // Reviewer lifecycle transition (accept/reject/reopen, action -> status mapping owned by Task 2's
  // IssueService). Already needed here so ValidationReconcileIT can simulate "a reviewer accepted
  // this issue" directly, ahead of Task 2's review endpoint existing. reopen passes reviewerId=null
  // (IssueService.review's convention), so tying reviewed_at to reviewerId being null keeps the two
  // columns consistent: reopen clears BOTH reviewer_id and reviewed_at, same as the reconcile-driven
  // reopen in `reopen` above; accept/reject (non-null reviewerId) stamp reviewed_at = now().
  // jdbcType=INTEGER on the standalone `IS NULL` check is required: unlike `reviewer_id = ?` (whose
  // type Postgres infers from the target column), a bare `? IS NULL` gives Postgres no column
  // context to infer the parameter's type from, and it fails to prepare with "could not determine
  // data type of parameter" without an explicit type.
  @Update("""
      UPDATE issue
      SET status = #{status}, reviewer_id = #{reviewerId},
          reviewed_at = CASE WHEN #{reviewerId,jdbcType=INTEGER} IS NULL THEN NULL ELSE now() END,
          updated_at = now()
      WHERE id = #{id}
      """)
  int review(@Param("id") int id, @Param("status") String status, @Param("reviewerId") Integer reviewerId);

  // -- Task 2: read/summary queries for the issue API (list/filter, review lifecycle, on-demand
  // revalidate). All below LOWER() severity/status: the API speaks lowercase (Role.dbValue()/
  // TaskStatus.apiValue()'s convention), the column stores the enum's upper-case name().

  // Every issue for a project, optionally narrowed by status/severity/entityType/entityId (each
  // null -> unfiltered, per IssueService's normalize-or-null filter parsing); joins app_user for
  // the reviewer's username (null until reviewed). Ordered by severity criticality (ERROR first)
  // then newest-first -- a reviewer's queue surfaces the worst problems first. entityId is only
  // meaningful alongside entityType (ids are only unique per entity type) but is applied as its
  // own independent filter, matching how the frontend's getEntityIssues (entityType + entityId)
  // scopes a single entity's issues.
  @Select("""
      <script>
      SELECT i.id AS id, i.entity_type AS entityType, i.entity_id AS entityId, i.rule AS rule,
             LOWER(i.severity) AS severity, i.message AS message, i.context AS context,
             LOWER(i.status) AS status, i.created_at AS createdAt, i.updated_at AS updatedAt,
             i.reviewer_id AS reviewerId, u.username AS reviewerUsername, i.reviewed_at AS reviewedAt
      FROM issue i
      LEFT JOIN app_user u ON u.id = i.reviewer_id
      WHERE i.project_id = #{projectId}
      <if test="status != null">AND i.status = #{status}</if>
      <if test="severity != null">AND i.severity = #{severity}</if>
      <if test="entityType != null">AND i.entity_type = #{entityType}</if>
      <if test="entityId != null">AND i.entity_id = #{entityId}</if>
      ORDER BY CASE i.severity WHEN 'ERROR' THEN 0 WHEN 'WARNING' THEN 1 WHEN 'INFO' THEN 2 ELSE 3 END,
               i.created_at DESC
      LIMIT #{limit} OFFSET #{offset}
      </script>
      """)
  List<IssueResponse> findByProject(@Param("projectId") int projectId, @Param("status") String status,
      @Param("severity") String severity, @Param("entityType") String entityType,
      @Param("entityId") Integer entityId, @Param("limit") int limit, @Param("offset") int offset);

  // Single-issue read scoped to the project -- returns null both when the id doesn't exist and
  // when it belongs to a different project, so IssueService can turn either case into a 404
  // without leaking cross-project existence.
  @Select("""
      SELECT i.id AS id, i.entity_type AS entityType, i.entity_id AS entityId, i.rule AS rule,
             LOWER(i.severity) AS severity, i.message AS message, i.context AS context,
             LOWER(i.status) AS status, i.created_at AS createdAt, i.updated_at AS updatedAt,
             i.reviewer_id AS reviewerId, u.username AS reviewerUsername, i.reviewed_at AS reviewedAt
      FROM issue i
      LEFT JOIN app_user u ON u.id = i.reviewer_id
      WHERE i.project_id = #{projectId} AND i.id = #{id}
      """)
  IssueResponse findById(@Param("projectId") int projectId, @Param("id") int id);

  // Counts grouped by (status, severity) for the project's problems-view summary; IssueService
  // sums these along each axis into byStatus/bySeverity (see IssueSummaryResponse). Uppercase
  // (not LOWER()'d) since IssueService does its own lowercasing while building the maps.
  @Select("""
      SELECT status AS status, severity AS severity, COUNT(*) AS count
      FROM issue
      WHERE project_id = #{projectId}
      GROUP BY status, severity
      """)
  List<StatusSeverityCount> countByStatusSeverity(@Param("projectId") int projectId);

  // Same aggregation as countByStatusSeverity, but scoped to a set of name_usage ids -- the
  // subtree-scoped summary IssueService returns after a POST /usages/{id}/revalidate, so the caller
  // can show "N errors, M warnings in this group" rather than project-wide totals. The caller must
  // not pass an empty id list (an empty IN () is invalid SQL); IssueService short-circuits to an
  // empty summary in that case.
  @Select("""
      <script>
      SELECT status AS status, severity AS severity, COUNT(*) AS count
      FROM issue
      WHERE project_id = #{projectId} AND entity_type = 'name_usage'
        AND entity_id IN <foreach collection='ids' item='i' open='(' separator=',' close=')'>#{i}</foreach>
      GROUP BY status, severity
      </script>
      """)
  List<StatusSeverityCount> countByStatusSeverityForEntities(@Param("projectId") int projectId,
      @Param("ids") List<Integer> ids);

  // Internal aggregation row for countByStatusSeverity -- not exposed via the API directly (see
  // IssueSummaryResponse for the shape the API returns).
  record StatusSeverityCount(String status, String severity, long count) {}

  // -- col/ColMatchJobService: per-usage flag helpers for the bulk multi-scope match job. Distinct
  // from insert() above (which populates context/expects Issue's full shape via reflection): these
  // rule keys (<scope>_id_added, <scope>_id_updated, <scope>_id_missing -- one triple per configured
  // matchable IdentifierScope, e.g. col_id_added/ipni_id_added) carry no context. matchOneScope
  // reconciles against findScopeFlags below: the SAME rule recurring is PRESERVED as-is (status
  // untouched, e.g. an ACCEPTED col_id_missing survives a re-run), while a resolved/different-rule
  // flag is deleted and, if the new outcome still warrants a flag, a fresh one is inserted OPEN via
  // insertColFlag.

  @Insert("""
      INSERT INTO issue (project_id, entity_type, entity_id, rule, severity, message, status, created_at, updated_at)
      VALUES (#{projectId}, #{entityType}, #{entityId}, #{rule}, #{severity}, #{message}, 'OPEN', now(), now())
      """)
  int insertColFlag(@Param("projectId") int projectId, @Param("entityType") String entityType,
      @Param("entityId") int entityId, @Param("rule") String rule,
      @Param("severity") String severity, @Param("message") String message);

  // The entity's existing flag(s) (normally 0 or 1) for ONE scope's three rule keys --
  // ColMatchJobService.reconcileScopeFlag reconciles against these instead of an unconditional
  // delete+reinsert, so a still-firing flag (e.g. a recurring <scope>_id_missing) can be PRESERVED
  // with its reviewer status intact rather than being dropped and reborn OPEN, mirroring
  // ValidationService.revalidateUsage's status-preserving reconcile. The three rule strings are
  // passed explicitly (added/updated/missing, one call per scope) rather than built from a dynamic
  // IN-list: this is a plain annotation mapper, not a <script> mapper, and three fixed params keep
  // it that way. Same auto-map style as findByEntity above (plain SELECT *, no LOWER()/alias dance
  // -- that's only for the API-facing IssueResponse queries further down).
  @Select("SELECT * FROM issue WHERE project_id=#{projectId} AND entity_type=#{entityType} AND entity_id=#{entityId} "
      + "AND rule IN (#{added},#{updated},#{missing})")
  List<Issue> findScopeFlags(@Param("projectId") int projectId, @Param("entityType") String entityType,
      @Param("entityId") int entityId, @Param("added") String added, @Param("updated") String updated,
      @Param("missing") String missing);
}
