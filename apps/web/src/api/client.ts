import {
  CLIENT_HEADER_NAME,
  CLIENT_HEADER_VALUE,
  SCHEMA_VERSION,
  type ApiErrorBody,
  type ApiErrorDetail,
  type ArtifactKind,
  type BootstrapResponse,
  type ClearArtifactsResponse,
  type HealthResponse,
  type PrintJobRequest,
  type PrintJobStatusResponse,
  type PrinterProfileResponse,
  type PrintersResponse,
  type UpdatePrinterProfileRequest,
  type VirtualFaultRequest,
  type VirtualFaultResponse,
  type AdminStatusResponse,
  type AdminStylizeUpdate,
  type StylizeInfoResponse,
  type StylizeResponse,
  type RemoteBoothState,
  type RemoteCommand,
  type RemoteCommandName,
  type RemoteCommandsResponse,
  type RemoteStateResponse,
  type AdminJobDetail,
  type AdminSessionView,
  type OpsLevel,
  type OpsLogResponse,
  type ReprintTarget,
  type ArchiveDay,
  type ArchiveFile,
  type AdminFlowView,
  type FlowReport,
  type FlowTag,
} from './contract';

/** 호스트가 구조화된 오류를 돌려준 경우. 네트워크 실패와 구분한다. */
export class ApiError extends Error {
  readonly status: number;
  readonly detail: ApiErrorDetail;

  constructor(status: number, detail: ApiErrorDetail) {
    super(detail.message);
    this.name = 'ApiError';
    this.status = status;
    this.detail = detail;
  }

  get code(): string {
    return this.detail.code;
  }
}

/**
 * 상대 경로 `/api`만 사용한다. 개발에서는 Vite가 4317로 프록시하므로
 * 브라우저 입장에서는 항상 같은 출처이고 교차 출처 호출이 없다.
 */
async function request<T>(path: string, init?: RequestInit): Promise<T> {
  const response = await fetch(path, {
    ...init,
    cache: 'no-store',
    credentials: 'same-origin',
    headers: {
      [CLIENT_HEADER_NAME]: CLIENT_HEADER_VALUE,
      ...(init?.body ? { 'Content-Type': 'application/json' } : {}),
      ...init?.headers,
    },
  });

  if (!response.ok) {
    throw new ApiError(response.status, await readErrorDetail(response));
  }

  if (response.status === 204) return undefined as T;
  return (await response.json()) as T;
}

async function readErrorDetail(response: Response): Promise<ApiErrorDetail> {
  try {
    const body = (await response.json()) as ApiErrorBody;
    if (body?.error?.code) {
      return body.error;
    }
  } catch {
    // 구조화된 본문이 아니면 아래 기본값을 쓴다.
  }

  return { code: 'INTERNAL_ERROR', message: `요청이 실패했습니다 (HTTP ${response.status}).` };
}

export const api = {
  health: () => request<HealthResponse>('/api/health'),

  bootstrap: (code: string) =>
    request<BootstrapResponse>('/api/bootstrap', {
      method: 'POST',
      body: JSON.stringify({ schemaVersion: SCHEMA_VERSION, code }),
    }),

  printers: () => request<PrintersResponse>('/api/printers'),

  printerProfile: () => request<PrinterProfileResponse>('/api/printer-profile'),

  savePrinterProfile: (body: UpdatePrinterProfileRequest) =>
    request<PrinterProfileResponse>('/api/printer-profile', {
      method: 'PUT',
      body: JSON.stringify(body),
    }),

  submitPrintJob: (body: PrintJobRequest) =>
    request<PrintJobStatusResponse>('/api/print-jobs', {
      method: 'POST',
      body: JSON.stringify(body),
    }),

  printJob: (clientJobId: string) =>
    request<PrintJobStatusResponse>(`/api/print-jobs/${encodeURIComponent(clientJobId)}`),

  virtualFault: () => request<VirtualFaultResponse>('/api/virtual-printer/fault'),

  setVirtualFault: (body: VirtualFaultRequest) =>
    request<VirtualFaultResponse>('/api/virtual-printer/fault', {
      method: 'PUT',
      body: JSON.stringify(body),
    }),

  stylizeInfo: () => request<StylizeInfoResponse>('/api/stylize'),

  /** 사진 한 장(JPEG base64)을 그림체로 바꾼다. 호스트가 OpenAI로 보낸다. */
  stylize: (styleId: string, imageBase64: string, signal?: AbortSignal, flow?: FlowTag) =>
    request<StylizeResponse>('/api/stylize', {
      method: 'POST',
      body: JSON.stringify({ schemaVersion: SCHEMA_VERSION, styleId, imageBase64, ...flow }),
      signal,
    }),

  flowReport: (flowId: string, report: FlowReport) =>
    request<void>(`/api/flows/${encodeURIComponent(flowId)}/report`, {
      method: 'POST',
      body: JSON.stringify({ schemaVersion: SCHEMA_VERSION, ...report }),
    }),

  adminFlows: () => request<AdminFlowView[]>('/api/admin/flows?limit=40'),

  adminFlowStylize: (flowId: string, cut: number, styleId: string) =>
    request<unknown>(`/api/admin/flows/${encodeURIComponent(flowId)}/cuts/${cut}/stylize`, {
      method: 'POST',
      body: JSON.stringify({ schemaVersion: SCHEMA_VERSION, styleId }),
    }),

  adminStatus: () => request<AdminStatusResponse>('/api/admin/status'),

  saveAdminStylize: (body: Omit<AdminStylizeUpdate, 'schemaVersion'>) =>
    request<AdminStatusResponse>('/api/admin/stylize', {
      method: 'PUT',
      body: JSON.stringify({ schemaVersion: SCHEMA_VERSION, ...body }),
    }),

  adminLogs: (query: { after?: number; level?: OpsLevel; area?: string; job?: string; limit?: number }) => {
    const params = new URLSearchParams();
    for (const [key, value] of Object.entries(query)) if (value !== undefined && value !== '') params.set(key, String(value));
    return request<OpsLogResponse>(`/api/admin/logs?${params.toString()}`);
  },

  adminJobs: () => request<AdminJobDetail[]>('/api/admin/jobs'),

  /** 가짜 프린터 창: 서버가 마지막으로 화면 출력한 작업(순번). */
  printerFeed: () => request<{ seq: number; clientJobId: string | null }>('/api/printer/feed'),

  uploadPhoto: (label: string, imageBase64: string, flow?: FlowTag) =>
    request<void>('/api/ops/photo', {
      method: 'POST',
      body: JSON.stringify({ schemaVersion: SCHEMA_VERSION, label, imageBase64, ...flow }),
    }),

  archiveDays: () => request<{ root: string | null; days: ArchiveDay[] }>('/api/admin/archive'),

  archiveFiles: (day: string) => request<ArchiveFile[]>(`/api/admin/archive/${encodeURIComponent(day)}`),

  archiveDelete: (day?: string, name?: string) =>
    request<{ deleted: number }>('/api/admin/archive', {
      method: 'DELETE',
      body: JSON.stringify({ schemaVersion: SCHEMA_VERSION, day: day ?? null, name: name ?? null }),
    }),

  archiveReprint: (day: string, name: string, target: ReprintTarget) =>
    request<AdminJobDetail>(`/api/admin/archive/${encodeURIComponent(day)}/${encodeURIComponent(name)}/reprint`, {
      method: 'POST',
      body: JSON.stringify({ schemaVersion: SCHEMA_VERSION, target }),
    }),

  adminSessions: () => request<AdminSessionView[]>('/api/admin/sessions'),

  adminReprint: (clientJobId: string, target: ReprintTarget) =>
    request<AdminJobDetail>(`/api/admin/jobs/${encodeURIComponent(clientJobId)}/reprint`, {
      method: 'POST',
      body: JSON.stringify({ schemaVersion: SCHEMA_VERSION, target }),
    }),

  adminNote: (clientJobId: string, note: string) =>
    request<void>(`/api/admin/jobs/${encodeURIComponent(clientJobId)}/note`, {
      method: 'PUT',
      body: JSON.stringify({ schemaVersion: SCHEMA_VERSION, note }),
    }),

  remoteSend: (command: RemoteCommandName, arg?: string | null) =>
    request<RemoteCommand>('/api/remote/commands', {
      method: 'POST',
      body: JSON.stringify({ schemaVersion: SCHEMA_VERSION, command, arg: arg ?? null }),
    }),

  remoteCommands: (after: number) => request<RemoteCommandsResponse>(`/api/remote/commands?after=${after}`),

  remotePutState: (state: RemoteBoothState) =>
    request<void>('/api/remote/state', {
      method: 'PUT',
      body: JSON.stringify({ schemaVersion: SCHEMA_VERSION, state }),
    }),

  remoteState: () => request<RemoteStateResponse>('/api/remote/state'),

  resetAdminUsage: () =>
    request<AdminStatusResponse>('/api/admin/usage', {
      method: 'DELETE',
      body: JSON.stringify({ schemaVersion: SCHEMA_VERSION }),
    }),

  saveAdminPrinter: (fake: boolean) =>
    request<AdminStatusResponse>('/api/admin/printer', {
      method: 'PUT',
      body: JSON.stringify({ schemaVersion: SCHEMA_VERSION, fake }),
    }),

  clearSessionArtifacts: () =>
    request<ClearArtifactsResponse>('/api/session/artifacts/clear', {
      method: 'POST',
      body: JSON.stringify({ schemaVersion: SCHEMA_VERSION }),
    }),
};

/**
 * 결과 PNG는 인증 fetch로 받아 Blob으로 표시한다.
 * `<img src>`로 직접 연결하지 않으며 URL은 사용이 끝나면 해제한다.
 */
export async function fetchArtifactBlobUrl(clientJobId: string, kind: ArtifactKind): Promise<string> {
  const response = await fetch(
    `/api/print-jobs/${encodeURIComponent(clientJobId)}/artifacts/${encodeURIComponent(kind)}`,
    {
      cache: 'no-store',
      credentials: 'same-origin',
      headers: { [CLIENT_HEADER_NAME]: CLIENT_HEADER_VALUE },
    },
  );

  if (!response.ok) {
    throw new ApiError(response.status, await readErrorDetail(response));
  }

  return URL.createObjectURL(await response.blob());
}

/**
 * 호스트의 페어링 화면 주소. 이 주소 자체에는 코드가 없고,
 * 호스트가 일회용 코드를 URL fragment로 붙여 앱으로 되돌려 보낸다.
 */
export function pairingUrl(isDev: boolean): string {
  return isDev ? 'http://127.0.0.1:4317/pair' : '/pair';
}

/**
 * 주소의 `#bootstrap=` fragment에서 코드를 꺼내고 즉시 주소에서 지운다.
 * 코드는 화면·로그·히스토리에 남기지 않는다.
 */
export function takeBootstrapCodeFromLocation(location: Location, history: History): string | null {
  const hash = location.hash.startsWith('#') ? location.hash.slice(1) : location.hash;
  if (!hash) return null;

  const params = new URLSearchParams(hash);
  const code = params.get('bootstrap');
  if (!code) return null;

  params.delete('bootstrap');
  const remaining = params.toString();
  history.replaceState(null, '', `${location.pathname}${location.search}${remaining ? `#${remaining}` : ''}`);

  return code;
}

/** 관리자 화면용: 다른 세션 작업의 서버 PNG를 Blob URL로. 쓰고 나면 revoke한다. */
export async function fetchAdminArtifactUrl(clientJobId: string, kind: ArtifactKind): Promise<string> {
  const response = await fetch(`/api/admin/jobs/${encodeURIComponent(clientJobId)}/artifacts/${kind}`, {
    cache: 'no-store',
    credentials: 'same-origin',
    headers: { [CLIENT_HEADER_NAME]: CLIENT_HEADER_VALUE },
  });
  if (!response.ok) throw new ApiError(response.status, await readErrorDetail(response));
  return URL.createObjectURL(await response.blob());
}

/**
 * 95번: 화면에서 난 오류를 운영 로그로 보낸다. 글자만(사진·이미지 없음), 실패해도 조용히 넘어간다.
 * 같은 문구는 10초에 한 번만 보낸다(폴링 오류가 로그를 덮지 않게).
 */
const recentOps = new Map<string, number>();
export function opsLog(level: OpsLevel, area: string, message: string, detail?: string) {
  const key = `${level}|${area}|${message}`;
  const now = Date.now();
  if ((recentOps.get(key) ?? 0) > now - 10_000) return;
  recentOps.set(key, now);
  void fetch('/api/ops/client-log', {
    method: 'POST',
    credentials: 'same-origin',
    headers: { [CLIENT_HEADER_NAME]: CLIENT_HEADER_VALUE, 'Content-Type': 'application/json' },
    body: JSON.stringify({
      schemaVersion: SCHEMA_VERSION,
      level,
      area,
      message: message.slice(0, 500),
      detail: detail?.slice(0, 1500),
    }),
  }).catch(() => undefined);
}

/** 보관함 파일을 Blob URL로(관리자 화면). 쓰고 나면 revoke한다. */
export async function fetchArchiveUrl(day: string, name: string): Promise<string> {
  const response = await fetch(`/api/admin/archive/${encodeURIComponent(day)}/${encodeURIComponent(name)}`, {
    credentials: 'same-origin',
    headers: { [CLIENT_HEADER_NAME]: CLIENT_HEADER_VALUE },
  });
  if (!response.ok) throw new ApiError(response.status, await readErrorDetail(response));
  return URL.createObjectURL(await response.blob());
}

/** 회차 보고는 실패해도 손님 흐름을 막지 않는다. */
export function flowReport(flowId: string, report: FlowReport) {
  void api.flowReport(flowId, report).catch(() => undefined);
}
