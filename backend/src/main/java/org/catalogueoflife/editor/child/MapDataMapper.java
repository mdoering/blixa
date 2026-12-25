package org.catalogueoflife.editor.child;

import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Result;
import org.apache.ibatis.annotations.Results;
import org.apache.ibatis.annotations.Select;
import org.catalogueoflife.editor.child.dto.MapAreaGroup;
import org.catalogueoflife.editor.child.dto.MapAreaRecord;
import org.catalogueoflife.editor.child.dto.MapPointRecord;
import org.catalogueoflife.editor.name.StringArrayTypeHandler;

// Distributions and type specimens for the map: those of a name, and those of everything below it. The
// latter may be the whole project, so they are grouped or limited here.
@Mapper
public interface MapDataMapper {

  // Walks DOWN the tree via parent_id (like TreeMapper.subtreeUsages, whatever the status: a synonym
  // can never be a parent). The depth guard matches every other recursive CTE in this codebase: a
  // bound in case a cycle ever slips past the write-time guards (TreeMapper.isDescendant).
  String SUBTREE = """
      WITH RECURSIVE sub AS (
        SELECT id, 0 AS depth FROM name_usage WHERE project_id = #{projectId} AND id = #{usageId}
        UNION ALL
        SELECT c.id, sub.depth + 1 FROM name_usage c JOIN sub
          ON c.project_id = #{projectId} AND c.parent_id = sub.id
        WHERE sub.depth < 10000
      )
      """;

  @Select("""
      SELECT d.usage_id, u.scientific_name AS name, d.gazetteer, d.area_id, d.area,
             d.establishment_means, d.threat_status, d.reference_id, d.remarks
      FROM distribution d
      JOIN name_usage u ON u.project_id = d.project_id AND u.id = d.usage_id
      WHERE d.project_id = #{projectId} AND d.usage_id = #{usageId}
      ORDER BY d.id
      """)
  List<MapAreaRecord> findDistributions(@Param("projectId") int projectId, @Param("usageId") int usageId);

  // The distributions below the focal usage, one row per area and establishment means. Areas without a
  // code can't be drawn: they come last, the most common first, and are the ones to give way to the limit.
  @Select(SUBTREE + """
      SELECT g.gazetteer, g.area_id, g.area, g.establishment_means, g.name_count,
        ARRAY(SELECT u.scientific_name FROM name_usage u
              WHERE u.project_id = #{projectId} AND u.id = ANY(g.sample)
              ORDER BY u.scientific_name) AS names
      FROM (
        SELECT d.gazetteer, d.area_id, min(d.area) AS area, d.establishment_means,
          count(DISTINCT d.usage_id) AS name_count,
          (array_agg(DISTINCT d.usage_id))[1:10] AS sample
        FROM distribution d JOIN sub ON d.usage_id = sub.id
        WHERE d.project_id = #{projectId} AND d.usage_id <> #{usageId}
        GROUP BY d.gazetteer, d.area_id, CASE WHEN d.area_id IS NULL THEN d.area END, d.establishment_means
      ) g
      ORDER BY (g.area_id IS NULL), g.name_count DESC, g.gazetteer, g.area_id, g.area, g.establishment_means
      LIMIT #{limit}
      """)
  @Results(@Result(property = "names", column = "names", typeHandler = StringArrayTypeHandler.class))
  List<MapAreaGroup> findChildDistributions(@Param("projectId") int projectId,
      @Param("usageId") int usageId, @Param("limit") int limit);

  @Select("""
      SELECT tm.usage_id, u.scientific_name AS name, tm.status, tm.latitude, tm.longitude, tm.locality
      FROM type_material tm
      JOIN name_usage u ON u.project_id = tm.project_id AND u.id = tm.usage_id
      WHERE tm.project_id = #{projectId} AND tm.usage_id = #{usageId}
        AND tm.latitude IS NOT NULL AND tm.longitude IS NOT NULL
      ORDER BY tm.id
      """)
  List<MapPointRecord> findTypePoints(@Param("projectId") int projectId, @Param("usageId") int usageId);

  @Select(SUBTREE + """
      SELECT tm.usage_id, u.scientific_name AS name, tm.status, tm.latitude, tm.longitude, tm.locality
      FROM type_material tm JOIN sub ON tm.usage_id = sub.id
      JOIN name_usage u ON u.project_id = #{projectId} AND u.id = tm.usage_id
      WHERE tm.project_id = #{projectId} AND tm.usage_id <> #{usageId}
        AND tm.latitude IS NOT NULL AND tm.longitude IS NOT NULL
      ORDER BY tm.usage_id, tm.id
      LIMIT #{limit}
      """)
  List<MapPointRecord> findChildTypePoints(@Param("projectId") int projectId,
      @Param("usageId") int usageId, @Param("limit") int limit);

  @Select(SUBTREE + """
      SELECT count(*) FROM type_material tm JOIN sub ON tm.usage_id = sub.id
      WHERE tm.project_id = #{projectId} AND tm.usage_id <> #{usageId}
        AND tm.latitude IS NOT NULL AND tm.longitude IS NOT NULL
      """)
  int countChildTypePoints(@Param("projectId") int projectId, @Param("usageId") int usageId);
}
