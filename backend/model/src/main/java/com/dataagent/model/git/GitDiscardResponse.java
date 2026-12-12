package com.dataagent.model.git;

/** 撤销单文件后返回修改集，整份放弃后只返回说明。 */
public sealed interface GitDiscardResponse permits GitChangeSetResponse, GitDiscardMessage {}
