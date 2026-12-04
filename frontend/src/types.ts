export interface AgentTool {
  id: string;
  name: string;
  arguments: string;
  result: string | null;
  error: boolean;
  durationMs: number | null;
}

export interface AgentEvent {
  type: 'STARTED' | 'MODEL_STARTED' | 'TEXT_DELTA' | 'MODEL_COMPLETED'
    | 'TOOL_STARTED' | 'TOOL_COMPLETED' | 'COMPLETED' | 'ERROR';
  threadId: string;
  iteration: number;
  text: string | null;
  tool: AgentTool | null;
  status: 'COMPLETED' | 'ITERATION_LIMIT' | 'FAILED' | 'CANCELLED' | null;
}

export interface AgentConfig {
  configured: boolean;
  model: string | null;
  baseUrl: string;
  maxIterations: number;
  missing: string[];
  tools: { name: string; description: string }[];
}

export type MessagePart =
  | { kind: 'text'; iteration: number; text: string }
  | { kind: 'tool'; iteration: number; tool: AgentTool; state: 'running' | 'success' | 'error' | 'stopped' | 'unknown' | 'pending' };

export interface AssistantMessage {
  id: string;
  role: 'assistant';
  parts: MessagePart[];
  state: 'streaming' | 'completed' | 'failed' | 'stopped' | 'limit';
  phase: 'starting' | 'model' | 'tool';
  note: string | null;
}

export interface UserMessage {
  id: string;
  role: 'user';
  content: string;
}

export interface Conversation {
  unloaded?: boolean;
  id: string;
  title: string;
  messages: (UserMessage | AssistantMessage)[];
}
