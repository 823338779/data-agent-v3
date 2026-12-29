import { expect, it } from 'vitest';
import type { Conversation } from './types';
import { mergeHistory, mergeRecent } from './history';

function history(question: string): Conversation {
  return { id: 's', title: '模型', pendingQuestion: { toolCallId: question, question, options: [] },
    messages: [{ role: 'assistant', id: 'r1:assistant', parts: [], state: 'completed', note: null, phase: 'model' }] };
}

it('preservesAnAdmittedSourceAgainstLateHistory', () => {
  const current = history('same');
  current.odsBinding = { invalid: false, dataSourceId: 'a', scopeVersion: 1, name: 'A', schema: 'ods_a' };
  expect(mergeHistory([current], history('same'), false)[0].odsBinding).toEqual(current.odsBinding);
  expect(mergeHistory([current], { ...history('same'), odsBinding: { invalid: true } }, false)[0].odsBinding)
    .toEqual({ invalid: true });
});

it('fills in the locked branch without replacing local messages, titles or existing locks', () => {
  const current = history('same');
  const locked = { repositoryName: 'org/shop', branchName: 'feat/orders' };
  const merged = mergeRecent([current], [{ sessionId: 's', title: '旧标题', gitBranch: locked }]);
  expect(merged).toEqual([{ ...current, gitBranch: locked }]);
  expect(mergeRecent(merged, [{ sessionId: 's', title: '旧标题' }])).toEqual(merged);
  expect(mergeHistory(merged, history('later'), false)[0].gitBranch).toEqual(locked);
});
