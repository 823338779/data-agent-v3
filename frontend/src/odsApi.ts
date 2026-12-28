import { apiFetch, apiJson } from './api';

type SourceFields = { name: string; host: string; port: number; schema: string; username: string };
export type OdsSourceView = SourceFields & {
  id: string; passwordConfigured: boolean; configVersion: number; scopeVersion: number;
};
export type OdsSourceInput = SourceFields & { id?: string; expectedVersion?: number; password?: string; useEmptyPassword?: boolean };
export type OdsTestResult = { visibleTableCount: number };

const base = '/api/account/ods-data-sources';
const headers = { 'Content-Type': 'application/json' };

export function listOdsSources(signal: AbortSignal) {
  return apiJson<OdsSourceView[]>(base, { signal });
}

export function saveOdsSource({ id, ...fields }: OdsSourceInput, signal: AbortSignal) {
  return apiJson<OdsSourceView>(id ? base + '/' + id : base, {
    method: id ? 'PUT' : 'POST', headers, signal, body: JSON.stringify(fields),
  });
}

export function testOdsSource(input: OdsSourceInput, signal: AbortSignal) {
  return apiJson<OdsTestResult>(base + '/test', { method: 'POST', headers, signal, body: JSON.stringify(input) });
}

export async function deleteOdsSource(id: string, expectedVersion: number, signal: AbortSignal) {
  await apiFetch(base + '/' + id + '?expectedVersion=' + expectedVersion, { method: 'DELETE', signal });
}
