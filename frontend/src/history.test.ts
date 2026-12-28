import { expect, it } from 'vitest';
import type { Conversation } from './types';
import { mergeHistory } from './history';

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
