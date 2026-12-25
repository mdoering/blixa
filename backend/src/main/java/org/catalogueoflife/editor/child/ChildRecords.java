package org.catalogueoflife.editor.child;

import java.util.List;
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

// The records of a name that go when the name itself is deleted or becomes a synonym. Nobody deletes
// them one by one, so without this the change log would not show that, or what, was lost.
// Call inside the caller's transaction (see AuditService).
@Component
public class ChildRecords {

  private record Kind<R>(String entity, BiFunction<Integer, List<Integer>, List<R>> findByUsages,
      ToIntFunction<R> id) {}

  // Dropped when the name becomes a synonym, see TaxonChildMapper.
  private final List<Kind<?>> taxonKinds;
  // Dropped only with the name itself (ON DELETE CASCADE).
  private final List<Kind<?>> nameKinds;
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
    this.taxonChildren = taxonChildren;
    this.audit = audit;
  }

  // Logs every record of these names as deleted. Call BEFORE deleting the names: the records go with
  // them. All records are held in memory, so pass a large selection in parts.
  public void logDeletedWith(int userId, int projectId, List<Integer> usageIds) {
    taxonKinds.forEach(k -> log(k, userId, projectId, usageIds));
    nameKinds.forEach(k -> log(k, userId, projectId, usageIds));
  }

  // Deletes, and logs, the records only a taxon can have.
  public void dropTaxonRecords(int userId, int projectId, int usageId) {
    taxonKinds.forEach(k -> log(k, userId, projectId, List.of(usageId)));
    taxonChildren.dropAll(projectId, usageId);
  }

  private <R> void log(Kind<R> kind, int userId, int projectId, List<Integer> usageIds) {
    audit.recordAll(projectId, userId, kind.entity(), Operation.DELETE,
        kind.findByUsages().apply(projectId, usageIds).stream()
            .map(r -> new AuditService.Entry(kind.id().applyAsInt(r), r, null)).toList());
  }
}
