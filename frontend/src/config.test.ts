import { describe, expect, it } from 'vitest';
import { parseAgentConfig } from './config';

const config = {
  configured: true, model: null, baseUrl: 'https://api.openai.com/v1',
  maxIterations: 8, missing: [], tools: [{ name: 'calculate', description: '计算' }],
};

describe('server model configuration', () => {
  it('accepts a configured injected model without a public model name', () => {
    expect(parseAgentConfig(config)).toMatchObject({ configured: true, model: null });
  });

  it('preserves a configured public model name', () => {
    expect(parseAgentConfig({ ...config, model: 'model-name' }).model).toBe('model-name');
  });

  it('rejects a configuration whose model has an invalid type', () => {
    expect(() => parseAgentConfig({ ...config, model: 42 })).toThrow(/配置无效/);
  });
});
