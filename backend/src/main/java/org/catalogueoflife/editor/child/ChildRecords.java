package org.catalogueoflife.editor.child;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.ToIntFunction;
import org.catalogueoflife.editor.audit.AuditService;
import org.catalogueoflife.editor.audit.Operation;
import org.catalogueoflife.editor.child.dto.DistributionResponse;
import org.catalogueoflife.editor.child.dto.EstimateResponse;
import org.catalogueoflife.editor.child.dto.MediaResponse;
import org.catalogueoflife.editor.child.dto.NameRelationResponse;
import org.catalogueoflife.editor.child.dto.PropertyResponse;
import org.catalogueoflife.editor.child.dto.TypeMaterialResponse;
import org.catalogueoflife.editor.child.dto.VernacularResponse;
import org.springframework.stereotype.Component;

// The records of a name that go when the name itself is deleted or becomes a synonym, or move when it
// is merged. Nobody changes them one by one, so without this the change log would not show it.
// Call inside the caller's transaction (see AuditService).
@Component
public class ChildRecords {

  private record Kind<R>(String entity, BiFunction<Integer, List<Integer>, List<R>> findByUsages,
      ToIntFunction<R> id) {}

  // Dropped when the name becomes a synonym, see TaxonChildMapper.
  private final List<Kind<?>> taxonKinds;
  // Dropped only with the name itself (ON DELETE CASCADE).
  private final List<Kind<?>> nameKinds;
  private final NameRelationMapper relations;
  private final TaxonChildMapper taxonChildren;
  private final AuditService audit;

  public ChildRecords(VernacularMapper vernaculars, DistributionMapper distributions, MediaMapper media,
      EstimateMapper estimates, PropertyMapper properties, TypeMaterialMapper typeMaterial,
      NameRelationMapper relations, TaxonChildMapper taxonChildren, AuditService audit) {
    this.taxonKinds = List.of(
        new Kind<>("vernacular", vernaculars::findByUsages, VernacularResponse::id),
        new Kind<>("distribution", distributions::findByUsages, DistributionResponse::id),
        new Kind<>("media", media::findByUsages, MediaResponse::id),
        new Kind<>("estimate", estimates::findByUsages, EstimateResponse::id),
        new Kind<>("property", properties::findByUsages, PropertyResponse::id));
    this.nameKinds = List.of(
        new Kind<>("type_material", typeMaterial::findByUsages, TypeMaterialResponse::id),
        new Kind<>("name_relation", relations::findByUsages, NameRelationResponse::id));
    this.relations = relations;
    this.taxonChildren = taxonChildren;
    this.audit = audit;
  }

  // Logs every record of these names as deleted, and the relations other names have to them. Call
  // BEFORE deleting the names: the records go with them. All records are held in memory, so pass a
  // large selection in parts, with all names to be deleted as `deleted`.
  public void logDeletedWith(int userId, int projectId, List<Integer> usageIds, Set<Integer> deleted) {
    taxonKinds.forEach(k -> log(k, userId, projectId, usageIds));
    nameKinds.forEach(k -> log(k, userId, projectId, usageIds));
    // A relation between two deleted names is logged with the name it belongs to.
    audit.recordAll(projectId, userId, "name_relation", Operation.DELETE,
        relations.findByRelatedAny(projectId, usageIds).stream()
            .filter(r -> !deleted.contains(r.usageId()))
            .map(r -> new AuditService.Entry(r.id(), r, null)).toList());
  }

  // Logs that every record of the name `from` now belongs to `to`. Call BEFORE moving them.
  public void logMoved(int userId, int projectId, int from, int to) {
    taxonKinds.forEach(k -> logMoved(k, userId, projectId, from, to));
    nameKinds.forEach(k -> logMoved(k, userId, projectId, from, to));
    List<NameRelationResponse> pointingHere = relations.findByRelated(projectId, from);
    audit.recordAll(projectId, userId, "name_relation", Operation.UPDATE, pointingHere.stream()
        .map(r -> new AuditService.Entry(r.id(), Map.of("relatedUsageId", from), Map.of("relatedUsageId", to)))
        .toList());
  }

  // Whether the name has a record only a taxon can have.
  public boolean hasTaxonRecords(int projectId, int usageId) {
    return taxonKinds.stream().anyMatch(k -> !k.findByUsages().apply(projectId, List.of(usageId)).isEmpty());
  }

  // Deletes, and logs, the records only a taxon can have.
  public void dropTaxonRecords(int userId, int projectId, int usageId) {
    taxonKinds.forEach(k -> log(k, userId, projectId, List.of(usageId)));
    taxonChildren.dropAll(projectId, usageId);
  }

  private <R> void logMoved(Kind<R> kind, int userId, int projectId, int from, int to) {
    audit.recordAll(projectId, userId, kind.entity(), Operation.UPDATE,
        kind.findByUsages().apply(projectId, List.of(from)).stream()
            .map(r -> new AuditService.Entry(kind.id().applyAsInt(r), Map.of("usageId", from), Map.of("usageId", to)))
            .toList());
  }

  private <R> void log(Kind<R> kind, int userId, int projectId, List<Integer> usageIds) {
    audit.recordAll(projectId, userId, kind.entity(), Operation.DELETE,
        kind.findByUsages().apply(projectId, usageIds).stream()
            .map(r -> new AuditService.Entry(kind.id().applyAsInt(r), r, null)).toList());
  }
}
