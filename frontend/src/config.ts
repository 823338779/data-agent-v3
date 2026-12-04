import type { AgentConfig } from './types';

export function parseAgentConfig(value: unknown): AgentConfig {
  if (typeof value !== 'object' || value === null) throw new Error('后端返回的模型配置无效。');
  const config = value as Record<string, unknown>;
  if (typeof config.configured !== 'boolean'
    || (config.model !== null && typeof config.model !== 'string')
    || typeof config.baseUrl !== 'string'
    || typeof config.maxIterations !== 'number' || !Number.isInteger(config.maxIterations) || config.maxIterations < 1
    || !Array.isArray(config.missing) || !config.missing.every(item => typeof item === 'string')
    || !Array.isArray(config.tools) || !config.tools.every(tool => typeof tool === 'object' && tool !== null
      && typeof tool.name === 'string' && typeof tool.description === 'string')) {
    throw new Error('后端返回的模型配置无效。');
  }
  return value as AgentConfig;
}
