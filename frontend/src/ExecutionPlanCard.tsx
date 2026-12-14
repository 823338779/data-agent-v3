import type { ReactElement } from 'react';
import type { ExecutionPlan, PlanStatus, TodoStatus } from './types';

const planLabels: Record<PlanStatus, string> = {
  RUNNING: '执行中', WAITING_USER: '等待确认', FINALIZING: '正在汇总', COMPLETED: '全部完成',
  PARTIAL: '部分完成', BLOCKED: '计划受阻', STOPPED: '已停止',
};
const todoLabels: Record<TodoStatus, string> = {
  PENDING: '待处理', IN_PROGRESS: '进行中', COMPLETED: '已完成', SKIPPED: '已跳过', BLOCKED: '受阻',
};

export function ExecutionPlanCard({ plan, reviewing }: { plan: ExecutionPlan; reviewing: boolean }): ReactElement {
  const completed = plan.todos.filter(item => item.status === 'COMPLETED').length;
  const skipped = plan.todos.filter(item => item.status === 'SKIPPED').length;
  function stepLabel(status: TodoStatus) {
    if (status === 'IN_PROGRESS' && plan.status === 'WAITING_USER') return reviewing ? '等待你审阅模型草稿' : '等待你回答';
    if (status === 'IN_PROGRESS' && plan.status === 'STOPPED') return '未完成';
    return todoLabels[status];
  }
  return <section className="execution-plan" aria-label="执行计划" data-status={plan.status}>
    <header>
      <strong>{plan.goal}</strong>
      <span className="plan-count" role="status">
        <span>已完成 {completed}/{plan.todos.length}</span>
        {skipped > 0 && <span>跳过 {skipped} 项</span>}
        <span>{planLabels[plan.status]}</span>
      </span>
    </header>
    <ol>
      {plan.todos.map((todo, index) => <li key={todo.id} data-status={todo.status}>
        <span className="plan-index" aria-hidden="true">{todo.status === 'COMPLETED' ? '✓' : index + 1}</span>
        <div>{todo.title}{todo.note && <p>{todo.note}</p>}</div>
        <span className="plan-label">{stepLabel(todo.status)}</span>
      </li>)}
    </ol>
  </section>;
}
