import { useEffect, useState } from 'react';
import { ApiError, exportDownloadUrl, fetchExportJob } from './api';
import type { ExportJobStatus, ExportJobView } from './types';

const STAGE_LABEL: Record<ExportJobStatus, string> = {
  PENDING: '排队中，准备拉取数据',
  EXPORTING_DATA: '正在流式导出数据',
  FORMATTING: '正在沙箱中排版生成 Excel',
  SUCCEEDED: '生成完成，可下载',
  FAILED: '生成失败',
  EXPIRED: '文件已过期清理',
};

const TERMINAL_STATUSES: ReadonlySet<ExportJobStatus> = new Set(['SUCCEEDED', 'FAILED', 'EXPIRED']);

function formatBytes(bytes: number | null): string {
  if (bytes === null || bytes < 0) return '';
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
  if (bytes < 1024 * 1024 * 1024) return `${(bytes / (1024 * 1024)).toFixed(2)} MB`;
  return `${(bytes / (1024 * 1024 * 1024)).toFixed(2)} GB`;
}

export function ExportTaskCard({ jobId, initialFileName }: { jobId: string; initialFileName?: string }) {
  const [job, setJob] = useState<ExportJobView | null>(null);
  const [loadError, setLoadError] = useState<string | null>(null);

  useEffect(() => {
    let cancelled = false;
    let timer: ReturnType<typeof setTimeout> | null = null;
    const controller = new AbortController();

    async function poll() {
      try {
        const latest = await fetchExportJob(jobId, controller.signal);
        if (cancelled) return;
        setJob(latest);
        setLoadError(null);
        if (!TERMINAL_STATUSES.has(latest.status)) {
          timer = setTimeout(poll, 3000);
        }
      } catch (err) {
        if (cancelled || controller.signal.aborted) return;
        setLoadError(err instanceof Error ? err.message : '无法获取导出任务状态');
        const terminalHttp = err instanceof ApiError && (err.status === 401 || err.status === 404 || err.status === 410);
        if (!terminalHttp) {
          timer = setTimeout(poll, 5000);
        }
      }
    }

    poll();
    return () => {
      cancelled = true;
      controller.abort();
      if (timer) clearTimeout(timer);
    };
  }, [jobId]);

  const status: ExportJobStatus = job?.status ?? 'PENDING';
  const fileName = job?.fileName ?? initialFileName ?? '导出文档.xlsx';

  return (
    <div className="export-task-card" style={{
      marginTop: '8px',
      padding: '12px 14px',
      borderRadius: '8px',
      border: '1px solid var(--border, #d9e2ec)',
      background: 'var(--surface-subtle, #f8fafc)',
    }}>
      <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', gap: '12px' }}>
        <div>
          <div style={{ fontWeight: 600 }}>{fileName}</div>
          <div style={{ fontSize: '12px', opacity: 0.8, marginTop: '4px' }}>
            {STAGE_LABEL[status]}
            {status === 'FORMATTING' && job?.exportedRowCount !== null && job?.exportedRowCount !== undefined
              ? ` · 已导出 ${job.exportedRowCount.toLocaleString()} 行`
              : ''}
            {job?.rowCount !== null && job?.rowCount !== undefined ? ` · ${job.rowCount.toLocaleString()} 行` : ''}
            {job?.fileSizeBytes !== null && job?.fileSizeBytes !== undefined ? ` · ${formatBytes(job.fileSizeBytes)}` : ''}
            {job?.partCount && job.partCount > 1 ? ` · 共 ${job.partCount} 个 Excel 分片（ZIP）` : ''}
          </div>
        </div>
        {job?.downloadable ? (
          <a
            href={exportDownloadUrl(jobId)}
            download={fileName}
            style={{
              padding: '6px 12px',
              borderRadius: '6px',
              background: '#1F4E78',
              color: '#FFFFFF',
              textDecoration: 'none',
              fontSize: '13px',
              fontWeight: 500,
              whiteSpace: 'nowrap',
            }}
          >
            下载文件
          </a>
        ) : null}
      </div>
      {job?.errorMessage ? (
        <div style={{ marginTop: '8px', fontSize: '12px', color: '#b91c1c', whiteSpace: 'pre-wrap' }}>
          {job.errorMessage}
        </div>
      ) : null}
      {loadError ? (
        <div style={{ marginTop: '8px', fontSize: '12px', color: '#b91c1c' }}>
          {loadError}
        </div>
      ) : null}
    </div>
  );
}
