package com.dataagent.model.api;

import com.fasterxml.jackson.annotation.JsonProperty;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import jakarta.validation.Valid;
import com.dataagent.model.ods.OdsSelection;
import com.dataagent.model.git.GitRepositoryBranch;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.dataagent.model.chat.QuestionReply;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 客户端发起一次流式提问的请求体。 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class ChatRequest {
    /** 当前提问所属的会话 ID，用于查找上下文和隔离并发运行。 */
    @NotBlank
    @Pattern(regexp = "[a-zA-Z0-9_-]{1,100}")
    private String sessionId;

    /** 本次用户提问的原文。 */
    @NotBlank
    @Size(max = 16000)
    private String message;

    @Valid
    @JsonProperty("feedback")
    private QuestionReply questionReply;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    @Valid
    private OdsSelection odsSelection;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private GitRepositoryBranch gitBranch;

    public ChatRequest(String sessionId, String message, QuestionReply questionReply) {
        this(sessionId, message, questionReply, null, null);
    }

    public ChatRequest(String sessionId, String message) {
        this(sessionId, message, null);
    }
}
