package com.dataagent.model.knowledge;

import java.util.UUID;

import jakarta.validation.constraints.NotBlank;

public record KnowledgeRetrievalTestRequest(@NotBlank String query, UUID knowledgeBaseId) {
}
