package org.catalogueoflife.editor.child.dto;

// One distribution record of the focal usage, with every field: the map colours areas by
// establishment means (like ChecklistBank) and shows the record in a popover.
public record MapAreaRecord(
    Integer usageId,
    String name,
    String gazetteer,
    String areaId,
    String area,
    String establishmentMeans,
    String threatStatus,
    Integer referenceId,
    String remarks) {}
