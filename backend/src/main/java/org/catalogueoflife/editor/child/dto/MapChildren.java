package org.catalogueoflife.editor.child.dto;

import java.util.List;

// GET /api/projects/{pid}/usages/{uid}/map/children response: the distributions of all names below the
// usage, grouped by area, and their type specimens. A large group can have more specimens than a map can
// show: typeSpecimenCount is the number of all of them.
public record MapChildren(
    List<MapAreaGroup> distributions,
    List<MapPointRecord> typeSpecimens,
    int typeSpecimenCount) {}
