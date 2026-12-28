import { expect, it } from 'vitest';
import type { Conversation } from './types';
import { mergeHistory } from './history';

function history(version: number, question: string): Conversation {
  return { id: 's', title: '模型', pendingQuestion: { toolCallId: question, question, options: [] },
    messages: [{ role: 'assistant', id: 'r1:assistant', parts: [], state: 'completed', note: null, phase: 'model',
      plan: { planId: 'p', originRunId: 'r1', goal: '模型', version, status: 'WAITING_USER', waitingRunId: question,
        todos: [{ id: 't1', title: '口径', status: 'IN_PROGRESS' }] } }] };
}

it('preserves the latest question', () => {
  const current = history(6, 'q2');
  const merged = mergeHistory([current], history(5, 'q1'), false);
  expect(merged[0].pendingQuestion?.toolCallId).toBe('q2');
  const message = merged[0].messages[0];
  expect(message.role === 'assistant' && message.plan?.version).toBe(6);
  expect(mergeHistory(merged, history(8, 'q3'), false)[0].pendingQuestion?.toolCallId).toBe('q3');
});

it('preservesAnAdmittedSourceAgainstLateHistory', () => {
  const current = history(4, 'same');
  current.odsBinding = { invalid: false, dataSourceId: 'a', scopeVersion: 1, name: 'A', schema: 'ods_a' };
  expect(mergeHistory([current], history(4, 'same'), false)[0].odsBinding).toEqual(current.odsBinding);
  expect(mergeHistory([current], { ...history(4, 'same'), odsBinding: { invalid: true } }, false)[0].odsBinding)
    .toEqual({ invalid: true });
});
