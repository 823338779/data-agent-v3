package com.dataagent.tool.ods;

import static org.junit.jupiter.api.Assertions.*;

import com.dataagent.model.account.AccountToolContext;
import com.dataagent.model.ods.*;
import com.dataagent.model.tool.ToolReceiptResult;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.ai.chat.model.ToolContext;

class OdsToolsTest implements OdsSourceResolver {
    private final AtomicInteger opens = new AtomicInteger();
    private final OdsListTablesTool tool = new OdsListTablesTool(this, null, new OdsReceiptWriter(), null);

    @Override public OdsConnection resolve(UUID user, OdsSelection selection) {
        opens.incrementAndGet();
        return fail("非法请求不得解析凭证");
    }

    @Override public boolean current(UUID user, OdsSelection selection) {
        return fail();
    }

    @Test void toolsCannotChooseConnection() {
        Map<String, Object> context = new HashMap<>();
        context.put(AccountToolContext.TOOL_CONTEXT_KEY, new AccountToolContext(UUID.randomUUID(), null, null, 1, null));
        assertEquals("ODS_SOURCE_REQUIRED", error(context, "{}"));
        context.put(OdsBinding.CONTEXT_KEY, new OdsBinding(null, null, null, null, true));
        assertEquals("ODS_SOURCE_INVALID", error(context, "{}"));
        context.put(OdsBinding.CONTEXT_KEY, new OdsBinding(UUID.randomUUID(), 1L, "A", "ods", false));
        for (String key : List.of("dataSourceId", "schema", "userId", "password", "host", "role")) {
            assertEquals("ODS_INVALID_ARGUMENT", error(context, "{\"" + key + "\":\"a\"}"));
        }
        for (String input : List.of("null", "{}{}", "{\"limit\":101}", "{\"offset\":-1}", "{\"limit\":0}",
                "{\"limit\":1.2}", "{\"limit\":\"1\"}")) {
            assertEquals("ODS_INVALID_ARGUMENT", error(context, input));
        }
        assertEquals(0, opens.get());
    }

    private String error(Map<String, Object> values, String input) {
        ToolCall call = new ToolCall("c1", "function", "ods_list_tables", input);
        ToolResultPart receipt = ((ToolReceiptResult) tool.invoke(call, new ToolContext(values))).receipt();
        assertTrue(receipt.isError());
        assertEquals("c1", receipt.id());
        return receipt.attributes().get("odsError");
    }
}
