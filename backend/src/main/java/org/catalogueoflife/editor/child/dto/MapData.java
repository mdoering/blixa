package org.catalogueoflife.editor.child.dto;

import java.util.List;

// GET /api/projects/{pid}/usages/{uid}/map response: the usage's bare COL id (parsed from its
// alternative_id, or null if it isn't matched to COL), its distributions and its type specimens.
public record MapData(
    String colId,
    List<MapAreaRecord> distributions,
    List<MapPointRecord> typeSpecimens) {}
