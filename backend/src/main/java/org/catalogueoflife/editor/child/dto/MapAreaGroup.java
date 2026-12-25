package org.catalogueoflife.editor.child.dto;

import java.util.List;

// All names below the focal one that have a distribution record for the same area with the same
// establishment means. A plain class, as MyBatis can't pass an array to a record's constructor
// without naming every argument.
public class MapAreaGroup {
  private String gazetteer;
  private String areaId;
  private String area;
  private String establishmentMeans;
  private int nameCount;
  private List<String> names; // at most 10 of them

  public String getGazetteer() { return gazetteer; }
  public void setGazetteer(String gazetteer) { this.gazetteer = gazetteer; }
  public String getAreaId() { return areaId; }
  public void setAreaId(String areaId) { this.areaId = areaId; }
  public String getArea() { return area; }
  public void setArea(String area) { this.area = area; }
  public String getEstablishmentMeans() { return establishmentMeans; }
  public void setEstablishmentMeans(String establishmentMeans) { this.establishmentMeans = establishmentMeans; }
  public int getNameCount() { return nameCount; }
  public void setNameCount(int nameCount) { this.nameCount = nameCount; }
  public List<String> getNames() { return names; }
  public void setNames(List<String> names) { this.names = names; }
}
