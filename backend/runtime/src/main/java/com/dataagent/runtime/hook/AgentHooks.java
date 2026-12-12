package com.dataagent.runtime.hook;

import com.dataagent.model.agent.AgentRunContext;
import java.util.List;
import java.util.function.Consumer;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** Spring 按 @Order 注入。错误回调不能覆盖导致执行终止的原始异常。 */
@Component
@RequiredArgsConstructor
public final class AgentHooks {
    private final List<Hook> hooks;

    public void before(Consumer<Hook> action) {
        hooks.forEach(action);
    }

    public void after(Consumer<Hook> action) {
        for (int i = hooks.size() - 1; i >= 0; i--) action.accept(hooks.get(i));
    }

    public void onError(AgentRunContext context, RuntimeException failure) {
        after(hook -> {
            try {
                hook.onError(context, failure);
            } catch (RuntimeException hookFailure) {
                failure.addSuppressed(hookFailure);
            }
        });
    }
}
