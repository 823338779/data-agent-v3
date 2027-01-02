import { useState } from 'react';
import { Download, FileText, Loader2 } from 'lucide-react';
import { Button } from './components/ui/Button';
import { AlertBanner } from './components/ui/AlertBanner';
import { ApiError, downloadSandboxFile } from './api';
import type { SandboxFile } from './types';

function isValidRelativePath(path: string): boolean {
  if (!path || path.startsWith('/') || path.endsWith('/') || /[\\\x00-\x1f\x7f]/.test(path)) return false;
  return path.split('/').every(part => part.length > 0 && part !== '.' && part !== '..');
}

function isSandboxFile(file: SandboxFile): boolean {
  if (typeof file?.name !== 'string' || typeof file.downloadUrl !== 'string' ||
      !Number.isSafeInteger(file.sizeBytes) || file.sizeBytes < 0) return false;
  if (!isValidRelativePath(file.name)) return false;
  const match = /^\/api\/sandbox\/sessions\/[a-zA-Z0-9_-]{1,100}\/files\/([^/?#\\]+)$/.exec(file.downloadUrl);
  const segment = /^[a-zA-Z0-9._-]+$/.test(file.name) ? file.name
    : '~' + btoa(String.fromCharCode(...new TextEncoder().encode(file.name)))
      .replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
  return !!match && match[1] === segment;
}

function FileDownload({ file }: { file: SandboxFile }) {
  const [error, setError] = useState('');
  const [loading, setLoading] = useState(false);
  async function download() {
    setLoading(true);
    setError('');
    try {
      await downloadSandboxFile(file);
    } catch (err) {
      setError(err instanceof ApiError && [404, 410].includes(err.status)
        ? '文件已过期或不存在' : '文件下载失败，请重试。');
    } finally {
      setLoading(false);
    }
  }
  return <div className="mt-3 rounded-xl border border-zinc-200 bg-zinc-50/70 px-3.5 py-2.5">
    <div className="flex items-center gap-3">
      <FileText className="size-5 text-zinc-600" />
      <div className="min-w-0 flex-1">
        <strong className="block font-medium wrap-anywhere">{file.name}</strong>
        <span className="font-mono text-xs text-zinc-500 tabular-nums">{file.sizeBytes.toLocaleString()} B</span>
      </div>
      <Button variant="secondary" size="sm" onClick={download} disabled={loading}>
        {loading ? <><Loader2 className="animate-spin" />下载中…</> : <><Download className="size-3.5" />下载文件</>}
      </Button>
    </div>
    {error && <AlertBanner tone="error" className="mt-2">{error}</AlertBanner>}
  </div>;
}

export function SandboxFiles({ result }: { result: string }) {
  let files: SandboxFile[];
  try {
    const receipt = JSON.parse(result);
    if (receipt.exitCode !== 0 || !Array.isArray(receipt.files)) return null;
    files = receipt.files.filter(isSandboxFile);
  } catch {
    return null;
  }
  return files.map(file => <FileDownload key={file.downloadUrl} file={file} />);
}
