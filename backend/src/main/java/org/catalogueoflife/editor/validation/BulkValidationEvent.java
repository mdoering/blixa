package org.catalogueoflife.editor.validation;

import java.util.List;

// Shorthand for one ValidationEvent per usage, for a write that already holds the ids of all the
// usages it touched (e.g. NameUsageService.bulkChangeStatus). Same contract as ValidationEvent:
// ValidationTrigger revalidates everything one transaction published in a single async task.
public record BulkValidationEvent(int projectId, List<Integer> usageIds) {}
