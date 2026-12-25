package org.catalogueoflife.editor.name.dto;

import org.catalogueoflife.editor.name.Status;

// A usage id with its status (NameUsageMapper.findStatuses).
public record IdStatus(int id, Status status) {}
