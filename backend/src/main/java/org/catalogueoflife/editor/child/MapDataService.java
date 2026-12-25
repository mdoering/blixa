package org.catalogueoflife.editor.child;

import java.util.List;
import org.catalogueoflife.editor.child.dto.MapChildren;
import org.catalogueoflife.editor.child.dto.MapData;
import org.catalogueoflife.editor.child.dto.MapPointRecord;
import org.catalogueoflife.editor.name.ColMatchService;
import org.catalogueoflife.editor.name.NameUsage;
import org.catalogueoflife.editor.name.NameUsageMapper;
import org.catalogueoflife.editor.project.ProjectService;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

// What the map of a name shows, read-only for any project member.
@Service
public class MapDataService {

  private static final int MAX_AREAS = 3000;
  private static final int MAX_POINTS = 5000;

  private final MapDataMapper mapper;
  private final NameUsageMapper usages;
  private final ProjectService projects;

  public MapDataService(MapDataMapper mapper, NameUsageMapper usages, ProjectService projects) {
    this.mapper = mapper;
    this.usages = usages;
    this.projects = projects;
  }

  public MapData get(int userId, int projectId, int usageId) {
    NameUsage focal = requireUsage(userId, projectId, usageId);
    return new MapData(ColMatchService.colIdFrom(focal.getAlternativeId()),
        mapper.findDistributions(projectId, usageId),
        mapper.findTypePoints(projectId, usageId));
  }

  /** The same for everything below the name, which can take seconds for the root of a large tree. */
  public MapChildren children(int userId, int projectId, int usageId) {
    requireUsage(userId, projectId, usageId);
    List<MapPointRecord> points = mapper.findChildTypePoints(projectId, usageId, MAX_POINTS);
    return new MapChildren(
        mapper.findChildDistributions(projectId, usageId, MAX_AREAS),
        points,
        points.size() < MAX_POINTS ? points.size() : mapper.countChildTypePoints(projectId, usageId));
  }

  private NameUsage requireUsage(int userId, int projectId, int usageId) {
    projects.requireRole(userId, projectId); // any project member may read
    NameUsage usage = usages.findByIdInProject(projectId, usageId);
    if (usage == null) {
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "name usage not found");
    }
    return usage;
  }
}
