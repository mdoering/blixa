package org.catalogueoflife.editor.name.dto;

// Record counts behind each TaxonDetail tab (GET /usages/{id}/counts), so the tab labels can show
// "Synonyms (3)" without loading every tab's list. `properties` backs the Biology tab. The references
// count is not here -- the client derives it from the usage's own referenceId list. `children` are the
// direct children of any status, which the demote and delete dialogs ask about.
public record UsageCounts(int children, int synonyms, int nameRelations, int typeMaterial, int vernaculars,
    int distributions, int media, int estimates, int properties, int issues, int discussions) {}
