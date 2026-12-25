import { api } from './client';

export interface MapAreaRecord {
  usageId: number;
  name: string | null;
  gazetteer: string | null;
  areaId: string | null;
  area: string | null;
  establishmentMeans: string | null;
  threatStatus: string | null;
  referenceId: number | null;
  remarks: string | null;
}

// All names below the usage that are recorded for the same area with the same establishment means.
export interface MapAreaGroup {
  gazetteer: string | null;
  areaId: string | null;
  area: string | null;
  establishmentMeans: string | null;
  nameCount: number;
  names: string[]; // at most 10 of them
}

export interface MapPointRecord {
  usageId: number;
  name: string | null;
  status: string | null;
  latitude: number | null;
  longitude: number | null;
  locality: string | null;
}

export interface MapData {
  colId: string | null;
  distributions: MapAreaRecord[];
  typeSpecimens: MapPointRecord[];
}

export interface MapChildren {
  distributions: MapAreaGroup[];
  typeSpecimens: MapPointRecord[]; // at most 5000 of them
  typeSpecimenCount: number;
}

// GET /api/projects/{pid}/usages/{usageId}/map -- the distributions and type specimens of the usage.
export function getMapData(pid: number, usageId: number): Promise<MapData> {
  return api<MapData>(`/api/projects/${pid}/usages/${usageId}/map`);
}

// The same for everything below it. Takes seconds for a very large group, so only ask when needed.
export function getMapChildren(pid: number, usageId: number): Promise<MapChildren> {
  return api<MapChildren>(`/api/projects/${pid}/usages/${usageId}/map/children`);
}
